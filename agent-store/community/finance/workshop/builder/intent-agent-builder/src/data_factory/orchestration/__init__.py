"""Task orchestration: create, schedule via openjiuwen Workflow, cancel, sync."""

from __future__ import annotations

import threading
import time
from pathlib import Path
from typing import Any

from data_factory.artifacts import create_task_workspace
from data_factory.constants import (
    DEFAULT_SYNC_TIMEOUT_SEC,
    DEFAULT_TASK_RETENTION_HOURS,
    TaskResult,
    TaskStatus,
)
from data_factory.context import TaskContext, TaskStore
from data_factory.delivery import project_delivery
from data_factory.mapping import required_value
from data_factory.orchestration.workflow_runner import (
    finalize_runtime,
    run_workflow_for_task,
)


class Orchestrator:
    def __init__(
        self,
        store: TaskStore | None = None,
        *,
        checkpointer: Any | None = None,
    ) -> None:
        self.store = store or TaskStore()
        self._checkpointer = checkpointer
        self._workers: dict[str, threading.Thread] = {}
        self._lock = threading.RLock()

    def submit(self, normalized: dict[str, Any], *, auto_run: bool = True) -> TaskContext:
        config = required_value(normalized, "config", context="normalized config")
        env = config.get("environment") or {}
        base_work = env.get("work_dir") or str(Path.cwd() / "data_factory_work")
        retention = float(env.get("task_retention_hours", DEFAULT_TASK_RETENTION_HOURS))
        self.store.retention_hours = retention

        ctx = self.store.create(
            run_mode=required_value(normalized, "run_mode", context="normalized run mode"),
            work_dir=base_work,
            session_id=normalized.get("session_id"),
            config=config,
            inputs=required_value(normalized, "inputs", context="normalized inputs"),
            intent_catalog_ref=(
                normalized.get("intent_catalog_ref") or (normalized.get("inputs") or {}).get("intent_catalog_ref")
            ),
        )
        session_scoped = bool(normalized.get("session_scoped") or env.get("session_scoped"))
        if session_scoped:
            from data_factory.artifacts import stage_output_dir

            stage_output_dir(base_work)
            Path(base_work, "inputs").mkdir(parents=True, exist_ok=True)
            ctx.work_dir = base_work
        else:
            task_dir = create_task_workspace(base_work, ctx.task_id)
            ctx.work_dir = str(task_dir)
        if auto_run:
            # L1: async-primary — return immediately with running status.
            worker = threading.Thread(
                target=self._run_worker,
                args=(ctx.task_id,),
                name=f"data-factory-{ctx.task_id}",
                daemon=True,
            )
            with self._lock:
                self._workers[ctx.task_id] = worker
            worker.start()
        return ctx

    def _run_worker(self, task_id: str) -> None:
        try:
            ctx = self.store.get(task_id)
            if ctx is None:
                return
            self._run(ctx)
        finally:
            with self._lock:
                self._workers.pop(task_id, None)

    def run_task(self, task_id: str) -> TaskContext | None:
        ctx = self.store.get(task_id)
        if ctx is None:
            return None
        if ctx.task_status != TaskStatus.RUNNING.value:
            return ctx
        self._run(ctx)
        return ctx

    def _run(self, ctx: TaskContext) -> None:
        """Execute stages via openjiuwen Workflow; Orchestrator owns final status."""
        rt = None
        try:
            rt = run_workflow_for_task(ctx, checkpointer=self._checkpointer)
        except Exception as exc:  # noqa: BLE001 — map hard failures to failed
            payload = self._result_payload(ctx, issues=None)
            payload["error"] = str(exc)
            payload["error_type"] = type(exc).__name__
            self._complete_if_running(ctx, TaskResult.FAILED.value, payload)
            return
        finally:
            finalize_runtime(ctx.task_id)

        if rt is None:
            return

        if rt.error is not None:
            payload = self._result_payload(ctx, issues=None)
            payload["error"] = str(rt.error)
            payload["error_type"] = type(rt.error).__name__
            self._complete_if_running(ctx, TaskResult.FAILED.value, payload)
            return

        if ctx.cancel_requested or rt.cancelled:
            self._complete_if_running(ctx, TaskResult.CANCELLED.value, self._result_payload(ctx))
        elif rt.issues:
            payload = self._result_payload(ctx, issues=rt.issues)
            payload["issues"] = rt.issues
            self._complete_if_running(ctx, TaskResult.COMPLETED_WITH_ISSUES.value, payload)
        else:
            self._complete_if_running(
                ctx,
                TaskResult.SUCCESS.value,
                self._result_payload(ctx, issues=[]),
            )

    def _complete_if_running(self, ctx: TaskContext, result: str, payload: dict[str, Any]) -> None:
        with self._lock:
            if ctx.task_status == TaskStatus.COMPLETED.value:
                return
            ctx.mark_completed(result, payload)

    @staticmethod
    def _result_payload(ctx: TaskContext, *, issues: list[dict[str, Any]] | None = None) -> dict[str, Any]:
        issue_list = list(issues) if issues is not None else []
        delivery = project_delivery(
            run_mode=ctx.run_mode,
            artifacts=dict(ctx.artifacts),
            issues=issue_list,
        )
        payload = {
            "task_id": ctx.task_id,
            "task_status": ctx.task_status,
            "task_result": ctx.task_result,
            "run_mode": ctx.run_mode,
            "artifacts": dict(ctx.artifacts),
            "delivery": delivery,
            "probe_log": list(ctx.probe_log),
        }
        for key, val in ctx.result_payload.items():
            if key not in payload and val is not None:
                payload[key] = val
        return payload

    def get_status(self, task_id: str) -> dict[str, Any] | None:
        ctx = self.store.get(task_id)
        if ctx is None:
            return None
        out: dict[str, Any] = {
            "task_id": task_id,
            "task_status": ctx.task_status,
        }
        if ctx.task_status == TaskStatus.COMPLETED.value:
            out["task_result"] = ctx.task_result
        return out

    def get_result(self, task_id: str) -> dict[str, Any] | None:
        ctx = self.store.get(task_id)
        if ctx is None:
            return None
        payload = dict(ctx.result_payload) if ctx.result_payload else self._result_payload(ctx)
        payload["task_id"] = ctx.task_id
        payload["task_status"] = ctx.task_status
        payload["task_result"] = ctx.task_result
        return payload

    def wait_until_complete(
        self, task_id: str, *, timeout_sec: float = DEFAULT_SYNC_TIMEOUT_SEC
    ) -> dict[str, Any] | None:
        deadline = time.monotonic() + float(timeout_sec)
        while time.monotonic() < deadline:
            ctx = self.store.get(task_id)
            if ctx is None:
                return None
            if ctx.task_status == TaskStatus.COMPLETED.value:
                return self.get_result(task_id)
            time.sleep(0.01)
        ctx = self.store.get(task_id)
        if ctx is None:
            return None
        return {
            "ok": False,
            "timeout": True,
            "task_id": task_id,
            "message": f"wait exceeded {timeout_sec}s; task may still be running",
            "task_status": ctx.task_status,
            "task_result": ctx.task_result,
        }

    def cancel(self, task_id: str) -> dict[str, Any]:
        """Request cooperative cancellation without forging a terminal state.

        Stage execution runs in a Python thread and can only observe the flag at
        an agreed stage boundary. The worker remains responsible for publishing
        the final cancelled result after it has actually stopped.
        """
        ctx = self.store.get(task_id)
        if ctx is None:
            return {"ok": False, "message": "task not found", "cancelled": False}
        if ctx.task_status == TaskStatus.COMPLETED.value:
            cancelled = ctx.task_result == TaskResult.CANCELLED.value
            return {
                "ok": True,
                "cancelled": cancelled,
                "task_id": task_id,
                "task_status": ctx.task_status,
                "task_result": ctx.task_result,
            }
        self.store.request_cancel(task_id)
        ctx.cancel_requested = True
        return {
            "ok": True,
            "cancelled": ctx.task_result == TaskResult.CANCELLED.value,
            "cancel_requested": True,
            "task_id": task_id,
            "task_status": ctx.task_status,
            "task_result": ctx.task_result,
        }

    def sync_execute(self, normalized: dict[str, Any], timeout_sec: float | None = None) -> dict[str, Any]:
        config = required_value(normalized, "config", context="normalized config")
        env = config.get("environment") or {}
        timeout = float(
            timeout_sec if timeout_sec is not None else env.get("sync_timeout_sec", DEFAULT_SYNC_TIMEOUT_SEC)
        )
        ctx = self.submit(normalized)
        waited = self.wait_until_complete(ctx.task_id, timeout_sec=timeout)
        if waited is None:
            return {"ok": False, "message": "task not found"}
        if waited.get("timeout"):
            return waited
        return waited
