# -*- coding: utf-8 -*-
"""TaskWorker：调查任务排队、单并发执行、暂停/恢复/取消、checkpoint。

事件桥：worker 产生事件 -> SSE bus -> AG-UI SSE + 案件事件总线。
"""
from __future__ import annotations

import asyncio
import json
import logging
import threading
import time
import uuid
from collections import defaultdict, deque
from typing import Any, Callable, Dict, List, Optional

from state_store import StateStore, now_iso, new_id
from domain import CaseContext
from agent import CaseAgent, TaskCancelled

logger = logging.getLogger(__name__)

EventHandler = Callable[[str, Dict[str, Any]], None]

MAX_CONCURRENT_PER_CASE = 1  # 同案件单并发


class EventBus:
    """进程内事件总线（跨线程安全）：worker 线程发布，SSE loop 消费。

    每个主题保留最近 REPLAY_MAX 条已发布事件，订阅时先回放缓存：
    消除"任务先完成、SSE 后订阅"的竞态（订阅方仍能收到全量事件流）。
    """

    REPLAY_MAX = 200

    def __init__(self):
        self._subs: Dict[str, List[asyncio.Queue]] = defaultdict(list)
        self._loop_of: Dict[int, asyncio.AbstractEventLoop] = {}
        self._replay: Dict[str, List[Dict[str, Any]]] = {}
        self._lock = threading.Lock()

    def subscribe(self, topic: str) -> asyncio.Queue:
        q: asyncio.Queue = asyncio.Queue(maxsize=500)
        loop = asyncio.get_running_loop()
        with self._lock:
            for item in self._replay.get(topic, []):
                q.put_nowait(item)  # 回放订阅前已发布的事件
            self._subs[topic].append(q)
            self._loop_of[id(q)] = loop
        return q

    def unsubscribe(self, topic: str, q: asyncio.Queue):
        with self._lock:
            if q in self._subs[topic]:
                self._subs[topic].remove(q)
            self._loop_of.pop(id(q), None)

    def publish(self, topic: str, data: Dict[str, Any]):
        with self._lock:
            item = {"topic": topic, **data}
            buf = self._replay.setdefault(topic, [])
            buf.append(item)
            if len(buf) > self.REPLAY_MAX:
                del buf[:len(buf) - self.REPLAY_MAX]
            targets = [(q, self._loop_of.get(id(q))) for q in self._subs.get(topic, [])]
        for q, loop in targets:
            if loop is None or loop.is_closed():
                continue
            try:
                loop.call_soon_threadsafe(self._put, q, item)
            except RuntimeError:
                pass  # loop 正在关闭

    @staticmethod
    def _put(q: asyncio.Queue, item: Dict[str, Any]):
        try:
            q.put_nowait(item)
        except asyncio.QueueFull:
            pass


