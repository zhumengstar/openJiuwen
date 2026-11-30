"""A2A 原生取消传播与 Builder Session 清理通知处理。

- CancellationRegistry：纯 asyncio 实现（无信号量/平台 API，Windows 可移植），
  把 A2A 原生 Task 取消信号传播到实际执行过程；取消不删除已写入的工作区文件；
- SessionLifecycle：Builder Session 清理通知处理——清理本 Agent Session 的内部
  上下文与持久化状态，幂等，对已不存在的 Session 不报错，不删除工作区文件。
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ContractModel


class CancellationRegistry:
    """task_id -> asyncio.Event 的取消信号登记表（进程内、可移植）。

    A2A 服务端收到协议原生 Task 取消后调用 ``cancel``；执行过程在
    ``register`` 拿到的 Event 上等待/轮询，收到信号即停止执行。
    """

    def __init__(self) -> None:
        self._events: dict[str, asyncio.Event] = {}
        self._lock = asyncio.Lock()

    async def register(self, task_id: str) -> asyncio.Event:
        async with self._lock:
            event = self._events.get(task_id)
            if event is None:
                event = asyncio.Event()
                self._events[task_id] = event
            return event

    async def cancel(self, task_id: str) -> bool:
        """传播取消信号；返回是否有在执行的 Task 收到信号。"""
        async with self._lock:
            event = self._events.get(task_id)
        if event is None:
            return False
        event.set()
        return True

    async def unregister(self, task_id: str) -> None:
        async with self._lock:
            self._events.pop(task_id, None)

    async def is_cancelled(self, task_id: str) -> bool:
        async with self._lock:
            event = self._events.get(task_id)
        return bool(event and event.is_set())


class CleanupOutcome(ContractModel):
    """Session 清理结果（公共安全，无绝对路径）。"""

    session_id: str = ""
    cleared_in_memory: bool = False
    cleared_persisted: bool = False
    repeated: bool = False
    workspace_preserved: bool = True


class SessionLifecycle:
    """本 Agent Session 的生命周期处理（清理通知幂等、保留工作区文件）。"""

    def __init__(
        self,
        *,
        state_store: Any,
        sessions: dict[str, dict[str, Any]],
        workspace_root: Path,
    ) -> None:
        self._state_store = state_store
        self._sessions = sessions
        self._workspace_root = workspace_root
        self._cleaned: set[str] = set()
        self._lock = asyncio.Lock()

    async def handle_cleanup_notification(self, session_id: str) -> CleanupOutcome:
        """处理 Builder Session 清理通知。

        只清理本 Agent Session 的内部上下文与持久化状态；不删除、不遍历
        工作区文件；重复通知幂等返回，不报错。
        """
        async with self._lock:
            repeated = session_id in self._cleaned
            cleared_in_memory = self._sessions.pop(session_id, None) is not None
        try:
            persisted = await self._state_store.load(session_id)
        except Exception:
            persisted = None
        await self._state_store.delete(session_id)
        async with self._lock:
            self._cleaned.add(session_id)
        return CleanupOutcome(
            session_id=session_id,
            cleared_in_memory=cleared_in_memory,
            cleared_persisted=persisted is not None,
            repeated=repeated,
            workspace_preserved=True,
        )

    def workspace_root(self) -> Path:
        return self._workspace_root
