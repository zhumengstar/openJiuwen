"""Business boundary layer (L2 §3.3).

FEAT-009: RPC boundary functions replaced by AgentMessageValidator.
FEAT-010: AgentMessage validation added (agent_message.py).

``submit_task`` / ``wait_for_completion(_async)`` are an internal Orchestrator
bridge used by ``DataFactoryAgent.run_stage``. They are not A2A public methods
(L1 §6.6). ``query_status`` / ``get_result`` stay as in-process helpers for
that bridge and tests; they are not part of the Agent Message contract.
"""

from __future__ import annotations

import os
import zipfile
from typing import Any

from data_factory.constants import VALID_MODES, RejectCode, RunMode  # noqa: F401
from data_factory.orchestration import Orchestrator


def validate_submit(normalized: dict[str, Any]) -> dict[str, Any]:
    """Validate a submit request (legacy RPC boundary)."""
    run_mode = normalized.get("run_mode", "")
    if run_mode not in VALID_MODES:
        return {
            "ok": False,
            "code": RejectCode.INVALID_MODE.value,
            "task_id": None,
            "message": f"Invalid mode: {run_mode}",
        }

    env = normalized.get("environment_config") or normalized.get("config", {}).get("environment") or {}

    # Check required inputs
    if run_mode in ("data_inspection", "data_synthesis", "full_pipeline"):
        catalog = normalized.get("intent_catalog") or normalized.get("intent_catalog_ref")
        if not catalog:
            # Check inputs dict
            inputs = normalized.get("inputs") or {}
            catalog = inputs.get("intent_catalog") or inputs.get("intent_catalog_ref")
        if not catalog:
            return {
                "ok": False,
                "code": RejectCode.MISSING_INPUT.value,
                "task_id": None,
                "message": "intent_catalog required",
            }

    if run_mode in ("data_inspection", "data_synthesis", "full_pipeline"):
        sample_set = normalized.get("sample_set") or normalized.get("inputs", {}).get("sample_set")
        if sample_set:
            if not os.path.exists(str(sample_set)):
                return {
                    "ok": False,
                    "code": RejectCode.UNREADABLE_INPUT.value,
                    "task_id": None,
                    "message": f"File not readable: {sample_set}",
                }
            try:
                # Check if it's a valid xlsx with required fields
                from openpyxl import load_workbook

                wb = load_workbook(sample_set, read_only=True)
                ws = wb.active
                if ws is not None:
                    headers = [str(c.value or "") for c in next(ws.iter_rows(min_row=1, max_row=1))]
                    required = {"query", "context", "intentlist"}
                    if not required.issubset(headers):
                        return {
                            "ok": False,
                            "code": RejectCode.MISSING_FIELD.value,
                            "task_id": None,
                            "message": "Missing required fields in sample file",
                        }
            except (
                OSError,
                TypeError,
                ValueError,
                zipfile.BadZipFile,
            ):
                return {
                    "ok": False,
                    "code": RejectCode.UNREADABLE_INPUT.value,
                    "task_id": None,
                    "message": f"Cannot read xlsx: {sample_set}",
                }

    # Check API keys
    if run_mode == "data_inspection":
        insp_key = env.get("inspection_llm", {}).get("api_key") or env.get("inspection_api_key")
        if not insp_key:
            return {
                "ok": False,
                "code": RejectCode.CREDENTIAL_REQUIRED.value,
                "task_id": None,
                "message": "inspection_llm.api_key required",
            }

    if run_mode == "data_synthesis":
        synth_key = env.get("synthesis_llm", {}).get("api_key") or env.get("synthesis_api_key")
        if not synth_key:
            return {
                "ok": False,
                "code": RejectCode.CREDENTIAL_REQUIRED.value,
                "task_id": None,
                "message": "synthesis_llm.api_key required",
            }

    if run_mode == "dataset_split":
        split_cfg = normalized.get("split_config") or {}
        if split_cfg.get("enabled", True):
            emb_key = env.get("embedding", {}).get("api_key") or env.get("similarity_config", {}).get(
                "embedding", {}
            ).get("api_key")
            if not emb_key:
                return {
                    "ok": False,
                    "code": RejectCode.CREDENTIAL_REQUIRED.value,
                    "task_id": None,
                    "message": "embedding api_key required for dataset split",
                }

    return {"ok": True, "code": None, "task_id": None, "message": ""}


def submit_task(normalized: dict[str, Any], *, orch: Orchestrator | None = None) -> dict[str, Any]:
    """Submit a task via the Orchestrator (legacy bridge for pipeline stages)."""
    # Run validation first
    validation = validate_submit(normalized)
    if not validation["ok"]:
        return validation

    # Normalize legacy format to orchestrator format
    orch_input = dict(normalized)
    if "config" not in orch_input:
        env_config = orch_input.pop("environment_config", {})
        orch_input["config"] = {"environment": env_config}
    if "inputs" not in orch_input:
        inputs: dict[str, Any] = {}
        for key in (
            "intent_catalog",
            "intent_catalog_ref",
            "sample_set",
            "main_dataset",
            "inspection_config",
            "split_config",
            "workspace_paths",
            "data_part",
            "target_count",
        ):
            if key in orch_input:
                inputs[key] = orch_input.pop(key)
        orch_input["inputs"] = inputs

    orchestrator = orch or Orchestrator()
    try:
        ctx = orchestrator.submit(orch_input, auto_run=True)
        return {
            "ok": True,
            "task_id": ctx.task_id,
            "task_status": ctx.task_status,
        }
    except Exception as exc:
        return {"ok": False, "code": "SUBMIT_FAILED", "message": str(exc)}