class TaskWorker:
    """后台任务执行器（独立线程 + 事件循环）。

    workspace_id 用于事件总线主题前缀（REQ-0039.2：两空间同 caseId
    的事件流互不串流）；缺省空串以兼容既有直连用法（主题格式不变）。
    """

    def __init__(self, store: StateStore, agent: CaseAgent, bus: EventBus,
                 workspace_id: str = ""):
        self.store = store
        self.agent = agent
        self.bus = bus
        self.workspace_id = workspace_id
        self._queue: deque = deque()
        self._lock = threading.Lock()
        self._running_cases: Dict[str, str] = {}  # case_id -> task_id
        self._control: Dict[str, Dict[str, Any]] = {}  # task_id -> {"pause":bool, "cancel":bool}
        self._thread: Optional[threading.Thread] = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._started = False

    @property
    def _topic_prefix(self) -> str:
        return f"{self.workspace_id}:" if self.workspace_id else ""

    # ------------------------------------------------ lifecycle
    def start(self):
        if self._started:
            return
        self._started = True
        self._thread = threading.Thread(target=self._run_loop, daemon=True, name="task-worker")
        self._thread.start()

    def _run_loop(self):
        self._loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self._loop)
        self._loop.run_until_complete(self._worker())

    async def _worker(self):
        while True:
            task_id = None
            with self._lock:
                # 快照迭代，避免 deque 在迭代中被修改（G02：deque mutated during iteration）
                for cand in list(self._queue):
                    if cand in self._running_cases.values():
                        continue
                    ctl = self._control.get(cand, {})
                    if ctl.get("cancel"):
                        # 队列中直接取消
                        self._queue.remove(cand)
                        self._control.pop(cand, None)
                        t = self.store.query_one(
                            "SELECT case_id FROM tasks WHERE task_id=?", (cand,))
                        if t:
                            self.store.update_row("tasks", "task_id", cand,
                                                  status="cancelled",
                                                  current_step="已取消（排队中）",
                                                  finished_at=now_iso())
                            self._publish_task(cand, "cancelled")
                        continue
                    if ctl.get("pause"):
                        continue  # 暂停中的排队任务不出队
                    task_id = cand
                    self._queue.remove(cand)
                    break
            if task_id is None:
                await asyncio.sleep(0.2)
                continue
            await self._execute(task_id)

    # ------------------------------------------------ restart recovery
    def recover_interrupted(self) -> int:
        """启动时恢复：孤儿 running/paused -> interrupted；排队任务重新入内存队列。"""
        rows = self.store.query(
            "SELECT task_id, case_id FROM tasks WHERE status IN ('running','paused')")
        for r in rows:
            self.store.update_row("tasks", "task_id", r["task_id"],
                                  status="interrupted",
                                  current_step="进程重启中断，可恢复",
                                  finished_at=now_iso())
            self.store.audit(r["case_id"], "task.interrupted", task_id=r["task_id"],
                             payload={"reason": "process restart"})
        queued = self.store.query(
            "SELECT task_id FROM tasks WHERE status='queued' ORDER BY created_at")
        with self._lock:
            for r in queued:
                if r["task_id"] not in self._queue:
                    self._queue.append(r["task_id"])
                    self._control[r["task_id"]] = {"pause": False, "cancel": False}
        return len(rows)

    # ------------------------------------------------ API
    def enqueue(self, case_id: str, kind: str, query: str, trigger: str = "chat") -> Dict[str, Any]:
        task_id = new_id("task")
        run_id = new_id("run")
        cycle_id = new_id("cyc")
        self.store.insert("tasks", {
            "task_id": task_id, "case_id": case_id, "run_id": run_id,
            "cycle_id": cycle_id, "kind": kind, "trigger": trigger,
            "query": query, "status": "queued", "progress": 0,
            "created_at": now_iso(),
        })
        self.store.insert("investigation_cycles", {
            "cycle_id": cycle_id, "case_id": case_id, "kind": kind,
            "status": "open", "created_at": now_iso(),
        })
        self.store.audit(case_id, "task.created", run_id=run_id, task_id=task_id,
                         payload={"kind": kind, "trigger": trigger, "query": query[:120],
                                  "cycleId": cycle_id})
        with self._lock:
            self._queue.append(task_id)
            self._control[task_id] = {"pause": False, "cancel": False}
        self._publish_task(task_id, "queued")
        return {"taskId": task_id, "runId": run_id, "cycleId": cycle_id}

    def control(self, task_id: str, action: str) -> Dict[str, Any]:
        task = self.store.query_one("SELECT * FROM tasks WHERE task_id=?", (task_id,))
        if not task:
            return {"ok": False, "error": "task not found"}
        status = task["status"]
        if status in ("completed", "failed", "cancelled"):
            return {"ok": False, "error": f"task already {status}"}
        with self._lock:
            in_memory = task_id in self._control
            queued = task_id in self._queue
            if action == "pause":
                if not in_memory:
                    return {"ok": False, "error": "task not active in worker"}
                self._control[task_id]["pause"] = True
            elif action == "resume":
                if in_memory:
                    self._control[task_id]["pause"] = False
            elif action == "cancel":
                if in_memory:
                    self._control[task_id]["cancel"] = True
                if queued:
                    # 排队中取消：直接出队并落终态，不影响执行器
                    try:
                        self._queue.remove(task_id)
                    except ValueError:
                        pass
                    self._control.pop(task_id, None)
            else:
                return {"ok": False, "error": "action must be pause|resume|cancel"}
        if action == "pause":
            if status not in ("queued", "running", "paused"):
                return {"ok": False, "error": f"cannot pause task in {status}"}
            self.store.update_row("tasks", "task_id", task_id, status="paused")
            self.store.audit(task["case_id"], "task.paused", task_id=task_id, payload={})
            self._publish_task(task_id, "paused")
        elif action == "resume":
            if status == "interrupted":
                # 重启后恢复：重新入队安全续跑
                self.store.update_row("tasks", "task_id", task_id,
                                      status="queued", finished_at=None)
                with self._lock:
                    if task_id not in self._queue:
                        self._queue.append(task_id)
                        self._control[task_id] = {"pause": False, "cancel": False}
                self.store.audit(task["case_id"], "task.resumed", task_id=task_id,
                                 payload={"from": "interrupted"})
                self._publish_task(task_id, "queued")
            elif status == "paused":
                self.store.update_row("tasks", "task_id", task_id, status="running")
                self.store.audit(task["case_id"], "task.resumed", task_id=task_id, payload={})
                self._publish_task(task_id, "running")
            else:
                return {"ok": False, "error": f"cannot resume task in {status}"}
        elif action == "cancel":
            self.store.update_row("tasks", "task_id", task_id,
                                  status="cancelled",
                                  current_step="已取消" if status != "queued" else "已取消（排队中）",
                                  finished_at=now_iso())
            self.store.audit(task["case_id"], "task.cancelled", task_id=task_id, payload={})
            self._publish_task(task_id, "cancelled")
        return {"ok": True, "action": action, "taskId": task_id}

    def get_task(self, task_id: str) -> Optional[Dict[str, Any]]:
        return self.store.query_one("SELECT * FROM tasks WHERE task_id=?", (task_id,))

    def list_tasks(self, case_id: Optional[str] = None) -> List[Dict[str, Any]]:
        if case_id:
            rows = self.store.query(
                "SELECT * FROM tasks WHERE case_id=? ORDER BY created_at DESC LIMIT 50",
                (case_id,))
        else:
            rows = self.store.query("SELECT * FROM tasks ORDER BY created_at DESC LIMIT 50")
        return [self.task_out(r) for r in rows]

    # ------------------------------------------------ execution
    async def _execute(self, task_id: str):
        task = self.store.query_one("SELECT * FROM tasks WHERE task_id=?", (task_id,))
        if not task or task["status"] in ("cancelled", "completed", "failed"):
            return
        case_id = task["case_id"]
        with self._lock:
            if case_id in self._running_cases:
                # 重新排队等待
                self._queue.append(task_id)
                return
            self._running_cases[case_id] = task_id

        try:
            ctl = self._control.get(task_id, {})
            if ctl.get("cancel"):
                return
            self.store.update_row("tasks", "task_id", task_id,
                                  status="running", started_at=now_iso(),
                                  progress=5, current_step="初始化调查上下文")
            self.store.audit(case_id, "task.started", run_id=task["run_id"],
                             task_id=task_id, payload={"trigger": task["trigger"]})
            self._publish_task(task_id, "running")

            # R17/B3：workspace 贯穿 TaskWorker → CaseContext → Memory
            # （scope/session 前缀隔离），两空间同 caseId 记忆互不串用
            ctx = CaseContext(self.store, case_id, task["cycle_id"],
                              task["run_id"], task_id, mode=self.agent.mode,
                              workspace=self.workspace_id or "business")
            events: List[Dict[str, Any]] = []
            # 续跑状态（G02/R3）：从 checkpoint 恢复本周期已完成工具集合，
            # interrupted→resume 重入执行时据此跳过已完成工具调用
            completed_tools: set = set()
            if task.get("checkpoint"):
                try:
                    prev_ckpt = json.loads(task["checkpoint"])
                    completed_tools.update(prev_ckpt.get("completedTools") or [])
                except Exception:
                    logger.debug("解析任务 checkpoint 失败，按无完成工具处理",
                                 exc_info=True)
                    pass

            def on_event(kind: str, data: Dict[str, Any]):
                evt = {"kind": kind, **data, "ts": now_iso()}
                events.append(evt)
                self._persist_task_event(task_id, case_id, task, evt)
                # R17/B4：run 事件桥主题带 workspace 前缀，与 AG-UI SSE
                # /agui/run 及 /api/tasks/{id}/stream 的订阅主题一致
                # （原无前缀发布 → 两端订阅永不匹配，工具/文本流全部丢失）
                self.bus.publish(f"{self._topic_prefix}run:{task['run_id']}",
                                 {"event": evt})
                self.bus.publish(f"{self._topic_prefix}case:{case_id}", {"topic": "run_progress",
                                                     "taskId": task_id,
                                                     "runId": task["run_id"], "event": evt})
                # 更新进度
                if kind == "tool_call":
                    self.store.update_row("tasks", "task_id", task_id,
                                          current_step=f"调用工具 {data.get('name')}")
                elif kind == "version_landed":
                    self.store.update_row("tasks", "task_id", task_id, progress=90)
                if kind == "tool_result" and data.get("status") == "ok" \
                        and data.get("name"):
                    completed_tools.add(data["name"])
                # checkpoint 持久化
                # （G02/R3：checkpoint 只保留最近 50 条摘要 + 已完成工具集，
                #  供续跑跳过与轻量预览；完整轨迹在 task_events 表）
                self.store.update_row("tasks", "task_id", task_id,
                                      checkpoint=json.dumps(
                                          {"events": events[-50:],
                                           "completedTools": sorted(completed_tools)},
                                          ensure_ascii=False))

            # real 模式：工具执行时实时发 tool_call/tool_result 事件
            def on_tool_event(tool: str, args: Dict[str, Any], status: str):
                on_event("tool_call", {"name": tool, "args": args})
                on_event("tool_result", {"name": tool, "status": status})
            ctx.on_tool_event = on_tool_event

            result = None
            try:
                def control_probe() -> str:
                    ctl = self._control.get(task_id, {})
                    if ctl.get("cancel"):
                        return "cancel"
                    if ctl.get("pause"):
                        return "paused"
                    return "run"

                result = await self.agent.run(ctx, task["query"] or "",
                                              task["kind"], on_event, control_probe,
                                              resume_state={
                                                  "completedTools":
                                                      sorted(completed_tools)})
            except TaskCancelled:
                self.store.update_row("tasks", "task_id", task_id,
                                      status="cancelled", current_step="已取消",
                                      finished_at=now_iso())
                self._publish_task(task_id, "cancelled")
                return

            # 检查取消：若版本已落版则保留完成态（取消过晚不丢结果）
            ctl = self._control.get(task_id, {})
            version = result.get("version") if result else None
            if ctl.get("cancel") and not version:
                self.store.update_row("tasks", "task_id", task_id,
                                      status="cancelled", current_step="已取消",
                                      finished_at=now_iso())
                self._publish_task(task_id, "cancelled")
                return

            if version:
                self.bus.publish(f"{self._topic_prefix}case:{case_id}", {
                    "topic": "version_landed", "taskId": task_id,
                    "version": version, "riskLevel": result.get("riskLevel"),
                    "reason": result.get("reason", "")})
            self.store.update_row("tasks", "task_id", task_id,
                                  status="completed", progress=100,
                                  current_step="完成", finished_at=now_iso())
            self.store.audit(case_id, "task.completed", run_id=task["run_id"],
                             task_id=task_id, version_id=version,
                             payload={"version": version,
                                      "evidenceCount": result.get("evidenceCount", 0)})
            self._publish_task(task_id, "completed")
        except Exception as e:  # noqa: BLE001
            self.store.update_row("tasks", "task_id", task_id, status="failed",
                                  error=str(e)[:500], finished_at=now_iso())
            self.store.audit(case_id, "task.failed", task_id=task_id,
                             payload={"error": str(e)[:300]})
            self._publish_task(task_id, "failed")
        finally:
            with self._lock:
                self._running_cases.pop(case_id, None)
                self._control.pop(task_id, None)

    def _publish_task(self, task_id: str, status: str):
        task = self.store.query_one(
            "SELECT task_id, case_id, status, progress, current_step, kind FROM tasks"
            " WHERE task_id=?", (task_id,))
        if not task:
            return
        self.bus.publish(f"{self._topic_prefix}case:{task['case_id']}", {
            "topic": "task_status",
            "taskId": task_id, "status": status,
            "progress": task["progress"], "currentStep": task["current_step"]})

    def _persist_task_event(self, task_id: str, case_id: str,
                            task: Dict[str, Any], evt: Dict[str, Any]):
        """任务事件流持久化（G02/R3）：全量落 task_events 表，跨重启不丢。

        恢复续跑的事件继续按 seq 递增追加；失败不阻断调查主流程。
        """
        try:
            seq = (self.store.query_one(
                "SELECT COALESCE(MAX(seq), 0) AS s FROM task_events WHERE task_id=?",
                (task_id,))["s"] or 0) + 1
            self.store.insert("task_events", {
                "event_id": new_id("tev"), "task_id": task_id, "case_id": case_id,
                "cycle_id": task["cycle_id"], "run_id": task["run_id"],
                "seq": seq, "kind": str(evt.get("kind", "")),
                "data_json": json.dumps(evt, ensure_ascii=False),
                "created_at": str(evt.get("ts") or now_iso())})
        except Exception:
            logger.debug("持久化任务事件失败，忽略该次写入", exc_info=True)
            pass

    @staticmethod
    def task_out(r: Dict[str, Any]) -> Dict[str, Any]:
        checkpoint = None
        if r.get("checkpoint"):
            try:
                checkpoint = json.loads(r["checkpoint"])
            except Exception:
                checkpoint = None
        return {
            "taskId": r["task_id"], "caseId": r["case_id"], "runId": r["run_id"],
            "cycleId": r["cycle_id"], "kind": r["kind"], "trigger": r["trigger"],
            "query": r["query"], "status": r["status"], "progress": r["progress"],
            "currentStep": r["current_step"], "error": r["error"],
            "checkpoint": checkpoint,
            "createdAt": r["created_at"], "startedAt": r["started_at"],
            "finishedAt": r["finished_at"],
        }
