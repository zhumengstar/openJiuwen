"""openjiuwen Workflow orchestration (V0 DAG)."""

from __future__ import annotations

import asyncio
import threading
import time
from types import SimpleNamespace

from data_factory.boundary import wait_for_completion_async
from data_factory.constants import TaskResult, TaskStatus
from data_factory.context import TaskContext
from data_factory.orchestration import Orchestrator
from data_factory.orchestration.graphs import build_workflow_for_mode
from data_factory.orchestration.runtime import (
    WorkflowRuntime,
    pop_runtime,
    register_runtime,
)


def test_build_full_pipeline_workflow_has_conditional_after_inspection():
    ctx = TaskContext(
        task_id="wf-test-001",
        run_mode="full_pipeline",
        work_dir=".",
        config={},
        inputs={},
    )
    register_runtime(WorkflowRuntime(ctx=ctx))

    async def _build():
        wf = build_workflow_for_mode(run_mode="full_pipeline", task_id=ctx.task_id)
        assert wf.card.id.startswith("data-factory-full_pipeline")

    try:
        asyncio.run(_build())
    finally:
        pop_runtime(ctx.task_id)


def test_build_single_stage_workflows():
    async def _build_all():
        for mode in (
            "data_synthesis",
            "data_inspection",
            "sample_dedupe",
            "dataset_split",
        ):
            ctx = TaskContext(
                task_id=f"wf-{mode}",
                run_mode=mode,
                work_dir=".",
                config={},
                inputs={},
            )
            register_runtime(WorkflowRuntime(ctx=ctx))
            try:
                wf = build_workflow_for_mode(run_mode=mode, task_id=ctx.task_id)
                assert mode in wf.card.name
            finally:
                pop_runtime(ctx.task_id)

    asyncio.run(_build_all())


def test_cancel_waits_for_inner_worker_terminal_state(tmp_path, monkeypatch):
    """Cancellation is propagated and acknowledged only after worker exit."""
    started = threading.Event()
    stopped = threading.Event()

    def _cooperative_workflow(ctx, *, checkpointer=None):
        del checkpointer
        started.set()
        deadline = time.monotonic() + 3.0
        while not ctx.cancel_requested and time.monotonic() < deadline:
            time.sleep(0.01)
        stopped.set()
        return SimpleNamespace(error=None, cancelled=ctx.cancel_requested, issues=[])

    monkeypatch.setattr("data_factory.orchestration.run_workflow_for_task", _cooperative_workflow)
    orchestrator = Orchestrator()
    ctx = orchestrator.submit(
        {
            "run_mode": "data_synthesis",
            "session_id": "cancel-session",
            "config": {"environment": {"work_dir": str(tmp_path)}},
            "inputs": {},
        }
    )
    assert started.wait(timeout=1.0)

    result = asyncio.run(
        wait_for_completion_async(
            ctx.task_id,
            orch=orchestrator,
            cancel_check=lambda: True,
            timeout_sec=3.0,
            poll_interval=0.01,
        )
    )

    assert stopped.is_set()
    assert result["ok"] is True
    assert result["task_status"] == TaskStatus.COMPLETED.value
    assert result["task_result"] == TaskResult.CANCELLED.value
    with orchestrator.lock:
        worker = orchestrator.workers.get(ctx.task_id)
    assert worker is None or not worker.is_alive()
