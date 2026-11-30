"""AgentApp 断连取消语义与 Builder Session 清理通知处理。

- 断连取消：openjiuwen-runtime-service 的 /query 端点在检测到客户端断连时
  set 传入 query 钩子的 ``cancel_event``（已按 0.1.0 源码核验）；业务实例把该
  Event 传入编排执行过程，执行过程观察到信号即停止。取消不删除已写入的工作区
  文件。该传播在业务实例（agent.py）内接线，本模块不另造取消信封；
- SessionLifecycle 持有**按 Session 粒度的串行化边界**（``session_critical_section``）：
  请求的"装载 + 修改 + 持久化"（agent.py 的 turn/artifact 保存、显式恢复）与
  清理通知处理共用同一把 Session 锁，二者绝不交错；
- 清理通知处理（``handle_cleanup_notification``）：在该 Session 临界区内、
  **任何可等待 I/O 之前**以纯同步段原子完成"弹出内存状态 + 幂等标记 + 推进
  清理代际"，随后才执行持久化 load/delete；临界区退出时内存与持久化一致
  （要么都在、要么都不在——持久化删除失败时回滚内存弹出并显式报错）。在途
  请求的后续保存在临界区内复检代际，发现推进即丢弃写入并记录
  （``dropped_after_session_clear``），绝不把已清理的 Session 复活成
  turns=0 + artifact；清理幂等、不删除工作区文件；清理后到达的新请求捕获
  新代际，正常开始新 Session；
- Workspace Context 消费：按 Runtime FEAT-002 已接受契约，会话工作区由受信
  调用方（WebUI 后端）创建并随每次调用提供宿主绝对路径，经
  ``deployment.context.adapter.receive_builder_context`` 接收校验后**原样使用**
  ——Agent 不在进程配置根下按 Session 派生目录、不创建工作区（缺失或不存在
  一律显式拒绝），对外交换只用 ``workspace_context()`` 的相对 locator ``.``。
"""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ContractModel, ErrorDetail

from deployment.context.adapter import (
    TrustedBuilderContext,
    TrustedContextError,
    receive_builder_context,
)


class CleanupOutcome(ContractModel):
    """Session 清理结果（公共安全，无绝对路径）。"""

    session_id: str = ""
    cleared_in_memory: bool = False
    cleared_persisted: bool = False
    repeated: bool = False
    workspace_preserved: bool = True