def wait_for_completion(
    task_id: str,
    *,
    orch: Orchestrator | None = None,
    timeout_sec: float = 300.0,
    poll_interval: float = 0.5,
) -> dict[str, Any]:
    """Wait for a task to complete (legacy bridge for pipeline stages)."""
    import time

    from data_factory.constants import TaskStatus

    orchestrator = orch or Orchestrator()
    deadline = time.monotonic() + timeout_sec
    while time.monotonic() < deadline:
        ctx = orchestrator.store.get(task_id)
        if ctx is None:
            return {"ok": False, "code": "TASK_NOT_FOUND", "task_id": task_id}
        # Failed/cancelled tasks are still COMPLETED with task_result set.
        # TaskStatus has no FAILED member.
        if ctx.task_status == TaskStatus.COMPLETED.value:
            payload = ctx.result_payload or {}
            return {
                "ok": True,
                "task_id": task_id,
                "task_status": ctx.task_status,
                "task_result": ctx.task_result,
                "artifacts": ctx.artifacts,
                "payload": payload,
                "issues": payload.get("issues") or [],
                "message": payload.get("error") or ctx.task_result,
            }
        time.sleep(poll_interval)
    return {"ok": False, "code": "TIMEOUT", "task_id": task_id}


async def wait_for_completion_async(
    task_id: str,
    *,
    orch: Orchestrator | None = None,
    timeout_sec: float = 300.0,
    poll_interval: float = 0.5,
    cancel_check: callable | None = None,
) -> dict[str, Any]:
    """Async version of wait_for_completion that yields to event loop.

    Unlike the sync version, this uses asyncio.sleep so the event loop is
    not blocked. If cancel_check is provided, it is called each poll
    iteration. A cancellation request is propagated to the Orchestrator once,
    then polling continues until the worker publishes its terminal state. This
    avoids reporting cancellation while the current cooperative stage is still
    running.
    """
    import asyncio
    import time as _time

    from data_factory.constants import TaskStatus

    orchestrator = orch or Orchestrator()
    deadline = _time.monotonic() + timeout_sec
    cancellation_requested = False
    while _time.monotonic() < deadline:
        ctx = orchestrator.store.get(task_id)
        if ctx is None:
            return {"ok": False, "code": "TASK_NOT_FOUND", "task_id": task_id}
        if ctx.task_status == TaskStatus.COMPLETED.value:
            payload = ctx.result_payload or {}
            return {
                "ok": True,
                "task_id": task_id,
                "task_status": ctx.task_status,
                "task_result": ctx.task_result,
                "artifacts": ctx.artifacts,
                "payload": payload,
                "issues": payload.get("issues") or [],
                "message": payload.get("error") or ctx.task_result,
            }
        may_check_cancellation = not cancellation_requested and cancel_check is not None
        cancellation_detected = may_check_cancellation and cancel_check()
        if cancellation_detected:
            cancellation = orchestrator.cancel(task_id)
            if not cancellation.get("ok"):
                return cancellation
            cancellation_requested = True
        await asyncio.sleep(poll_interval)
    return {"ok": False, "code": "TIMEOUT", "task_id": task_id}


def query_status(task_id: str, *, orch: Orchestrator | None = None) -> dict[str, Any]:
    """Query in-process Orchestrator task status (not an A2A public method)."""
    orchestrator = orch or Orchestrator()
    ctx = orchestrator.store.get(task_id)
    if ctx is None:
        return {"ok": False, "code": "TASK_NOT_FOUND", "task_id": task_id}
    return {
        "ok": True,
        "task_id": task_id,
        "task_status": ctx.task_status,
        "task_result": ctx.task_result,
    }


def get_result(task_id: str, *, orch: Orchestrator | None = None) -> dict[str, Any]:
    """Get in-process Orchestrator task result (not an A2A public method)."""
    orchestrator = orch or Orchestrator()
    ctx = orchestrator.store.get(task_id)
    if ctx is None:
        return {"ok": False, "code": "TASK_NOT_FOUND", "task_id": task_id}
    return {
        "ok": True,
        "task_id": task_id,
        "task_status": ctx.task_status,
        "task_result": ctx.task_result,
        "artifacts": ctx.artifacts,
    }


def cancel_task(task_id: str, *, orch: Orchestrator | None = None) -> dict[str, Any]:
    """Request cooperative cancellation through the owning Orchestrator."""
    orchestrator = orch or Orchestrator()
    return orchestrator.cancel(task_id)


def sync_execute(normalized: dict[str, Any], *, orch: Orchestrator | None = None) -> dict[str, Any]:
    """Synchronous execute (legacy)."""
    return submit_and_wait(normalized, orch=orch)


def submit_and_wait(
    normalized: dict[str, Any],
    *,
    orch: Orchestrator | None = None,
    timeout_sec: float = 300.0,
) -> dict[str, Any]:
    """Submit and wait for completion (legacy)."""
    out = submit_task(normalized, orch=orch)
    if not out.get("ok"):
        return out
    return wait_for_completion(out["task_id"], orch=orch, timeout_sec=timeout_sec)


__all__ = [
    "validate_submit",
    "submit_task",
    "wait_for_completion",
    "wait_for_completion_async",
    "cancel_task",
    "sync_execute",
    "submit_and_wait",
]
