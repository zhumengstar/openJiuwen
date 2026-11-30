# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Per-tool execution policy declared through optional tool attributes.

Tools opt in by exposing any of ``result_policy``, ``timeout_seconds``,
``offload_kind``, ``global_concurrency_limit`` and ``concurrency_group``.
Every attribute is read with ``getattr`` and a default, so existing tools keep
their current behaviour unchanged.
"""

from __future__ import annotations

import threading
from dataclasses import dataclass
from typing import Any, Callable, Optional

from agent.runtime.async_utils import is_async_callable
from agent.tools.base import (
    RESULT_POLICY_AUTHORITATIVE,
    RESULT_POLICY_PLAIN,
    ToolCapacityExhausted,
    ToolOutcome,
    failure_terminal_outcome,
)

_DEDICATED_OFFLOAD = "dedicated"


@dataclass(frozen=True)
class ToolExecutionPolicy:
    result_policy: str = RESULT_POLICY_PLAIN
    timeout_seconds: Optional[float] = None
    offload_kind: str = "tool"
    global_concurrency_limit: Optional[int] = None
    concurrency_group: str = ""
    failure_code_prefix: str = "tool"

    @property
    def authoritative(self) -> bool:
        return self.result_policy == RESULT_POLICY_AUTHORITATIVE

    @property
    def sync_offload_kind(self) -> str:
        # "short" keeps the historical name-based routing to the tool pool.
        return _DEDICATED_OFFLOAD if self.offload_kind == _DEDICATED_OFFLOAD else "short"


def resolve_tool_execution_policy(spec: Any) -> ToolExecutionPolicy:
    result_policy = str(getattr(spec, "result_policy", RESULT_POLICY_PLAIN) or RESULT_POLICY_PLAIN)
    if result_policy != RESULT_POLICY_AUTHORITATIVE:
        result_policy = RESULT_POLICY_PLAIN
    timeout_seconds = _positive_float(getattr(spec, "timeout_seconds", None))
    limit = _positive_int(getattr(spec, "global_concurrency_limit", None))
    category = str(getattr(spec, "category", "") or "").strip()
    group = str(getattr(spec, "concurrency_group", "") or "").strip() or category or str(spec.name)
    return ToolExecutionPolicy(
        result_policy=result_policy,
        timeout_seconds=timeout_seconds,
        offload_kind=str(getattr(spec, "offload_kind", "tool") or "tool"),
        global_concurrency_limit=limit,
        concurrency_group=group,
        failure_code_prefix=category or "tool",
    )


class ToolPermit:
    """One cross-Run admission slot, released exactly once."""

    def __init__(self, semaphore: threading.BoundedSemaphore) -> None:
        self._semaphore = semaphore
        self._lock = threading.Lock()
        self._released = False
        self.started = threading.Event()

    def release(self) -> None:
        with self._lock:
            if self._released:
                return
            self._released = True
        self._semaphore.release()

    def release_if_not_started(self) -> None:
        if not self.started.is_set():
            self.release()


_PERMITS_LOCK = threading.Lock()
_PERMITS: dict[tuple[str, int], threading.BoundedSemaphore] = {}


def acquire_tool_permit(policy: ToolExecutionPolicy) -> Optional[ToolPermit]:
    """Take a cross-Run slot without waiting; a busy group fails immediately."""

    limit = policy.global_concurrency_limit
    if limit is None:
        return None
    key = (policy.concurrency_group, limit)
    with _PERMITS_LOCK:
        semaphore = _PERMITS.get(key)
        if semaphore is None:
            semaphore = threading.BoundedSemaphore(limit)
            _PERMITS[key] = semaphore
    if not semaphore.acquire(blocking=False):
        raise ToolCapacityExhausted("{} concurrency limit reached".format(policy.concurrency_group))
    return ToolPermit(semaphore)


def release_permit_on_completion(func: Callable[..., Any], permit: Optional[ToolPermit]) -> Callable[..., Any]:
    """Hold the permit until the tool body itself finishes, even past a deadline."""

    if permit is None:
        return func
    if is_async_callable(func):

        async def run_async(**kwargs: Any) -> Any:
            permit.started.set()
            try:
                return await func(**kwargs)
            finally:
                permit.release()

        return run_async

    def run_sync(**kwargs: Any) -> Any:
        permit.started.set()
        try:
            return func(**kwargs)
        finally:
            permit.release()

    return run_sync


_FAILURE_MESSAGES = {
    "timed_out": "工具 {name} 执行超时（{seconds} 秒），本次请求已停止。",
    "capacity_exhausted": "工具 {name} 当前并发已满，请稍后重试。",
    "execution_failed": "工具 {name} 执行失败，本次请求已停止。",
}


def executor_failure_outcome(
    policy: ToolExecutionPolicy,
    *,
    tool_name: str,
    reason: str,
    timeout_seconds: Optional[float] = None,
) -> ToolOutcome:
    """Project an executor-level failure of an authoritative tool as terminal."""

    seconds = "{:g}".format(float(timeout_seconds or 0))
    return failure_terminal_outcome(
        code="{}_{}".format(policy.failure_code_prefix, reason),
        message=_FAILURE_MESSAGES[reason].format(name=tool_name, seconds=seconds),
        tool_name=tool_name,
        retryable=reason in {"timed_out", "capacity_exhausted"},
    )


def _positive_float(value: Any) -> Optional[float]:
    if isinstance(value, bool) or value is None:
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if number > 0 else None


def _positive_int(value: Any) -> Optional[int]:
    if isinstance(value, bool) or value is None:
        return None
    try:
        number = int(value)
    except (TypeError, ValueError):
        return None
    return number if number > 0 else None
