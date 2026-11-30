# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Local run-fact record contract (schema version 3).

Run facts are the single source behind the run observation pages. Each JSONL
line is either a run summary (``record="run"``) or a detail event
(``record="event"``). Only whitelisted fields are persisted: durations, counts,
sizes, token numbers, controlled enums and correlation ids. Prompts, model
output, tool arguments and tool results never enter a record; unknown fields are
dropped and reported so the writer can count them.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any, Callable, Mapping, Optional

SCHEMA_VERSION = 3


class RecordKind:
    RUN = "run"
    EVENT = "event"
    ALL = frozenset({RUN, EVENT})


class FactEvent:
    RUN_STARTED = "run.started"
    RUN_ENDED = "run.ended"
    LOOP_ENDED = "loop.ended"
    ITERATION_ENDED = "iteration.ended"
    CONTEXT_ENDED = "context.ended"
    LLM_ENDED = "llm.ended"
    TOOL_ENDED = "tool.ended"
    ALL = frozenset({RUN_STARTED, RUN_ENDED, LOOP_ENDED, ITERATION_ENDED, CONTEXT_ENDED, LLM_ENDED, TOOL_ENDED})
    RUN_LEVEL = frozenset({RUN_STARTED, RUN_ENDED})


class FactStatus:
    SUCCESS = "success"
    ERROR = "error"
    CANCELLED = "cancelled"
    AWAITING_INPUT = "awaiting_input"
    UNIT = frozenset({SUCCESS, ERROR, CANCELLED})
    RUN = UNIT | {AWAITING_INPUT}
    FAILED = frozenset({ERROR, CANCELLED})


class FailureCategory:
    LLM_TIMEOUT = "LLMTimeout"
    LLM_ERROR = "LLMError"
    TOOL_TIMEOUT = "ToolTimeout"
    TOOL_ERROR = "ToolError"
    RUN_TIMEOUT = "RunTimeout"
    USER_CANCEL = "UserCancel"
    INTERRUPTED = "Interrupted"
    INTERNAL = "Internal"
    ALL = frozenset({
        LLM_TIMEOUT, LLM_ERROR, TOOL_TIMEOUT, TOOL_ERROR, RUN_TIMEOUT, USER_CANCEL, INTERRUPTED, INTERNAL,
    })


class Entry:
    CHAT = "chat"
    API = "api"
    MCP = "mcp"
    A2A = "a2a"
    ACP = "acp"
    ALL = frozenset({CHAT, API, MCP, A2A, ACP})


class LlmCaller:
    MAIN = "main"
    SUBAGENT = "subagent"
    TOOL = "tool"
    AUXILIARY = "auxiliary"
    ALL = frozenset({MAIN, SUBAGENT, TOOL, AUXILIARY})


# Solver tool cards are named per operation and contract digest, and the name
# loses non-ASCII operation keys, so facts record every solver call under one
# tool name and keep the original operation key in ``attrs.operation``.
SOLVER_TOOL_NAME = "solve"
_TRACE_ID = re.compile(r"^[0-9a-f]{32}$")
_SPAN_ID = re.compile(r"^[0-9a-f]{16}$")
_IDENTIFIER = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
_TOKEN = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
_LABEL_MAX_LENGTH = 128


def _matches(pattern: re.Pattern[str], value: Any) -> bool:
    return isinstance(value, str) and pattern.fullmatch(value) is not None


