"""编排消费管理（L2 §5.1.1、§7、§8、§10.1）：提交、取消、事件映射、消费任务与分发。

架构要点（消费解耦，§5.1.1）：
- ``POST …/query`` 只触发提交并返回后端已缓冲/增量事件流；
- Orchestrator SSE 消费由后端独立任务持有，与浏览器连接生命周期解耦：
  浏览器断开仅退订事件总线，不取消消费任务，事件继续写库（§10.1-1）；
- 同一 session 同时仅一条活跃消费（§5.1.1 并发）；重复提交返回可操作
  冲突错误；``waiting_input`` 且无活跃消费时允许再提交（反问回复）；
- 取消（FEAT-005，§8）：``cancel()`` 断开后端持有的 Orchestrator 连接
  （断连即 AgentApp 的取消协议入口），确认状态（``kind=control`` 事件 +
  ``cancelled`` 终态）由消费任务收尾写入并经事件流回推，不本地伪造。

事件映射（§7.2）：progress → kind=progress（agent 供 ControlBar；
state 过程态映射 lifecycle）；result → ask（反问）/ error（下游错误）/
message（终态文本，评测结论时携带 evaluation_passed）；未知 type 降级为
通用 message，不丢弃整条流。

安全约束：落库 payload 不含 ``task_id``/``conversation_id``/
``instance_token``（VER-001：不以 A2A taskId 作 Session、不下发协议细节）；
``workspace_root`` 绝对路径仅进受信通道请求，绝不写入事件或响应。
"""

from __future__ import annotations

import asyncio
import logging
from collections.abc import AsyncIterator
from dataclasses import dataclass
from typing import Any

from webui.backend.orchestrator_client import (
    OrchestratorClient,
    OrchestratorUnavailableError,
)
from webui.backend.sessions import (
    LIFECYCLE_CANCELLED,
    LIFECYCLE_PASSED,
    LIFECYCLE_RUNNING,
    LIFECYCLE_TECHNICAL_ERROR,
    LIFECYCLE_UNMET,
    LIFECYCLE_WAITING_INPUT,
    SessionStore,
    StoredEvent,
)
from webui.backend.workspaces import WorkspaceManager

LOGGER = logging.getLogger(__name__)

#: 轮次终态哨兵（事件总线发布）：通知本轮消费结束（POST /query 流退出）。
_TURN_FINISHED = None

#: progress.state 五态 → lifecycle 过程态映射（§7.2）。
#: 终态类（completed/failed/cancelled）的权威终态由 result 事件给出
#: （evaluation_passed/downstream_error/stopped_by_disconnect），中间过程
#: 不单独改写 lifecycle，避免单条下游进度误报会话终态。
_PROGRESS_STATE_TO_LIFECYCLE = {
    "working": LIFECYCLE_RUNNING,
    "waiting-input": LIFECYCLE_WAITING_INPUT,
}

#: 会话权威终态集合：取消收尾遇到终态已落库（result 先到/竞态）时不覆盖。
_TERMINAL_LIFECYCLES = {
    LIFECYCLE_PASSED,
    LIFECYCLE_UNMET,
    LIFECYCLE_CANCELLED,
    LIFECYCLE_TECHNICAL_ERROR,
}


class QueryConflictError(RuntimeError):
    """同一 Session 已有活跃编排消费（§5.1.1 并发约束）。"""


@dataclass
class _TurnContext:
    """一轮编排消费的运行态（进程内，不持久化）。"""

    user_seq: int
    #: 取消意图已表达（FEAT-005）：消费收尾按取消而非错误/终态处理。
    cancel_requested: bool = False


@dataclass
class TurnHandle:
    """提交结果：本轮 user 事件 seq（流从该 seq 起推送）。"""

    user_seq: int


