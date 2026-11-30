"""Run openjiuwen Workflow for one Data Factory task (sync entrypoint)."""

from __future__ import annotations

import asyncio
import logging
from typing import Any

from data_factory.context import TaskContext
from data_factory.orchestration.runtime import WorkflowRuntime, register_runtime

logger = logging.getLogger(__name__)


def run_workflow_for_task(
    ctx: TaskContext,
    *,
    checkpointer: Any | None = None,
) -> WorkflowRuntime:
    """Build + invoke Workflow for ctx.run_mode; return runtime with issues/flags.

    Graph construction must run inside an event loop: openjiuwen Vertex creates
    asyncio.Future() at add_node time.

    The ``checkpointer`` is the persistence Checkpointer from DataFactoryAgent.
    It is explicitly registered as the global default via
    ``CheckpointerFactory.set_default_checkpointer()`` before creating the
    Workflow Session, so that ``WorkflowSession.checkpointer()`` returns the
    persistence instance (sqlite) instead of falling back to in-memory.
    """
    # Lazy import: keep process JSONL stdout clean until a task actually runs.
    from openjiuwen.core.workflow import create_workflow_session

    from data_factory.orchestration.graphs import build_workflow_for_mode

    # Explicitly register the checkpointer before creating the Workflow Session.
    # This makes the threading live: caller → run_workflow_for_task →
    # CheckpointerFactory → WorkflowSession.checkpointer().
    if checkpointer is not None:
        try:
            from openjiuwen.core.session.checkpointer.checkpointer import (
                CheckpointerFactory,
            )

            CheckpointerFactory.set_default_checkpointer(checkpointer)
        except ImportError:
            logger.debug(
                "CheckpointerFactory not available; Workflow Session will use in-memory checkpointer",
            )

    rt = WorkflowRuntime(ctx=ctx)
    register_runtime(rt)
    try:

        async def _invoke() -> None:
            from openjiuwen.core.session.constants import WORKFLOW_EXECUTE_TIMEOUT

            wf = build_workflow_for_mode(run_mode=ctx.run_mode, task_id=ctx.task_id)
            # Default openjiuwen timeout is 60s — too short for remote LLM stages.
            env = (ctx.config or {}).get("environment") or {}
            wf_timeout = float(env.get("workflow_timeout_sec") or env.get("sync_timeout_sec") or 900)
            session_kwargs: dict[str, Any] = {
                "envs": {WORKFLOW_EXECUTE_TIMEOUT: wf_timeout},
            }
            if ctx.session_id:
                session_kwargs["session_id"] = ctx.session_id
            session = create_workflow_session(**session_kwargs)
            await wf.invoke(
                {
                    "task_id": ctx.task_id,
                    "run_mode": ctx.run_mode,
                    "iteration": rt.iteration,
                    "max_iterations": rt.max_iterations,
                },
                session=session,
            )

        asyncio.run(_invoke())
        return rt
    except Exception as exc:  # noqa: BLE001
        if rt.error is None:
            rt.error = exc
        logger.exception("openjiuwen workflow failed task_id=%s", ctx.task_id)
        return rt


def finalize_runtime(task_id: str):
    from data_factory.orchestration.runtime import pop_runtime

    return pop_runtime(task_id)
