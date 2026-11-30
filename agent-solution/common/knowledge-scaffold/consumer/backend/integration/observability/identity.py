# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Runtime trace identity allocation.

Runtime facades describe boundaries with stable business span keys. This
module gives those boundaries W3C-compatible ids: one trace per run (inherited
from the inbound ``traceparent`` when present) and a stable span id per key,
so run facts, the event stream and outbound calls share the same trace.
"""

from __future__ import annotations

from collections import OrderedDict
import hashlib
import secrets
import threading
from dataclasses import dataclass, field
from typing import Optional


def _new_trace_id() -> str:
    return _non_zero_hex(secrets.randbits(128), 32)


def _non_zero_hex(value: int, width: int) -> str:
    return format(value or 1, "0{}x".format(width))[-width:]


def _stable_id(seed: str, width: int) -> str:
    digest = hashlib.sha256(seed.encode("utf-8")).hexdigest()
    return digest[:width] if int(digest[:width], 16) else ("0" * (width - 1) + "1")


@dataclass
class _RunIdentity:
    trace_id: str
    external_parent_span_id: Optional[str] = None
    span_ids: dict[str, str] = field(default_factory=dict)


_lock = threading.RLock()
_identities: dict[str, _RunIdentity] = {}
# A run's identity is cleared when it ends, but a late event (e.g. a reasoning
# summary returning after the run) recreates it and nothing clears it again.
# Such recreated identities are kept in a bounded LRU instead of leaking.
_MAX_LATE_IDENTITIES = 4096
_cleared: "OrderedDict[str, None]" = OrderedDict()
_late: "OrderedDict[str, None]" = OrderedDict()


def bind_runtime_trace_identity(
    run_id: str,
    *,
    trace_id: Optional[str] = None,
    parent_span_id: Optional[str] = None,
) -> str:
    """Bind the request trace before RuntimeEvent or SSE creation."""
    resolved_run_id = str(run_id or "")
    if not resolved_run_id:
        return ""
    current_trace_id, current_span_id = _current_otel_identity()
    normalized_trace_id = current_trace_id or _normalize_hex(trace_id, 32) or _new_trace_id()
    normalized_parent = current_span_id or _normalize_hex(parent_span_id, 16)
    with _lock:
        _cleared.pop(resolved_run_id, None)
        _late.pop(resolved_run_id, None)
        current = _identities.get(resolved_run_id)
        if current is None:
            current = _RunIdentity(trace_id=normalized_trace_id, external_parent_span_id=normalized_parent)
            _identities[resolved_run_id] = current
        else:
            current.trace_id = normalized_trace_id
            if normalized_parent:
                current.external_parent_span_id = normalized_parent
        root_key = "run:{}".format(resolved_run_id)
        current.span_ids.setdefault(root_key, _stable_id("{}:{}".format(resolved_run_id, root_key), 16))
        return current.trace_id


def resolve_runtime_identity(
    run_id: str,
    *,
    span_key: Optional[str] = None,
    parent_key: Optional[str] = None,
    trace_id: Optional[str] = None,
    parent_span_id: Optional[str] = None,
    event_type: Optional[str] = None,
) -> tuple[str, str, Optional[str]]:
    """Return canonical trace, span, and parent IDs for one runtime event."""
    resolved_run_id = str(run_id or "")
    key = str(span_key or "event:{}".format(event_type or "runtime_event"))
    parent = str(parent_key or "")
    with _lock:
        identity = _identities.get(resolved_run_id)
        explicit_trace_id = _normalize_hex(trace_id, 32)
        if identity is None:
            identity = _RunIdentity(
                trace_id=explicit_trace_id or _new_trace_id(),
                external_parent_span_id=_normalize_hex(parent_span_id, 16),
            )
            _identities[resolved_run_id] = identity
            if resolved_run_id in _cleared:
                _late[resolved_run_id] = None
                while len(_late) > _MAX_LATE_IDENTITIES:
                    _identities.pop(_late.popitem(last=False)[0], None)
        elif explicit_trace_id:
            identity.trace_id = explicit_trace_id

        span_id = identity.span_ids.setdefault(key, _stable_id("{}:{}".format(resolved_run_id, key), 16))
        if parent:
            parent_id = identity.span_ids.setdefault(
                parent,
                _stable_id("{}:{}".format(resolved_run_id, parent), 16),
            )
        else:
            parent_id = identity.external_parent_span_id
        return identity.trace_id, span_id, parent_id


def clear_runtime_trace_identity(run_id: str) -> None:
    resolved_run_id = str(run_id or "")
    with _lock:
        _identities.pop(resolved_run_id, None)
        _late.pop(resolved_run_id, None)
        _cleared[resolved_run_id] = None
        while len(_cleared) > _MAX_LATE_IDENTITIES:
            _cleared.popitem(last=False)


def _normalize_hex(value: Optional[str], width: int) -> Optional[str]:
    raw = str(value or "").strip().lower()
    if len(raw) != width:
        return None
    try:
        if int(raw, 16) == 0:
            return None
    except ValueError:
        return None
    return raw


def _current_otel_identity() -> tuple[Optional[str], Optional[str]]:
    try:
        from opentelemetry import trace

        span_context = trace.get_current_span().get_span_context()
        if not span_context.is_valid:
            return None, None
        return (
            format(span_context.trace_id, "032x"),
            format(span_context.span_id, "016x"),
        )
    except (ImportError, AttributeError, TypeError):
        return None, None