class SessionOrchestrator:
    """管理每个 Builder Session 的编排提交与事件消费/分发。"""

    def __init__(
        self,
        store: SessionStore,
        workspaces: WorkspaceManager,
        client: OrchestratorClient,
    ) -> None:
        self._store = store
        self._workspaces = workspaces
        self._client = client
        self._active: dict[str, _TurnContext] = {}
        # 同一 Session 的提交建轮必须串行：幂等查询、活跃检查、user event
        # 落库与 worker 注册共同组成一个原子建轮窗口。
        self._submit_locks: dict[str, asyncio.Lock] = {}
        # 事件总线：session_id → 订阅者队列集合（浏览器断开即退订）。
        self._subscribers: dict[str, set[asyncio.Queue]] = {}
        # 消费任务强引用（事件循环只弱引用 Task，防 GC 提前回收）。
        self._workers: set[asyncio.Task] = set()

    @property
    def workers(self):
        return self._workers

    @property
    def store(self):
        return self._store

    @property
    def active(self):
        return self._active

    @property
    def client(self):
        return self._client

    # ---- 提交 ------------------------------------------------------------

    def is_turn_active(self, session_id: str) -> bool:
        """会话是否存在活跃编排消费（供删除路由做冲突校验，§5.1.1）。

        软删会话会使消费任务后续所有写库抛 ``KeyError``（worker 异常
        退出且无终态事件）；删除路由据此返回 409，消费侧另有容忍兜底。
        """
        return session_id in self._active

    async def submit(
        self,
        session_id: str,
        *,
        text: str,
        client_submit_id: str | None = None,
    ) -> TurnHandle:
        """提交本轮增量：幂等去重 → 并发检查 → 写 user 事件 → 起消费任务。"""
        lock = self._submit_locks.setdefault(session_id, asyncio.Lock())
        async with lock:
            active = self._active.get(session_id)
            if active is not None:
                # 并发幂等重放：首个请求已落 user event 时返回同一 seq；
                # 不同提交仍按单活跃轮约束返回冲突。
                if client_submit_id:
                    existing = await asyncio.to_thread(
                        self._store.find_event_by_submit,
                        session_id,
                        client_submit_id,
                    )
                    if existing is not None:
                        return TurnHandle(user_seq=existing.seq)
                raise QueryConflictError("an orchestration turn is already running for this session")

            # 在首次存储 await 前预占活跃注册，删除路由由此可见建轮窗口；
            # 任一步失败都只清理由本次 submit 拥有的 context。
            context = _TurnContext(user_seq=0)
            self._active[session_id] = context
            try:
                if client_submit_id:
                    existing = await asyncio.to_thread(
                        self._store.find_event_by_submit,
                        session_id,
                        client_submit_id,
                    )
                    if existing is not None:
                        self._active.pop(session_id, None)
                        return TurnHandle(user_seq=existing.seq)
                user_seq = await asyncio.to_thread(
                    self._store.append_event,
                    session_id,
                    role="user",
                    kind="message",
                    payload={"text": text},
                    client_submit_id=client_submit_id,
                )
            except BaseException:
                if self._active.get(session_id) is context:
                    self._active.pop(session_id, None)
                raise

            context.user_seq = user_seq
            task = asyncio.create_task(
                self._consume(session_id, context, text),
                name=f"webui-orchestration-{session_id[:8]}",
            )
            self._workers.add(task)
            task.add_done_callback(self._on_worker_done)
            return TurnHandle(user_seq=user_seq)

    def _on_worker_done(self, task: asyncio.Task) -> None:
        """消费任务结束：注销强引用并取回异常。

        不取回则异常要等 GC 才报 "Task exception was never retrieved"，
        服务端日志看不到真实失败原因。
        """
        self._workers.discard(task)
        if task.cancelled():
            return
        exc = task.exception()
        if exc is not None:
            LOGGER.error("orchestration worker exited with error: %r", exc)

    # ---- 取消（FEAT-005）--------------------------------------------------

    async def cancel(self, session_id: str) -> str:
        """转发取消意图（L2 §8）：断开活跃消费连接，触发 Orchestrator 取消级联。

        确认状态不经本地伪造：``kind=control`` 事件与 ``cancelled`` 终态由
        消费任务收尾写入（``_finish_cancelled``），经事件流回推前端展示。
        返回 ``"accepted"``（有活跃轮）或 ``"no_active_turn"``（幂等：无
        活跃消费时取消即空操作，不报错——符合"取消已结束的轮次"语义）。
        """
        context = self._active.get(session_id)
        if context is None:
            return "no_active_turn"
        context.cancel_requested = True
        # 连接已建立 → 立即断开（AgentApp 断连检测 → cancel_event）；
        # 尚未建立（建连窗口）→ 意图已置位，_consume 收到首块即停止消费。
        await self._client.cancel_stream(session_id)
        return "accepted"

    # ---- 事件分发 ----------------------------------------------------------

    def _publish(self, session_id: str, item: StoredEvent | None) -> None:
        for queue in list(self._subscribers.get(session_id, ())):
            queue.put_nowait(item)

    async def stream_turn(self, session_id: str, *, user_seq: int) -> AsyncIterator[StoredEvent]:
        """``POST /query`` 响应 SSE：推本轮事件至轮次终态后关闭。

        先订阅后快照再兜底重读，避免消费任务在订阅窗口前完成导致
        终态哨兵丢失（流挂死）。
        """
        queue: asyncio.Queue = asyncio.Queue()
        subscribers = self._subscribers.setdefault(session_id, set())
        subscribers.add(queue)
        try:
            last_seq = user_seq - 1
            for event in await asyncio.to_thread(self._store.list_events, session_id, after_seq=last_seq):
                yield event
                last_seq = event.seq
            if session_id not in self._active:
                # 消费任务已结束：兜底重读（覆盖订阅后写入的存量）后关闭。
                for event in await asyncio.to_thread(self._store.list_events, session_id, after_seq=last_seq):
                    yield event
                    last_seq = event.seq
                return
            while True:
                item = await queue.get()
                if item is _TURN_FINISHED:
                    return
                if item.seq <= last_seq:
                    continue  # 快照与订阅窗口重叠的去重
                yield item
                last_seq = item.seq
        finally:
            subscribers.discard(queue)
            if not subscribers:
                self._subscribers.pop(session_id, None)

    async def stream_session(self, session_id: str, *, after_seq: int) -> AsyncIterator[StoredEvent]:
        """``GET …/events/stream``：补齐存量后持续推送；不触发新编排。"""
        queue: asyncio.Queue = asyncio.Queue()
        subscribers = self._subscribers.setdefault(session_id, set())
        subscribers.add(queue)
        try:
            last_seq = after_seq
            for event in await asyncio.to_thread(self._store.list_events, session_id, after_seq=last_seq):
                yield event
                last_seq = event.seq
            while True:
                item = await queue.get()
                if item is _TURN_FINISHED:
                    continue  # 轮次哨兵不结束会话级流
                if item.seq <= last_seq:
                    continue
                yield item
                last_seq = item.seq
        finally:
            subscribers.discard(queue)
            if not subscribers:
                self._subscribers.pop(session_id, None)

    # ---- 消费任务 ----------------------------------------------------------

    async def _consume(self, session_id: str, context: _TurnContext, text: str) -> None:
        """独立消费 Orchestrator SSE：映射 → 写库 → 分发；终态收尾。

        存储操作经 ``asyncio.to_thread`` 执行（SQLite 同步调用不阻塞
        事件循环）；会话记录在消费中途被软删（删除竞态兜底）时不再对
        已删会话写任何事件/改状态，静默结束消费——写库 ``KeyError``
        会落入 ``except Exception`` 并被存在性检查拦下。
        """
        try:
            workspace_root = str(self._workspaces.workspace_dir(session_id))
            await asyncio.to_thread(self._store.update_lifecycle, session_id, LIFECYCLE_RUNNING)
            stream = self._client.stream_query(
                conversation_id=session_id,
                text=text,
                workspace_root=workspace_root,
            )
            try:
                async for chunk in stream:
                    if context.cancel_requested:
                        # 取消已表达（建连窗口内到达）：停止消费，退出时关闭
                        # 连接（同样触发 Orchestrator 断连取消级联）。
                        break
                    mapped = self._map_chunk(chunk)
                    if mapped is None:
                        continue
                    role, kind, payload, lifecycle = mapped
                    seq = await asyncio.to_thread(
                        self._store.append_event,
                        session_id,
                        role=role,
                        kind=kind,
                        payload=payload,
                    )
                    if lifecycle:
                        await asyncio.to_thread(self._store.update_lifecycle, session_id, lifecycle)
                    stored = await asyncio.to_thread(self._store.get_event, session_id, seq)
                    self._publish(session_id, stored)
                if not context.cancel_requested:
                    # 终态兜底（配合前端降级消息非终态判定）：流正常结束但
                    # 本轮未落任何终态事件（如 Orchestrator 只发未知块、
                    # 不发 result）时写技术错误终态，保证事件流必有终态、
                    # 前端轮次可收尾（不永久等待）。
                    if not await self._turn_terminal_reached(session_id, context.user_seq):
                        seq = await asyncio.to_thread(
                            self._store.append_event,
                            session_id,
                            role="orchestrator",
                            kind="error",
                            payload={
                                "text": "本轮未收到编排结果（流异常结束），请重试。",
                                "code": "webui.missing_terminal_state",
                            },
                        )
                        await asyncio.to_thread(
                            self._store.update_lifecycle,
                            session_id,
                            LIFECYCLE_TECHNICAL_ERROR,
                        )
                        stored = await asyncio.to_thread(self._store.get_event, session_id, seq)
                        self._publish(session_id, stored)
            finally:
                # 显式关闭消费生成器：break 不关闭 async generator，不关则
                # 注册表注销延迟到 GC（跨轮竞态可能错删新轮注册）。
                await stream.aclose()
        except OrchestratorUnavailableError:
            if context.cancel_requested:
                # 主动断开（取消转发）导致的流中断：不是技术错误，
                # 不落 error 事件；取消收尾由 finally 统一处理。
                pass
            elif await self._session_exists(session_id):
                # VER-005：不可用如实呈现，可重试；用户输入已在库中保留。
                seq = await asyncio.to_thread(
                    self._store.append_event,
                    session_id,
                    role="orchestrator",
                    kind="error",
                    payload={
                        "text": "编排服务暂不可用，本轮未完成；你的输入已保留，可重试。",
                        "code": "webui.orchestrator_unavailable",
                    },
                )
                await asyncio.to_thread(
                    self._store.update_lifecycle,
                    session_id,
                    LIFECYCLE_TECHNICAL_ERROR,
                )
                stored = await asyncio.to_thread(self._store.get_event, session_id, seq)
                self._publish(session_id, stored)
            else:
                # 会话已删（删除竞态）：不写事件，消费静默结束。
                LOGGER.info(
                    "session deleted during consumption (session=%s)",
                    session_id[:8],
                )
        except Exception:
            # 未预期的消费异常（如存储故障）：如实呈现为技术错误，
            # 不静默丢弃轮次（否则浏览器流收不到终态，界面挂起）。
            # 会话已软删（删除竞态，写库 KeyError）时静默停止消费。
            if await self._session_exists(session_id):
                if not context.cancel_requested:
                    LOGGER.exception(
                        "orchestration consume failed (session=%s)",
                        session_id[:8],
                    )
                    seq = await asyncio.to_thread(
                        self._store.append_event,
                        session_id,
                        role="orchestrator",
                        kind="error",
                        payload={
                            "text": "处理本轮事件时发生内部错误，请重试。",
                            "code": "webui.internal_error",
                        },
                    )
                    await asyncio.to_thread(
                        self._store.update_lifecycle,
                        session_id,
                        LIFECYCLE_TECHNICAL_ERROR,
                    )
                    stored = await asyncio.to_thread(self._store.get_event, session_id, seq)
                    self._publish(session_id, stored)
            else:
                LOGGER.info(
                    "session deleted during consumption (session=%s)",
                    session_id[:8],
                )
        finally:
            if self._active.get(session_id) is context:
                self._active.pop(session_id, None)
            try:
                finished = await asyncio.to_thread(self._finish_cancelled, session_id, context)
            except Exception:
                # 收尾自身故障不得吞掉终态哨兵：订阅者等哨兵关闭流。
                finished = None
                LOGGER.exception("cancel finish failed (session=%s)", session_id[:8])
            if finished is not None:
                self._publish(session_id, finished)
            self._publish(session_id, _TURN_FINISHED)

    async def _session_exists(self, session_id: str) -> bool:
        """会话记录是否仍存在（未软删）——删除竞态下停止写库的判定。"""
        return await asyncio.to_thread(self._store.get_session, session_id) is not None

    async def _turn_terminal_reached(self, session_id: str, user_seq: int) -> bool:
        """本轮（user_seq 之后）是否已落终态事件。

        终态定义与前端 §7.2 判定一致：ask/error 恒终态；message 仅真实
        result 映射（降级消息 ``payload.unknown`` 除外）；取消 control
        事件终态（取消路径下本检查不被调用，此处仅为完整性）。
        """
        events = await asyncio.to_thread(self._store.list_events, session_id, after_seq=user_seq)
        for event in events:
            if event.role == "user" and event.kind == "control":
                return True
            is_terminal_kind = event.kind in ("ask", "error")
            is_known_message = event.kind == "message" and not event.payload.get("unknown")
            is_terminal_orchestrator_event = is_terminal_kind or is_known_message
            if event.role == "orchestrator" and is_terminal_orchestrator_event:
                return True
        return False

    def _finish_cancelled(self, session_id: str, context: _TurnContext) -> StoredEvent | None:
        """取消收尾（FEAT-005）：意图已表达且终态未达 → control 事件 + cancelled。

        - ``kind=control``（role=user）记录用户主动取消，是本轮的确认终态
          事件（前端据此结束轮次并展示"已取消"）；
        - 终态已由 result 落库（取消与完成竞态，Orchestrator 恰好先出结果）
          时尊重权威终态，不覆盖、不补事件；
        - 会话已被软删时返回 ``None``（不写库）；
        - 与断线严格区分（VER-002）：仅浏览器断开不置 ``cancel_requested``，
          消费继续、终态由事件流权威给出。

        返回待分发的 control 事件（分发在事件循环线程执行，Queue 非线程安全）。
        """
        if not context.cancel_requested:
            return None
        session = self._store.get_session(session_id)
        if session is None or session.lifecycle_state in _TERMINAL_LIFECYCLES:
            return None
        seq = self._store.append_event(
            session_id,
            role="user",
            kind="control",
            payload={"control": "cancel", "text": "已取消本轮任务"},
        )
        self._store.update_lifecycle(session_id, LIFECYCLE_CANCELLED)
        return self._store.get_event(session_id, seq)

    # ---- 事件映射（§7.2）---------------------------------------------------

    @staticmethod
    def _map_chunk(self, chunk: dict[str, Any]) -> tuple[str, str, dict[str, Any], str | None] | None:
        """Orchestrator SSE 块 → (role, kind, payload, lifecycle | None)。

        payload 白名单化：只保留可展示字段；``task_id`` / ``conversation_id``
        / ``instance_token`` 一律丢弃（VER-001）。
        """
        chunk_type = chunk.get("type")
        if chunk_type == "progress":
            payload = {key: chunk[key] for key in ("stage", "agent", "state", "text") if key in chunk}
            lifecycle = _PROGRESS_STATE_TO_LIFECYCLE.get(chunk.get("state", ""))
            return "orchestrator", "progress", payload, lifecycle
        if chunk_type == "result":
            text = str(chunk.get("text") or "")
            if chunk.get("waiting_input"):
                payload = {"text": text, "waiting_input": True}
                return "orchestrator", "ask", payload, LIFECYCLE_WAITING_INPUT
            error_code = chunk.get("downstream_error")
            if error_code:
                payload = {
                    "text": text,
                    "code": str(error_code),
                }
                return "orchestrator", "error", payload, LIFECYCLE_TECHNICAL_ERROR
            passed = chunk.get("evaluation_passed")
            if passed is True:
                payload = {"text": text, "evaluation_passed": True}
                return "orchestrator", "message", payload, LIFECYCLE_PASSED
            if passed is False:
                payload = {"text": text, "evaluation_passed": False}
                return "orchestrator", "message", payload, LIFECYCLE_UNMET
            if chunk.get("stopped_by_disconnect"):
                payload = {"text": text, "stopped": True}
                return "orchestrator", "message", payload, LIFECYCLE_CANCELLED
            return "orchestrator", "message", {"text": text}, None
        # 未知 type：降级为通用消息（VER-004），不丢弃整条流。
        fallback = str(chunk.get("text") or f"[未知事件类型：{chunk_type}]")
        return "orchestrator", "message", {"text": fallback, "unknown": True}, None
