# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Request performance: Server-Timing header plus phase and cache metrics.

Server-Timing is request-scoped and stays on regardless of the observability
switch; the matching metrics come from the shared registry and therefore
follow it.
"""

from __future__ import annotations

from contextlib import contextmanager
from contextvars import ContextVar
import math
from typing import Iterator

from integration.observability.metrics import METRICS

REQUEST_PHASE = "request"
SERVER_TIMING_PHASES = frozenset(
    {
        REQUEST_PHASE,
        "model_profile_references",
        "ontology_view",
        "system_config",
        "workspace_catalog",
    }
)
CACHE_NAMES = frozenset(
    {
        "model_profile_references",
        "ontology_view",
        "system_config",
        "workspace_catalog",
    }
)
CACHE_RESULTS = frozenset({"bypass", "error", "hit", "miss", "stale"})

_timings_var: ContextVar[dict[str, float] | None] = ContextVar(
    "consumer_request_performance_timings",
    default=None,
)


@contextmanager
def request_performance_context() -> Iterator[None]:
    token = _timings_var.set({})
    try:
        yield
    finally:
        _timings_var.reset(token)


def record_timing(name: str, duration_ms: float) -> bool:
    """Record a request phase.

    Server-Timing is snapshotted when ASGI emits ``http.response.start``.
    Timings recorded later by a streaming body still reach the phase metric,
    but cannot be added to an HTTP header that is already sent.
    """
    resolved_name = str(name or "").strip()
    if resolved_name not in SERVER_TIMING_PHASES or isinstance(duration_ms, bool):
        return False
    try:
        resolved_duration = float(duration_ms)
    except (TypeError, ValueError):
        return False
    if resolved_duration < 0 or not math.isfinite(resolved_duration):
        return False
    timings = _timings_var.get()
    if timings is None:
        return False
    timings[resolved_name] = timings.get(resolved_name, 0.0) + resolved_duration
    # The whole-request phase only goes into the header: across health checks,
    # static files, stream starts and long synchronous runs its distribution
    # says nothing, unlike the named cache phases.
    if resolved_name != REQUEST_PHASE:
        METRICS.observe("agent.request.phase.duration", resolved_duration, phase_name=resolved_name)
    return True


def get_server_timing_header() -> str:
    timings = _timings_var.get()
    if not timings:
        return ""
    return ", ".join(
        "{};dur={}".format(name, _format_duration(duration))
        for name, duration in timings.items()
    )


def record_cache_event(cache_name: str, result: str) -> bool:
    resolved_cache = str(cache_name or "").strip()
    resolved_result = str(result or "").strip()
    if resolved_cache not in CACHE_NAMES or resolved_result not in CACHE_RESULTS:
        return False
    METRICS.add("agent.cache.event.count", cache_name=resolved_cache, result=resolved_result)
    return True


def record_cache_access(cache_name: str, result: str, duration_ms: float) -> None:
    """Record one allowlisted cache outcome and its request-scoped duration."""
    record_timing(cache_name, duration_ms)
    record_cache_event(cache_name, result)


def _format_duration(duration: float) -> str:
    value = ("{:.3f}".format(max(0.0, duration))).rstrip("0").rstrip(".")
    return value or "0"
