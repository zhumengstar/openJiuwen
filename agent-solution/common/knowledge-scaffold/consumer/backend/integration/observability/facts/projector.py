# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Project runtime events of one run into v3 detail records.

The trace facades already describe every unit (loop, iteration, model call,
tool) with start/finish events that carry their parent; this projector turns
each finished unit into one detail line. It follows the engine's real event
order, which differs from the unit boundaries in two ways:

- The engine reports an iteration as finished (and prepares the next one)
  only when the next model call starts. Iteration and context intervals are
  therefore derived from the units themselves: a loop's *boundary* is the
  latest end of its finished model and tool calls; context building of an
  iteration runs from that boundary to the iteration's first model call; an
  iteration spans from its boundary to the end of its last unit.
- Tool batches are not a node type, and the engine announces one batch per
  iteration while every tool call names its own batch index, so tools are
  re-parented to the iteration their batch key belongs to.
"""

from __future__ import annotations

import hashlib
import json
import re
from typing import Any, Optional

from integration.observability.events import RuntimeEvent, RuntimeEventType, RuntimeRequestLabel
from integration.observability.facts.failure import (
    is_cancellation,
    llm_failure_category,
    normalize_status,
    tool_failure_category,
)
from integration.observability.facts.schema import (
    SCHEMA_VERSION,
    SOLVER_TOOL_NAME,
    FactEvent,
    FactStatus,
    FailureCategory,
    LlmCaller,
    RecordKind,
)

_LOOP = "loop"
_ITERATION = "iteration"
_LLM = "llm"
_BATCH = "batch"
_TOOL = "tool"
SOLVER_TOOL_CATEGORY = "solver"
_TOOL_NAME_MAX_LENGTH = 128
_TOOL_NAME_INVALID = re.compile(r"[^A-Za-z0-9_.:-]")
_BATCH_KEY_PREFIX = "tools:"
_ITERATION_KEY_PREFIX = "iteration:"


def _stable_span_id(seed: str) -> str:
    return hashlib.sha256(seed.encode("utf-8")).hexdigest()[:16]


def _as_int(value: Any) -> Optional[int]:
    if isinstance(value, bool):
        return None
    try:
        return int(value) if value is not None else None
    except (TypeError, ValueError):
        return None


def _llm_caller(caller: Any, request_label: Any) -> str:
    if request_label == RuntimeRequestLabel.REASONING_SUMMARY:
        return LlmCaller.AUXILIARY
    value = str(caller or "").strip().lower()
    if value in LlmCaller.ALL:
        return value
    if value.startswith("subagent"):
        return LlmCaller.SUBAGENT
    # Model calls made by nested agents inside a tool (e.g. graph search).
    return LlmCaller.TOOL if value else LlmCaller.MAIN


def _tool_name(value: Any) -> str:
    """Registered tool names are tokens; provider-defined names are coerced to one."""
    name = _TOOL_NAME_INVALID.sub("_", str(value or "").strip())[:_TOOL_NAME_MAX_LENGTH]
    return name or "unknown_tool"


def _json_chars(value: Any) -> Optional[int]:
    if value is None:
        return None
    try:
        return len(json.dumps(value, ensure_ascii=False, default=str))
    except (TypeError, ValueError):
        return None


class RunProjector:
    """Stateful event-to-record mapping for exactly one run."""

    def __init__(self, base: dict[str, Any], root_span_id: str) -> None:
        self._base = dict(base)
        self._root_span_id = root_span_id
        self._kinds: dict[str, str] = {}
        self._started_ms: dict[str, int] = {}
        self._batch_parent: dict[str, Optional[str]] = {}
        self._llm_meta: dict[str, dict[str, Any]] = {}
        self._tool_input_chars: dict[str, int] = {}
        self._iteration_by_key: dict[str, str] = {}
        self._iteration_loop: dict[str, Optional[str]] = {}
        self._iteration_number: dict[str, int] = {}
        self._iteration_context: dict[str, dict[str, int]] = {}
        self._iteration_end_ms: dict[str, int] = {}
        self._context_emitted: set[str] = set()
        self._loop_boundary_ms: dict[str, int] = {}
        self._loop_iterations: dict[str, int] = {}
        self._loop_caller: dict[str, str] = {}
        self._open_iterations: set[str] = set()
        self._open_loops: set[str] = set()
        self._last_unit_failure: Optional[str] = None

    def project(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        handler = self._HANDLERS.get(event.type)
        if handler is None or not event.span_id:
            return []
        return handler(self, event)

    def _known_parent(self, parent: Optional[str]) -> str:
        # Units whose container never started (e.g. the direct solver calls a
        # tool without an agent loop) hang off the run instead of a dangling id.
        return parent if parent in self._kinds else self._root_span_id

    def _tool_parent(self, event: RuntimeEvent) -> str:
        parent = event.parent_span_id
        if self._kinds.get(parent) == _BATCH:
            return self._known_parent(self._batch_parent.get(parent))
        if parent not in self._kinds:
            parent = self._iteration_for_batch_key(event.parent_key) or parent
        return self._known_parent(parent)

    def _iteration_for_batch_key(self, batch_key: Optional[str]) -> Optional[str]:
        """``tools:{caller}:{iteration}[:{batch}]`` -> span of ``iteration:{caller}:{iteration}``."""
        if not batch_key or not batch_key.startswith(_BATCH_KEY_PREFIX):
            return None
        rest = batch_key[len(_BATCH_KEY_PREFIX):]
        exact = self._iteration_by_key.get(_ITERATION_KEY_PREFIX + rest)
        if exact is not None:
            return exact
        head, separator, batch_index = rest.rpartition(":")
        if separator and batch_index.isdigit():
            return self._iteration_by_key.get(_ITERATION_KEY_PREFIX + head)
        return None

    def _unit_finished(self, parent: str, end_ms: int) -> None:
        """Advance the loop boundary and the iteration end for a direct unit."""
        if self._kinds.get(parent) != _ITERATION:
            return
        self._iteration_end_ms[parent] = max(self._iteration_end_ms.get(parent, end_ms), end_ms)
        loop_span = self._iteration_loop.get(parent)
        if loop_span is not None:
            self._loop_boundary_ms[loop_span] = max(self._loop_boundary_ms.get(loop_span, end_ms), end_ms)

    def _record(
        self,
        event_name: str,
        *,
        span_id: str,
        parent_span_id: Optional[str],
        start_ms: int,
        end_ms: int,
        status: str,
        attrs: dict[str, Any],
        iteration: Optional[int] = None,
        failure_category: Optional[str] = None,
    ) -> dict[str, Any]:
        start_ms = min(start_ms, end_ms)
        record: dict[str, Any] = {
            "schema_version": SCHEMA_VERSION,
            "record": RecordKind.EVENT,
            "event": event_name,
            **self._base,
            "span_id": span_id,
            "parent_span_id": parent_span_id,
            "start_ms": start_ms,
            "end_ms": end_ms,
            "duration_ms": end_ms - start_ms,
            "status": status,
            "attrs": {key: value for key, value in attrs.items() if value is not None},
        }
        if iteration is not None:
            record["iteration"] = iteration
        if failure_category:
            record["failure_category"] = failure_category
        return record

    def _unit_failure(self, status: str, category: str) -> Optional[str]:
        if status != FactStatus.ERROR:
            return None
        self._last_unit_failure = category
        return category

    def _container_failure(self, status: str) -> Optional[str]:
        if status != FactStatus.ERROR:
            return None
        return self._last_unit_failure or FailureCategory.INTERNAL

    def _start_ms(self, event: RuntimeEvent, *duration_keys: str) -> int:
        payload = event.payload or {}
        for key in duration_keys:
            duration = _as_int(payload.get(key))
            if duration is not None and duration >= 0:
                return event.timestamp_ms - duration
        return self._started_ms.get(event.span_id, event.timestamp_ms)

    def _on_loop_started(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        self._kinds[event.span_id] = _LOOP
        self._started_ms[event.span_id] = event.timestamp_ms
        self._loop_boundary_ms[event.span_id] = event.timestamp_ms
        caller = (event.payload or {}).get("caller")
        # A direct execution's loop is the run's top-level loop.
        self._loop_caller[event.span_id] = LlmCaller.MAIN if caller == "direct" else _llm_caller(caller, None)
        self._open_loops.add(event.span_id)
        return []

    def _on_iteration_prepared(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        payload = event.payload or {}
        self._kinds[event.span_id] = _ITERATION
        if event.span_key:
            self._iteration_by_key[event.span_key] = event.span_id
        boundary = self._loop_boundary_ms.get(event.parent_span_id, event.timestamp_ms)
        self._started_ms.setdefault(event.span_id, min(boundary, event.timestamp_ms))
        self._iteration_loop[event.span_id] = event.parent_span_id
        self._open_iterations.add(event.span_id)
        iteration = _as_int(payload.get("iteration"))
        if iteration is not None and iteration >= 1:
            self._iteration_number[event.span_id] = iteration
        context: dict[str, int] = {}
        for key, payload_key in (("message_count", "llm_message_count"), ("input_chars", "llm_input_chars")):
            value = _as_int(payload.get(payload_key))
            if value is not None and value >= 0:
                context[key] = value
        self._iteration_context[event.span_id] = context
        return []

    def _on_llm_started(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        payload = event.payload or {}
        self._kinds[event.span_id] = _LLM
        self._started_ms[event.span_id] = event.timestamp_ms
        self._llm_meta[event.span_id] = {
            "model": payload.get("model"),
            "caller": payload.get("caller"),
            "request_label": payload.get("request_label"),
            "parent": event.parent_span_id,
        }
        iteration_span = event.parent_span_id
        if self._kinds.get(iteration_span) != _ITERATION or iteration_span in self._context_emitted:
            return []
        self._context_emitted.add(iteration_span)
        loop_span = self._iteration_loop.get(iteration_span)
        boundary = self._loop_boundary_ms.get(loop_span, self._started_ms.get(iteration_span, event.timestamp_ms))
        if event.timestamp_ms <= boundary:
            return []
        self._unit_finished(iteration_span, event.timestamp_ms)
        return [
            self._record(
                FactEvent.CONTEXT_ENDED,
                span_id=_stable_span_id("{}:{}:context".format(self._base.get("run_id"), iteration_span)),
                parent_span_id=iteration_span,
                start_ms=boundary,
                end_ms=event.timestamp_ms,
                status=FactStatus.SUCCESS,
                attrs=self._iteration_context.get(iteration_span, {}),
                iteration=self._iteration_number.get(iteration_span),
            )
        ]

    def _on_llm_ended(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        payload = event.payload or {}
        meta = self._llm_meta.pop(event.span_id, {})
        failed_event = event.type == RuntimeEventType.LLM_FAILED
        status = normalize_status(payload.get("status") or ("error" if failed_event else ""))
        if is_cancellation(payload.get("error_type")):
            status = FactStatus.CANCELLED
        usage = payload.get("usage") if isinstance(payload.get("usage"), dict) else {}
        iteration_span = self._known_parent(event.parent_span_id)
        self._unit_finished(iteration_span, event.timestamp_ms)
        return [
            self._record(
                FactEvent.LLM_ENDED,
                span_id=event.span_id,
                parent_span_id=iteration_span,
                start_ms=self._start_ms(event, "wall_duration_ms", "duration_ms"),
                end_ms=event.timestamp_ms,
                status=status,
                attrs={
                    "model": payload.get("model") or meta.get("model"),
                    "model_provider": payload.get("model_provider"),
                    "caller": _llm_caller(
                        payload.get("caller") or meta.get("caller"),
                        payload.get("request_label") or meta.get("request_label"),
                    ),
                    "tokens_input": _as_int(usage.get("prompt_tokens")),
                    "tokens_output": _as_int(usage.get("completion_tokens")),
                    "tokens_cache_hit": _as_int(usage.get("cache_hit_tokens")),
                    "finish_reason": payload.get("finish_reason") or None,
                },
                iteration=self._iteration_number.get(iteration_span),
                failure_category=self._unit_failure(status, llm_failure_category(payload.get("error_type"))),
            )
        ]

    def _on_batch_started(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        self._kinds[event.span_id] = _BATCH
        self._batch_parent[event.span_id] = event.parent_span_id
        return []

    def _on_tool_started(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        self._kinds[event.span_id] = _TOOL
        self._started_ms[event.span_id] = event.timestamp_ms
        input_chars = _json_chars((event.payload or {}).get("input"))
        if input_chars is not None:
            self._tool_input_chars[event.span_id] = input_chars
        return []

    def _on_tool_ended(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        payload = event.payload or {}
        parent = self._tool_parent(event)
        self._unit_finished(parent, event.timestamp_ms)
        tool_name = _tool_name(payload.get("tool_name"))
        operation = None
        if payload.get("tool_category") == SOLVER_TOOL_CATEGORY:
            tool_name, operation = SOLVER_TOOL_NAME, payload.get("operation_key")
        status = normalize_status(payload.get("status"))
        error_code = payload.get("error_code") or None
        return [
            self._record(
                FactEvent.TOOL_ENDED,
                span_id=event.span_id,
                parent_span_id=parent,
                start_ms=self._start_ms(event, "elapsed_ms", "duration_ms"),
                end_ms=event.timestamp_ms,
                status=status,
                attrs={
                    "tool_name": tool_name,
                    "operation": operation,
                    "error_code": error_code if status == FactStatus.ERROR else None,
                    "input_chars": self._tool_input_chars.pop(event.span_id, None),
                    "output_chars": _as_int(payload.get("output_size")),
                },
                iteration=self._iteration_number.get(parent),
                failure_category=self._unit_failure(status, tool_failure_category(error_code)),
            )
        ]

    def _on_iteration_finished(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        payload = event.payload or {}
        status = normalize_status(payload.get("status"))
        # The event arrives with the next model call; the iteration itself
        # ended with its last unit.
        end_ms = min(event.timestamp_ms, self._iteration_end_ms.get(event.span_id, event.timestamp_ms))
        return [self._iteration_record(event.span_id, event.parent_span_id, end_ms, status, payload.get("iteration"))]

    def _iteration_record(
        self, span_id: str, parent_span_id: Optional[str], end_ms: int, status: str, iteration: Any = None
    ) -> dict[str, Any]:
        self._open_iterations.discard(span_id)
        loop_span = self._iteration_loop.get(span_id, parent_span_id)
        if loop_span is not None:
            self._loop_iterations[loop_span] = self._loop_iterations.get(loop_span, 0) + 1
        number = _as_int(iteration) or self._iteration_number.get(span_id)
        return self._record(
            FactEvent.ITERATION_ENDED,
            span_id=span_id,
            parent_span_id=parent_span_id or loop_span,
            start_ms=self._started_ms.get(span_id, end_ms),
            end_ms=end_ms,
            status=status,
            # Only the main agent's iterations count toward the run's iterations.
            attrs={"caller": self._loop_caller.get(loop_span)},
            iteration=number if number and number >= 1 else None,
            failure_category=self._container_failure(status),
        )

    def _on_loop_finished(self, event: RuntimeEvent) -> list[dict[str, Any]]:
        status = normalize_status((event.payload or {}).get("status"))
        records = []
        if status in (FactStatus.CANCELLED, FactStatus.ERROR):
            # A cancel or failure ends the loop without ending its current
            # model call and iteration: they end with the loop.
            records = self._cut_units(event.timestamp_ms, loop_span=event.span_id)
        records.append(self._loop_record(event.span_id, event.parent_span_id, event.timestamp_ms, status))
        return records

    def _loop_record(self, span_id: str, parent_span_id: Optional[str], end_ms: int, status: str) -> dict[str, Any]:
        self._open_loops.discard(span_id)
        return self._record(
            FactEvent.LOOP_ENDED,
            span_id=span_id,
            parent_span_id=parent_span_id,
            start_ms=self._started_ms.get(span_id, end_ms),
            end_ms=end_ms,
            status=status,
            attrs={"iterations": self._loop_iterations.get(span_id, 0), "caller": self._loop_caller.get(span_id)},
            failure_category=self._container_failure(status),
        )

    def open_model_calls(self) -> dict[str, int]:
        """Model calls started but not ended: span id -> start time."""
        return {span_id: self._started_ms.get(span_id, 0) for span_id in self._llm_meta}

    def close_open_units(self, *, end_ms: int, run_status: str) -> list[dict[str, Any]]:
        """Close what a cancel, a timeout or a failure cut off when the run ended.

        A cancelled model call reports no end event, so without this the call
        and its time would vanish from the run (its time counted as "other").
        Successful runs are left alone: open units there mean lost events,
        not a cut.
        """
        if run_status not in (FactStatus.CANCELLED, FactStatus.ERROR):
            return []
        records = self._cut_units(end_ms)
        records.extend(
            self._loop_record(span_id, self._root_span_id, end_ms, FactStatus.CANCELLED)
            for span_id in sorted(self._open_loops)
        )
        return records

    def _cut_units(self, end_ms: int, *, loop_span: Optional[str] = None) -> list[dict[str, Any]]:
        """End the open model calls and iterations (of one loop, or all) as cancelled.

        A cut unit did not fail by itself: it is cancelled without a failure
        category, so the run's own outcome is the only failure counted.
        """
        records = []
        for span_id, meta in list(self._llm_meta.items()):
            if loop_span is not None and self._iteration_loop.get(meta.get("parent")) != loop_span:
                continue
            del self._llm_meta[span_id]
            parent = self._known_parent(meta.get("parent"))
            self._unit_finished(parent, end_ms)
            records.append(self._record(
                FactEvent.LLM_ENDED,
                span_id=span_id,
                parent_span_id=parent,
                start_ms=self._started_ms.get(span_id, end_ms),
                end_ms=end_ms,
                status=FactStatus.CANCELLED,
                attrs={
                    "model": meta.get("model"),
                    "caller": _llm_caller(meta.get("caller"), meta.get("request_label")),
                },
                iteration=self._iteration_number.get(parent),
            ))
        for span_id in sorted(self._open_iterations):
            if loop_span is None or self._iteration_loop.get(span_id) == loop_span:
                records.append(
                    self._iteration_record(span_id, self._iteration_loop.get(span_id), end_ms, FactStatus.CANCELLED)
                )
        return records

    # Event type -> handler; named inside the class body, so dispatch needs no
    # access to protected members from outside the class.
    _HANDLERS = {
        RuntimeEventType.AGENT_LOOP_STARTED: _on_loop_started,
        RuntimeEventType.AGENT_ITERATION_PREPARED: _on_iteration_prepared,
        RuntimeEventType.LLM_STARTED: _on_llm_started,
        RuntimeEventType.LLM_FINISHED: _on_llm_ended,
        RuntimeEventType.LLM_FAILED: _on_llm_ended,
        RuntimeEventType.TOOL_BATCH_STARTED: _on_batch_started,
        RuntimeEventType.TOOL_STARTED: _on_tool_started,
        RuntimeEventType.TOOL_FINISHED: _on_tool_ended,
        RuntimeEventType.AGENT_ITERATION_FINISHED: _on_iteration_finished,
        RuntimeEventType.AGENT_LOOP_FINISHED: _on_loop_finished,
    }
