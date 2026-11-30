# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Map runtime outcomes to the controlled ``failure_category`` enum.

Business code reports what it already knows -- status, error code, exception
type, cancel reason -- and this module alone decides the category, so the
mapping table lives in one place.
"""

from __future__ import annotations

from typing import Optional

from integration.observability.facts.schema import FactStatus, FailureCategory

# Cancel reasons. Deadlines end in "timeout": the run manager's own
# (``timeout``, ``admission_timeout``) and protocol ones
# (``mcp_chat_execution_timeout``). A service shutdown interrupts the run.
# The server's own cancellations are listed below; any other reason comes from
# a caller (the chat's stop button sends ``user_stop``, a closed page
# ``disconnect``, protocols ``a2a_cancel`` and the like) and is a user cancel.
_SHUTDOWN_REASONS = frozenset({"service_shutdown"})
_INTERNAL_CANCEL_REASONS = frozenset({
    "task_cancelled",
    "task_cancelled_before_admission",
    "runtime_cancelled",
    "sync_admission_failed",
    "sync_wait_failed",
    "mcp_chat_admission_failed",
    "mcp_chat_workflow_failed",
})
_CANCELLED_ERROR_TYPES = frozenset({"cancellederror", "workflowcancellederror"})


def _is_timeout_reason(reason: str) -> bool:
    return reason == "timeout" or reason.endswith("_timeout")


def _is_caller_cancel(reason: str) -> bool:
    return bool(reason) and reason not in _INTERNAL_CANCEL_REASONS


def normalize_status(value: object) -> str:
    """Collapse the status spellings used across runtime events."""
    status = str(value or "").strip().lower()
    if status in {"error", "failed", "failure"}:
        return FactStatus.ERROR
    if status in {"cancelled", "canceled"}:
        return FactStatus.CANCELLED
    if status in {"awaiting_input", "awaiting"}:
        return FactStatus.AWAITING_INPUT
    return FactStatus.SUCCESS


def is_cancellation(error_type: object) -> bool:
    return str(error_type or "").strip().lower() in _CANCELLED_ERROR_TYPES


def llm_failure_category(error_type: object) -> str:
    """Timeouts are recognised by exception type, e.g. ``ReadTimeout``."""
    return FailureCategory.LLM_TIMEOUT if "timeout" in str(error_type or "").lower() else FailureCategory.LLM_ERROR


def tool_failure_category(error_code: object) -> str:
    """Any ``*_TIMEOUT`` error code, e.g. ``TOOL_TIMEOUT``, is a tool timeout."""
    code = str(error_code or "").strip().upper()
    return FailureCategory.TOOL_TIMEOUT if code.endswith("TIMEOUT") else FailureCategory.TOOL_ERROR


def run_failure_category(
    *,
    status: str,
    cancel_reason: Optional[str],
    error_code: Optional[str],
    last_failed_unit_category: Optional[str],
) -> Optional[str]:
    """Classify a run by the reason that terminated it.

    A failed unit does not necessarily fail the run (tool errors are fed back
    to the model), so the terminating reason wins and the last failed unit is
    only a fallback.
    """
    if status not in FactStatus.FAILED:
        return None
    reason = str(cancel_reason or "").strip().lower()
    if _is_timeout_reason(reason):
        return FailureCategory.RUN_TIMEOUT
    if reason in _SHUTDOWN_REASONS:
        return FailureCategory.INTERRUPTED
    if status == FactStatus.CANCELLED:
        return FailureCategory.USER_CANCEL if _is_caller_cancel(reason) else FailureCategory.INTERNAL
    if str(error_code or "").strip().upper() == "MODEL_TIMEOUT":
        return FailureCategory.LLM_TIMEOUT
    return last_failed_unit_category or FailureCategory.INTERNAL