class SessionLifecycle:
    """本 Agent Session 的生命周期处理与按 Session 粒度的串行化边界。

    受信工作区按调用逐次接收校验（Runtime 不保存 ``session_id → workspace_root``
    映射，本 Agent 同样不保存）：调用方提供的实际 ``workspace_root`` 必须是
    WebUI 后端预先创建的宿主绝对目录，否则显式拒绝，不 fallback 自造。

    ``session_critical_section`` 是请求状态写入与清理通知共用的唯一串行化
    边界；锁表随 Session 生灭（临界区退出时回收已清理 Session 的空闲锁），
    不同 Session 持不同锁、互不阻塞。
    """

    def __init__(
        self,
        *,
        state_store: Any,
        sessions: dict[str, dict[str, Any]],
    ) -> None:
        self._state_store = state_store
        self._sessions = sessions
        self._cleaned: set[str] = set()
        # 清理代际：清理临界区的同步段（任何可等待 I/O 之前）单调推进；
        # 在途请求在首个临界区捕获代际，后续保存复检到推进即判定
        # "清理插在在途请求中间"，丢弃写入，绝不复活已清理 Session。
        self._generations: dict[str, int] = {}
        self._session_locks: dict[str, asyncio.Lock] = {}
        self._session_locks_guard = asyncio.Lock()

    @property
    def state_store(self):
        return self._state_store

    @property
    def sessions(self):
        return self._sessions

    # ------------------------------------------------- 按 Session 串行化边界

    @asynccontextmanager
    async def session_critical_section(self, session_key: str) -> AsyncIterator[None]:
        """按 Session 粒度的互斥临界区：请求状态写入与清理通知共用。

        同 Session 的并发调用在此串行，持久化写入按临界区顺序完成，不会出现
        过期副本后写入导致的持久化倒退；不同 Session 持不同锁，互不阻塞。
        本锁不可重入：/reset_conversation 与清理通知是独立入口，正常调用链
        不会从持有该锁的上下文中再次进入（测试注入清理时必须经独立任务）。
        """
        async with self._session_locks_guard:
            lock = self._session_locks.get(session_key)
            if lock is None:
                lock = asyncio.Lock()
                self._session_locks[session_key] = lock
        try:
            async with lock:
                yield
        finally:
            # 锁表随 Session 生灭：内存状态已清理、锁空闲且无排队等待者时
            # 回收表项（有等待者时保留，等待者仍持有本锁的临界区），锁表
            # 规模随活跃 Session 数有界。
            async with self._session_locks_guard:
                is_inactive = session_key not in self._sessions
                has_no_waiters = not getattr(lock, "_waiters", None)
                is_registered_lock = self._session_locks.get(session_key) is lock
                can_collect = is_inactive and not lock.locked()
                may_remove_lock = all((can_collect, has_no_waiters, is_registered_lock))
                if may_remove_lock:
                    self._session_locks.pop(session_key, None)

    def session_generation(self, session_id: str) -> int:
        """该 Session 的清理代际（清理临界区同步段单调推进）。"""
        return self._generations.get(session_id, 0)

    def has_pending_section_waiter(self, session_id: str) -> bool:
        """该 Session 临界区是否已有排队等待者（并发回归测试观测用）。"""
        lock = self._session_locks.get(session_id)
        waiters = getattr(lock, "_waiters", None) if lock is not None else None
        return bool(lock is not None and lock.locked() and waiters)

    # ------------------------------------------------------- 清理通知处理

    async def handle_cleanup_notification(self, session_id: str) -> CleanupOutcome:
        """处理 Builder Session 清理通知（与请求状态写入同一 Session 临界区）。

        同步段（任何可等待 I/O 之前）原子完成：弹出内存状态 + 幂等标记 +
        推进清理代际——从此刻起，在途请求的任何后续保存都会因代际复检失败
        被丢弃，不可能在清理的 load/delete 窗口内复活内存状态。随后才执行
        持久化 load/delete；删除失败时回滚内存弹出并显式报错，保证临界区
        退出时内存与持久化一致（要么都在、要么都不在）。不删除、不遍历
        工作区文件；重复通知幂等返回，不报错。
        """
        async with self.session_critical_section(session_id):
            repeated = session_id in self._cleaned
            previous_generation = self._generations.get(session_id)
            evicted = self._sessions.pop(session_id, None)
            cleared_in_memory = evicted is not None
            self._cleaned.add(session_id)
            self._generations[session_id] = self._generations.get(session_id, 0) + 1
            try:
                persisted = await self._state_store.load(session_id)
            except Exception:
                persisted = None
            try:
                await self._state_store.delete(session_id)
            except Exception:
                # 持久化删除失败：完整回滚清理同步段，保持数据与生命周期
                # 元数据都与清理前一致；后续重试仍是一次有效清理。
                if evicted is not None:
                    self._sessions[session_id] = evicted
                if repeated:
                    self._cleaned.add(session_id)
                else:
                    self._cleaned.discard(session_id)
                if previous_generation is None:
                    self._generations.pop(session_id, None)
                else:
                    self._generations[session_id] = previous_generation
                raise
        return CleanupOutcome(
            session_id=session_id,
            cleared_in_memory=cleared_in_memory,
            cleared_persisted=persisted is not None,
            repeated=repeated,
            workspace_preserved=True,
        )

    @staticmethod
    def receive_session_context(
        self,
        *,
        session_id: str,
        workspace_root: str | None,
        source: str,
    ) -> TrustedBuilderContext:
        """接收并校验调用方提供的可信 Builder Context（受信工作区原样使用）。

        - ``workspace_root`` 缺失（调用方未提供）时显式拒绝，不 fallback 到
          进程配置根自造目录；
        - 非绝对路径、不存在或不是目录的工作区由
          ``receive_builder_context`` 显式拒绝（工作区由 WebUI 后端预先创建，
          Agent 不创建用户工作区）；
        - 工作区只从受信入口字段取得；浏览器或普通 Agent 消息中携带的绝对
          工作目录不是可信输入，本函数不接受任何消息侧覆盖。
        """
        if workspace_root is None or not str(workspace_root).strip():
            raise TrustedContextError(
                ErrorDetail(
                    code="orchestrator.workspace_missing",
                    message=(
                        "trusted caller must provide the session workspace root "
                        "with the request; the agent does not create workspaces"
                    ),
                    field="workspace_root",
                )
            )
        return receive_builder_context(
            session_id=session_id,
            workspace_root=str(workspace_root),
            source=source,
        )

    @staticmethod
    def session_workspace_root(context: TrustedBuilderContext) -> Path:
        """该 Session 的受信工作区根（原样返回，不派生、不创建）。

        宿主绝对路径仅进程内使用，不落公共消息/日志/报告；对外交换一律使用
        ``context.workspace_context()`` 的相对 locator（``.``）。
        """
        return context.workspace_root_path()
