# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Per-run summary accumulation over sanitized v3 detail records.

The same accumulator serves the live path (fed before records are queued, so
a dropped detail line never skews the summary) and crash recovery (fed by
replaying the detail file).
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Iterable, Optional

from integration.observability.facts.schema import (
    BREAKDOWN_SEGMENTS,
    SCHEMA_VERSION,
    FactEvent,
    FactStatus,
    LlmCaller,
    RecordKind,
)

_COMMON_KEYS = ("run_id", "session_id", "turn_id", "workspace_id", "user_id", "trace_id")
_RUN_ATTRS = ("model", "model_provider", "agent_mode", "entry")

Interval = tuple[int, int]


def merge_intervals(intervals: Iterable[Interval]) -> list[Interval]:
    merged: list[Interval] = []
    for start, end in sorted(item for item in intervals if item[1] > item[0]):
        if merged and start <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], end))
        else:
            merged.append((start, end))
    return merged


def subtract_intervals(source: list[Interval], removed: list[Interval]) -> list[Interval]:
    """Both inputs are merged (sorted, disjoint); so is the result."""
    result: list[Interval] = []
    index = 0
    for start, end in source:
        cursor = start
        while index < len(removed) and removed[index][1] <= cursor:
            index += 1
        probe = index
        while probe < len(removed) and removed[probe][0] < end:
            cut_start, cut_end = removed[probe]
            if cut_start > cursor:
                result.append((cursor, cut_start))
            cursor = max(cursor, cut_end)
            probe += 1
        if cursor < end:
            result.append((cursor, end))
    return result


def total_length(intervals: Iterable[Interval]) -> int:
    return sum(end - start for start, end in intervals)


def compute_breakdown(
    *,
    start_ms: int,
    end_ms: int,
    llm: Iterable[Interval],
    tool: Iterable[Interval],
    context: Iterable[Interval],
) -> dict[str, int]:
    """Attribute wall time by priority model > tool > context; the rest is other.

    The four segments always sum to the run duration, and concurrent tools
    count once because only the union of their intervals is attributed.
    """

    def clipped(intervals: Iterable[Interval]) -> list[Interval]:
        return merge_intervals((max(start, start_ms), min(end, end_ms)) for start, end in intervals)

    llm_union = clipped(llm)
    tool_only = subtract_intervals(clipped(tool), llm_union)
    context_only = subtract_intervals(subtract_intervals(clipped(context), llm_union), merge_intervals(tool_only))
    llm_ms = total_length(llm_union)
    tool_ms = total_length(tool_only)
    context_ms = total_length(context_only)
    duration = max(0, end_ms - start_ms)
    return {
        "llm_ms": llm_ms,
        "tool_ms": tool_ms,
        "context_ms": context_ms,
        "other_ms": max(0, duration - llm_ms - tool_ms - context_ms),
    }


@dataclass
class _ToolCall:
    span_id: str
    parent_span_id: Optional[str]
    name: str
    interval: Interval
    failed: bool
    status: str = "success"


