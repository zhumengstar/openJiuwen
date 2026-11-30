"""Task context model and in-memory store (legacy 0.1.0).

0.1.1: AgentSessionContext, SessionStore, SessionCleaner -> context/agent_session.py
0.1.1: WorkspaceManager -> context/workspace.py
"""

from __future__ import annotations

from copy import deepcopy
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta, timezone
from threading import RLock
from typing import Any
from uuid import uuid4

from data_factory.constants import (
    DEFAULT_TASK_RETENTION_HOURS,
    TaskStatus,
)


@dataclass
class TaskContext:
    task_id: str
    run_mode: str
    work_dir: str
    session_id: str | None = None
    config: dict[str, Any] = field(default_factory=dict)
    inputs: dict[str, Any] = field(default_factory=dict)
    intent_catalog_ref: str | None = None
    artifacts: dict[str, str] = field(default_factory=dict)
    similarity_result: dict[str, Any] | None = None
    task_status: str = TaskStatus.RUNNING.value
    task_result: str | None = None
    cancel_requested: bool = False
    probe_log: list[dict[str, Any]] = field(default_factory=list)
    created_at: datetime = field(default_factory=lambda: datetime.now(UTC))
    completed_at: datetime | None = None
    result_payload: dict[str, Any] = field(default_factory=dict)

    def mark_completed(self, result: str, payload: dict[str, Any] | None = None) -> None:
        self.task_status = TaskStatus.COMPLETED.value
        self.task_result = result
        self.completed_at = datetime.now(UTC)
        if payload is not None:
            payload = dict(payload)
            payload["task_status"] = self.task_status
            payload["task_result"] = self.task_result
            payload["task_id"] = self.task_id
            self.result_payload = payload
        else:
            self.result_payload = {
                "task_id": self.task_id,
                "task_status": self.task_status,
                "task_result": self.task_result,
                "run_mode": self.run_mode,
                "artifacts": dict(self.artifacts),
                "probe_log": list(self.probe_log),
            }


class TaskStore:
    """In-process task context store with optional retention cleanup."""

    def __init__(self, retention_hours: float = DEFAULT_TASK_RETENTION_HOURS) -> None:
        self._lock = RLock()
        self._tasks: dict[str, TaskContext] = {}
        self.retention_hours = retention_hours

    def create(
        self,
        *,
        run_mode: str,
        work_dir: str,
        config: dict[str, Any],
        inputs: dict[str, Any],
        intent_catalog_ref: str | None,
        session_id: str | None = None,
    ) -> TaskContext:
        task_id = str(uuid4())
        ctx = TaskContext(
            task_id=task_id,
            run_mode=run_mode,
            work_dir=work_dir,
            session_id=session_id,
            config=deepcopy(config),
            inputs=deepcopy(inputs),
            intent_catalog_ref=intent_catalog_ref,
            similarity_result=None,
        )
        with self._lock:
            self._tasks[task_id] = ctx
        return ctx

    def get(self, task_id: str) -> TaskContext | None:
        with self._lock:
            self._purge_expired_unlocked()
            ctx = self._tasks.get(task_id)
            return ctx

    def request_cancel(self, task_id: str) -> bool:
        with self._lock:
            ctx = self._tasks.get(task_id)
            if ctx is None:
                return False
            ctx.cancel_requested = True
            return True

    def _purge_expired_unlocked(self) -> None:
        cutoff = datetime.now(UTC) - timedelta(hours=self.retention_hours)
        expired = [
            tid for tid, ctx in self._tasks.items() if ctx.completed_at is not None and ctx.completed_at < cutoff
        ]
        for tid in expired:
            del self._tasks[tid]