def _is_count(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def _is_label(value: Any) -> bool:
    return isinstance(value, str) and 0 < len(value) <= _LABEL_MAX_LENGTH and value.isprintable()


def _is_token(value: Any) -> bool:
    return _matches(_TOKEN, value)


def _is_identifier(value: Any) -> bool:
    return _matches(_IDENTIFIER, value)


def _one_of(allowed: frozenset[str]) -> Callable[[Any], bool]:
    return lambda value: value in allowed


_ATTR_CHECKS: dict[str, Callable[[Any], bool]] = {
    "model": _is_label,
    "model_provider": _is_label,
    "agent_mode": _is_identifier,
    "entry": _one_of(Entry.ALL),
    "caller": _one_of(LlmCaller.ALL),
    "tokens_input": _is_count,
    "tokens_output": _is_count,
    "tokens_cache_hit": _is_count,
    "finish_reason": _is_token,
    "message_count": _is_count,
    "input_chars": _is_count,
    "output_chars": _is_count,
    "tool_name": _is_token,
    "operation": _is_label,
    "error_code": _is_token,
    "iterations": _is_count,
}

ATTRS_WHITELIST: Mapping[str, frozenset[str]] = {
    FactEvent.RUN_STARTED: frozenset({"model", "model_provider", "agent_mode", "entry"}),
    FactEvent.RUN_ENDED: frozenset(),
    FactEvent.LOOP_ENDED: frozenset({"iterations", "caller"}),
    FactEvent.ITERATION_ENDED: frozenset({"caller"}),
    FactEvent.CONTEXT_ENDED: frozenset({"message_count", "input_chars"}),
    FactEvent.LLM_ENDED: frozenset({
        "model", "model_provider", "caller", "tokens_input", "tokens_output", "tokens_cache_hit", "finish_reason",
    }),
    FactEvent.TOOL_ENDED: frozenset({"tool_name", "operation", "error_code", "input_chars", "output_chars"}),
}

_REQUIRED_ATTRS: Mapping[str, frozenset[str]] = {
    FactEvent.RUN_STARTED: frozenset({"entry"}),
    FactEvent.TOOL_ENDED: frozenset({"tool_name"}),
    FactEvent.LLM_ENDED: frozenset({"caller"}),
}

_COMMON_FIELDS = frozenset({
    "schema_version", "record", "run_id", "session_id", "turn_id", "workspace_id", "user_id", "trace_id",
    "start_ms", "end_ms", "duration_ms", "status", "failure_category",
})
_EVENT_FIELDS = _COMMON_FIELDS | {"event", "span_id", "parent_span_id", "iteration", "attrs"}
_RUN_FIELDS = _COMMON_FIELDS | {
    "model", "model_provider", "agent_mode", "entry", "iterations", "llm", "tools", "breakdown",
    "event_count", "complete",
}
_LLM_TOTALS = ("calls", "failures", "tokens_input", "tokens_output", "tokens_cache_hit")
_TOOL_TOTALS = ("calls", "failures")
_TOOL_ROLLUP = ("calls", "failures", "sum_ms")
BREAKDOWN_SEGMENTS = ("llm_ms", "tool_ms", "context_ms", "other_ms")


@dataclass(frozen=True)
class SanitizedRecord:
    """Result of validating one record against the whitelist.

    ``record`` is ``None`` when the record is rejected; ``error`` then says why.
    ``dropped_fields`` lists unknown fields removed from an accepted record.
    """

    record: Optional[dict[str, Any]]
    dropped_fields: tuple[str, ...] = ()
    error: Optional[str] = None


class _Rejected(ValueError):
    pass


def _require(condition: bool, reason: str) -> None:
    if not condition:
        raise _Rejected(reason)


def _keep_known(raw: Mapping[str, Any], allowed: frozenset[str], dropped: list[str], prefix: str = "") -> dict:
    kept = {}
    for key, value in raw.items():
        if key in allowed:
            kept[key] = value
        else:
            dropped.append(prefix + str(key))
    return kept


def _check_common(record: dict[str, Any], *, run_level: bool) -> None:
    _require(record.get("schema_version") == SCHEMA_VERSION, "schema_version")
    for key in ("run_id", "session_id", "workspace_id"):
        _require(_is_label(record.get(key)), key)
    _require(_is_count(record.get("turn_id")), "turn_id")
    _require(record.get("user_id") is None or _is_label(record.get("user_id")), "user_id")
    _require(_matches(_TRACE_ID, record.get("trace_id")), "trace_id")
    for key in ("start_ms", "end_ms", "duration_ms"):
        _require(_is_count(record.get(key)), key)
    _require(record["end_ms"] - record["start_ms"] == record["duration_ms"], "duration_ms")
    allowed_status = FactStatus.RUN if run_level else FactStatus.UNIT
    _require(record.get("status") in allowed_status, "status")
    category = record.get("failure_category")
    status = record["status"]
    # A unit cancelled together with its run cannot know why the run stopped,
    # so only run-level cancellations must carry a category.
    if status == FactStatus.ERROR or (status == FactStatus.CANCELLED and run_level):
        _require(category in FailureCategory.ALL, "failure_category")
    elif status == FactStatus.CANCELLED:
        _require(category is None or category in FailureCategory.ALL, "failure_category")
    else:
        _require(category is None, "failure_category")
        record.pop("failure_category", None)


def _check_event(record: dict[str, Any], dropped: list[str]) -> None:
    event = record.get("event")
    _require(event in FactEvent.ALL, "event")
    _check_common(record, run_level=event in FactEvent.RUN_LEVEL)
    _require(_matches(_SPAN_ID, record.get("span_id")), "span_id")
    parent = record.get("parent_span_id")
    _require(parent is None or _matches(_SPAN_ID, parent), "parent_span_id")
    iteration = record.get("iteration")
    _require(iteration is None or (_is_count(iteration) and iteration >= 1), "iteration")
    raw_attrs = record.get("attrs") or {}
    _require(isinstance(raw_attrs, Mapping), "attrs")
    attrs = _keep_known(raw_attrs, ATTRS_WHITELIST[event], dropped, prefix="attrs.")
    required = _REQUIRED_ATTRS.get(event, frozenset())
    # An invalid optional attribute costs only itself, not the whole record.
    for key in [key for key in attrs if not _ATTR_CHECKS[key](attrs[key])]:
        _require(key not in required, "attrs." + key)
        del attrs[key]
        dropped.append("attrs." + key)
    for key in required:
        _require(key in attrs, "attrs." + key)
    record["attrs"] = attrs


def _check_totals(value: Any, keys: tuple[str, ...], name: str) -> None:
    _require(isinstance(value, Mapping) and set(value) == set(keys), name)
    for key in keys:
        _require(_is_count(value[key]), f"{name}.{key}")


def _check_run(record: dict[str, Any]) -> None:
    _check_common(record, run_level=True)
    for key in ("model", "model_provider"):
        _require(record.get(key) is None or _is_label(record.get(key)), key)
    _require(record.get("agent_mode") is None or _is_identifier(record.get("agent_mode")), "agent_mode")
    _require(record.get("entry") in Entry.ALL, "entry")
    _require(_is_count(record.get("iterations")), "iterations")
    _require(_is_count(record.get("event_count")), "event_count")
    _require(isinstance(record.get("complete"), bool), "complete")
    _check_totals(record.get("llm"), _LLM_TOTALS, "llm")
    tools = record.get("tools")
    _require(isinstance(tools, Mapping) and set(tools) == {*_TOOL_TOTALS, "by_name"}, "tools")
    _check_totals({key: tools[key] for key in _TOOL_TOTALS}, _TOOL_TOTALS, "tools")
    by_name = tools["by_name"]
    _require(isinstance(by_name, Mapping), "tools.by_name")
    for tool_name, rollup in by_name.items():
        _require(_is_token(tool_name), "tools.by_name")
        _check_totals(rollup, _TOOL_ROLLUP, "tools.by_name." + tool_name)
    breakdown = record.get("breakdown")
    _check_totals(breakdown, BREAKDOWN_SEGMENTS, "breakdown")
    _require(sum(breakdown[key] for key in BREAKDOWN_SEGMENTS) == record["duration_ms"], "breakdown")


def sanitize_record(raw: Mapping[str, Any]) -> SanitizedRecord:
    """Validate ``raw`` against the v3 whitelist without mutating it."""
    dropped: list[str] = []
    kind = raw.get("record") if isinstance(raw, Mapping) else None
    if kind not in RecordKind.ALL:
        return SanitizedRecord(None, error="record")
    record = _keep_known(raw, _EVENT_FIELDS if kind == RecordKind.EVENT else _RUN_FIELDS, dropped)
    try:
        if kind == RecordKind.EVENT:
            _check_event(record, dropped)
        else:
            _check_run(record)
    except _Rejected as exc:
        return SanitizedRecord(None, tuple(dropped), str(exc))
    return SanitizedRecord(record, tuple(dropped))