@dataclass
class RunAccumulator:
    """Running totals for one run, built only from whitelisted v3 records."""

    base: dict[str, Any]
    start_ms: int
    attrs: dict[str, Any] = field(default_factory=dict)
    iterations: int = 0
    llm_calls: int = 0
    llm_failures: int = 0
    tokens_input: int = 0
    tokens_output: int = 0
    tokens_cache_hit: int = 0
    event_count: int = 0
    complete: bool = True
    last_failed_unit_category: Optional[str] = None
    _llm: list[Interval] = field(default_factory=list)
    _context: list[Interval] = field(default_factory=list)
    _tools: list[_ToolCall] = field(default_factory=list)

    def mark_incomplete(self) -> None:
        self.complete = False

    def add(self, record: dict[str, Any]) -> None:
        self.event_count += 1
        event = record.get("event")
        attrs = record.get("attrs") or {}
        interval = (int(record["start_ms"]), int(record["end_ms"]))
        failed = record.get("status") == FactStatus.ERROR
        if failed and event in (FactEvent.LLM_ENDED, FactEvent.TOOL_ENDED) and record.get("failure_category"):
            self.last_failed_unit_category = record["failure_category"]
        if event == FactEvent.RUN_STARTED:
            for key in _RUN_ATTRS:
                if attrs.get(key) is not None:
                    self.attrs[key] = attrs[key]
        elif event == FactEvent.ITERATION_ENDED:
            # Subagent and tool-internal loops have iterations of their own.
            if attrs.get("caller") in (None, "main"):
                self.iterations += 1
        elif event == FactEvent.CONTEXT_ENDED:
            self._context.append(interval)
        elif event == FactEvent.LLM_ENDED:
            self._add_llm(attrs, interval, failed)
        elif event == FactEvent.TOOL_ENDED:
            self._tools.append(
                _ToolCall(
                    span_id=record["span_id"],
                    parent_span_id=record.get("parent_span_id"),
                    name=str(attrs.get("tool_name") or ""),
                    interval=interval,
                    failed=failed,
                    status=str(record.get("status") or "success"),
                )
            )

    def _add_llm(self, attrs: dict[str, Any], interval: Interval, failed: bool) -> None:
        self.llm_calls += 1
        self.llm_failures += int(failed)
        self.tokens_input += int(attrs.get("tokens_input") or 0)
        self.tokens_output += int(attrs.get("tokens_output") or 0)
        self.tokens_cache_hit += int(attrs.get("tokens_cache_hit") or 0)
        self._llm.append(interval)
        if attrs.get("caller") != LlmCaller.MAIN:
            return
        for key in ("model", "model_provider"):
            if attrs.get(key) is not None:
                self.attrs.setdefault(key, attrs[key])

    def direct_tool_calls(self) -> list[_ToolCall]:
        # A tool whose parent is another tool (e.g. graph steps inside
        # business_data_search) is nested and excluded from tool statistics.
        tool_span_ids = {call.span_id for call in self._tools}
        return [call for call in self._tools if call.parent_span_id not in tool_span_ids]

    def build_summary(
        self,
        *,
        end_ms: int,
        status: str,
        failure_category: Optional[str],
    ) -> dict[str, Any]:
        end_ms = max(end_ms, self.start_ms)
        direct_calls = self.direct_tool_calls()
        by_name: dict[str, dict[str, int]] = {}
        for call in direct_calls:
            rollup = by_name.setdefault(call.name, {"calls": 0, "failures": 0, "sum_ms": 0})
            rollup["calls"] += 1
            rollup["failures"] += int(call.failed)
            rollup["sum_ms"] += call.interval[1] - call.interval[0]
        breakdown = compute_breakdown(
            start_ms=self.start_ms,
            end_ms=end_ms,
            llm=self._llm,
            tool=(call.interval for call in self._tools),
            context=self._context,
        )
        summary: dict[str, Any] = {
            "schema_version": SCHEMA_VERSION,
            "record": RecordKind.RUN,
            **{key: self.base.get(key) for key in _COMMON_KEYS},
            "start_ms": self.start_ms,
            "end_ms": end_ms,
            "duration_ms": end_ms - self.start_ms,
            "status": status,
            "model": self.attrs.get("model"),
            "model_provider": self.attrs.get("model_provider"),
            "agent_mode": self.attrs.get("agent_mode"),
            "entry": self.attrs.get("entry"),
            "iterations": self.iterations,
            "llm": {
                "calls": self.llm_calls,
                "failures": self.llm_failures,
                "tokens_input": self.tokens_input,
                "tokens_output": self.tokens_output,
                "tokens_cache_hit": self.tokens_cache_hit,
            },
            "tools": {
                "calls": len(direct_calls),
                "failures": sum(int(call.failed) for call in direct_calls),
                "by_name": by_name,
            },
            "breakdown": {key: breakdown[key] for key in BREAKDOWN_SEGMENTS},
            "event_count": self.event_count,
            "complete": self.complete,
        }
        if failure_category:
            summary["failure_category"] = failure_category
        return summary
