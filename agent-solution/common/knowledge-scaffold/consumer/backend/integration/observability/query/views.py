# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Page read models: overview, run list, run detail and the Modeling fallback.

Every number comes from run facts (summaries and detail lines); process
metrics are never read here.
"""

from __future__ import annotations

import base64
import binascii
from dataclasses import dataclass, field
import json
from math import ceil
from typing import Any, Iterable, Optional

from integration.observability.facts.schema import BREAKDOWN_SEGMENTS, FactEvent, FactStatus
from integration.observability.facts.store import utc_day
from integration.observability.query.reader import (
    DAY_MS,
    RollupBucket,
    VisibleScope,
    Window,
    day_partitions,
    day_rollup,
    day_start_ms,
    days_between,
    find_summary,
    log_dir,
    run_events,
    summaries_in,
    window_summaries,
)

PERCENTILES = (("p50", 0.50), ("p75", 0.75), ("p90", 0.90), ("p95", 0.95), ("p99", 0.99))
TOP_TOOLS = 5
RECENT_RUNS = 5
DEFAULT_PAGE_SIZE = 50
MAX_PAGE_SIZE = 200
SORT_KEYS = ("start_ms", "duration_ms")
RUN_STATUSES = FactStatus.RUN
_EVENT_KINDS = {
    FactEvent.RUN_ENDED: "run",
    FactEvent.LOOP_ENDED: "loop",
    FactEvent.ITERATION_ENDED: "iteration",
    FactEvent.CONTEXT_ENDED: "context",
    FactEvent.LLM_ENDED: "llm",
    FactEvent.TOOL_ENDED: "tool",
}


@dataclass(frozen=True)
class RunFilters:
    user: Optional[str] = None
    workspace: Optional[str] = None
    status: Optional[str] = None
    model: Optional[str] = None
    session: Optional[str] = None
    tool: Optional[str] = None
    from_ms: Optional[int] = None
    to_ms: Optional[int] = None
    min_ms: Optional[int] = None

    def matches(self, summary: dict[str, Any]) -> bool:
        tools = (summary.get("tools") or {}).get("by_name") or {}
        start_ms = int(summary.get("start_ms") or 0)
        checks = (
            self.user is None or summary.get("user_id") == self.user,
            self.status is None or summary.get("status") == self.status,
            self.model is None or summary.get("model") == self.model,
            self.session is None or summary.get("session_id") == self.session,
            self.tool is None or self.tool in tools,
            self.from_ms is None or start_ms >= self.from_ms,
            self.to_ms is None or start_ms < self.to_ms,
            self.min_ms is None or int(summary.get("duration_ms") or 0) >= self.min_ms,
        )
        return all(checks)

    def matches_bucket(self, bucket: RollupBucket) -> bool:
        return (
            (self.user is None or bucket.user_id == self.user)
            and (self.status is None or bucket.status == self.status)
            and (self.model is None or bucket.model == self.model)
        )

    def overview_dict(self) -> dict[str, Optional[str]]:
        return {"user": self.user, "workspace": self.workspace, "status": self.status, "model": self.model}

    def list_dict(self) -> dict[str, Any]:
        return {
            **self.overview_dict(),
            "session": self.session,
            "tool": self.tool,
            "from": self.from_ms,
            "to": self.to_ms,
            "min_ms": self.min_ms,
        }


def run_row(summary: dict[str, Any]) -> dict[str, Any]:
    llm = summary.get("llm") or {}
    tools = summary.get("tools") or {}
    return {
        "run_id": summary.get("run_id"),
        "session_id": summary.get("session_id"),
        "turn_id": summary.get("turn_id"),
        "workspace_id": summary.get("workspace_id"),
        "user_id": summary.get("user_id"),
        "entry": summary.get("entry"),
        "agent_mode": summary.get("agent_mode"),
        "model": summary.get("model"),
        "model_provider": summary.get("model_provider"),
        "status": summary.get("status"),
        "failure_category": summary.get("failure_category"),
        "start_ms": summary.get("start_ms"),
        "end_ms": summary.get("end_ms"),
        "duration_ms": summary.get("duration_ms"),
        "iterations": summary.get("iterations"),
        "llm_calls": llm.get("calls", 0),
        "llm_failures": llm.get("failures", 0),
        "tokens_input": llm.get("tokens_input", 0),
        "tokens_output": llm.get("tokens_output", 0),
        "tokens_cache_hit": llm.get("tokens_cache_hit", 0),
        "tool_calls": tools.get("calls", 0),
        "tool_failures": tools.get("failures", 0),
        "complete": bool(summary.get("complete", True)),
    }


def nearest_rank(ordered: list[int], fraction: float) -> int:
    return ordered[max(1, ceil(len(ordered) * fraction)) - 1]


def percentiles(ordered: list[int]) -> dict[str, int]:
    return {name: nearest_rank(ordered, fraction) for name, fraction in PERCENTILES}


def _after_cursor(position: tuple[int, str], cursor: tuple[int, str], descending: bool) -> bool:
    return position < cursor if descending else position > cursor


@dataclass
class _OverviewTotals:
    window: Window
    statuses: dict[str, int] = field(default_factory=dict)
    incomplete: int = 0
    durations: list[int] = field(default_factory=list)
    tokens: dict[str, int] = field(default_factory=lambda: {"input": 0, "output": 0, "cache_hit": 0})
    breakdown: dict[str, int] = field(default_factory=lambda: dict.fromkeys(BREAKDOWN_SEGMENTS, 0))
    tools: dict[str, dict[str, int]] = field(default_factory=dict)
    trend: dict[int, list[int]] = field(default_factory=dict)

    def add_summary(self, summary: dict[str, Any]) -> None:
        llm = summary.get("llm") or {}
        self._add_common(
            start_ms=int(summary.get("start_ms") or 0),
            status=str(summary.get("status") or ""),
            runs=1,
            incomplete=int(not summary.get("complete", True)),
        )
        self.durations.append(int(summary.get("duration_ms") or 0))
        self.tokens["input"] += int(llm.get("tokens_input") or 0)
        self.tokens["output"] += int(llm.get("tokens_output") or 0)
        self.tokens["cache_hit"] += int(llm.get("tokens_cache_hit") or 0)
        self._add_breakdown(summary.get("breakdown") or {})
        self._add_tools((summary.get("tools") or {}).get("by_name") or {})

    def add_bucket(self, bucket: RollupBucket) -> None:
        self._add_common(
            start_ms=bucket.hour_ms,
            status=bucket.status,
            runs=bucket.runs,
            incomplete=bucket.incomplete,
        )
        self.durations.extend(bucket.durations)
        self.tokens["input"] += bucket.tokens_input
        self.tokens["output"] += bucket.tokens_output
        self.tokens["cache_hit"] += bucket.tokens_cache_hit
        self._add_breakdown(bucket.breakdown)
        self._add_tools(bucket.tools)

    def _add_common(self, *, start_ms, status, runs, incomplete) -> None:
        self.statuses[status] = self.statuses.get(status, 0) + runs
        self.incomplete += incomplete
        bucket_start = start_ms - start_ms % self.window.bucket_ms
        counts = self.trend.setdefault(bucket_start, [0, 0, 0])
        counts[0] += runs
        counts[1] += runs if status == FactStatus.ERROR else 0
        counts[2] += runs if status == FactStatus.CANCELLED else 0

    def _add_breakdown(self, breakdown: dict[str, Any]) -> None:
        for key in BREAKDOWN_SEGMENTS:
            self.breakdown[key] += int(breakdown.get(key) or 0)

    def _add_tools(self, by_name: dict[str, Any]) -> None:
        for name, totals in by_name.items():
            merged = self.tools.setdefault(name, {"calls": 0, "failures": 0, "sum_ms": 0})
            for key in merged:
                merged[key] += int(totals.get(key) or 0)

    def summary(self) -> dict[str, Any]:
        run_count = sum(self.statuses.values())
        success = self.statuses.get(FactStatus.SUCCESS, 0)
        awaiting = self.statuses.get(FactStatus.AWAITING_INPUT, 0)
        ordered = sorted(self.durations)
        has_runs = run_count > 0
        return {
            "run_count": run_count,
            "success_count": success,
            "awaiting_input_count": awaiting,
            "error_count": self.statuses.get(FactStatus.ERROR, 0),
            "cancelled_count": self.statuses.get(FactStatus.CANCELLED, 0),
            "incomplete_count": self.incomplete,
            "success_rate": round((success + awaiting) / run_count, 4) if has_runs else None,
            "duration_ms": percentiles(ordered) if has_runs else None,
            # Rounded half up, like the segment averages that must add up to it.
            "avg_duration_ms": int(sum(ordered) / run_count + 0.5) if has_runs else None,
            "tokens": {
                **self.tokens,
                "total": self.tokens["input"] + self.tokens["output"],
                "cache_hit_rate": (
                    round(self.tokens["cache_hit"] / self.tokens["input"], 4) if self.tokens["input"] else None
                ),
            },
        }

    def trend_rows(self) -> list[dict[str, int]]:
        bucket_ms = self.window.bucket_ms
        start = self.window.from_ms - self.window.from_ms % bucket_ms
        rows = []
        while start < self.window.to_ms:
            run_count, error_count, cancelled_count = self.trend.get(start, (0, 0, 0))
            rows.append(
                {
                    "start_ms": start,
                    "end_ms": start + bucket_ms,
                    "run_count": run_count,
                    "error_count": error_count,
                    "cancelled_count": cancelled_count,
                }
            )
            start += bucket_ms
        return rows

    def top_tools(self) -> list[dict[str, Any]]:
        rows = [
            {**totals, "tool_name": name, "avg_ms": round(totals["sum_ms"] / totals["calls"])}
            for name, totals in self.tools.items()
            if totals["calls"]
        ]
        rows.sort(key=lambda row: (-row["avg_ms"], row["tool_name"]))
        return rows[:TOP_TOOLS]

    def average_breakdown(self) -> Optional[dict[str, int]]:
        """Per-run segment averages that add up to the rounded average duration.

        Rounding each segment alone can miss the total by a few ms; the
        largest remainders take the difference.
        """
        run_count = sum(self.statuses.values())
        if not run_count:
            return None
        exact = {key: value / run_count for key, value in self.breakdown.items()}
        averages = {key: int(value) for key, value in exact.items()}
        target = int(sum(self.breakdown.values()) / run_count + 0.5)
        by_remainder = sorted(exact, key=lambda key: exact[key] - averages[key], reverse=True)
        for key in by_remainder[: max(0, target - sum(averages.values()))]:
            averages[key] += 1
        return averages


@dataclass
class _FilterOptions:
    """Choices for the filter bar: everything visible in the window, unfiltered."""

    users: set[str] = field(default_factory=set)
    models: set[str] = field(default_factory=set)

    def add(self, user_id: Optional[str], model: Optional[str]) -> None:
        if user_id:
            self.users.add(user_id)
        if model:
            self.models.add(model)

    def add_users(self, usernames: Iterable[str]) -> None:
        self.users.update(str(username) for username in usernames if username)

    def as_dict(self, scope: VisibleScope) -> dict[str, Any]:
        # A user's workspaces are the ones they own or belong to, as in their
        # workspace switcher; their runs elsewhere show under "all workspaces".
        owned = scope.owned_workspaces()
        listed = scope.workspaces.keys() if scope.initiator is None else owned.get(scope.initiator, set())
        return {
            "users": sorted(self.users),
            "workspaces": scope.options(listed),
            "user_workspaces": {user: sorted(owned.get(user, ())) for user in sorted(self.users)},
            "models": sorted(self.models),
        }


def build_overview(
    scope: VisibleScope,
    window: Window,
    filters: RunFilters,
    *,
    today: str,
    known_users: Iterable[str] = (),
) -> dict[str, Any]:
    """``known_users`` (every account, for admins) join the initiators seen in the window."""
    totals = _OverviewTotals(window=window)
    options = _FilterOptions()
    if scope.initiator is None:
        options.add_users(known_users)
    recent: list[dict[str, Any]] = []
    for workspace_id in scope.narrowed(None):
        directory = log_dir(workspace_id)
        if directory is None:
            continue
        files = day_partitions(directory, window.days())
        selected = filters.workspace in (None, workspace_id)
        raw_paths = []
        for day, paths in files.items():
            if not (window.day_aligned and day < today):
                raw_paths.extend(paths)
                continue
            for bucket in day_rollup(directory, day, paths):
                if not window.contains(bucket.hour_ms) or not scope.sees(bucket.user_id):
                    continue
                options.add(bucket.user_id, bucket.model)
                if selected and filters.matches_bucket(bucket):
                    totals.add_bucket(bucket)
        for summary in window_summaries(directory, window, paths=raw_paths):
            if not scope.sees(summary.get("user_id")):
                continue
            options.add(summary.get("user_id"), summary.get("model"))
            if selected and filters.matches(summary):
                totals.add_summary(summary)
                recent.append(summary)
    if window.day_aligned:
        # Rolled-up days carry no rows, so the newest runs are read separately.
        recent = _recent_summaries(scope, window, filters)
    recent.sort(key=lambda summary: (int(summary.get("start_ms") or 0), str(summary.get("run_id"))), reverse=True)
    display = scope.workspace_display()
    return {
        "window": window.as_dict(),
        "filters": filters.overview_dict(),
        "options": options.as_dict(scope),
        "summary": totals.summary(),
        "trend": totals.trend_rows(),
        "tools": totals.top_tools(),
        "breakdown": totals.average_breakdown(),
        "recent_runs": [
            {**run_row(summary), **display.get(str(summary.get("workspace_id")), {})}
            for summary in recent[:RECENT_RUNS]
        ],
    }


def _visible_match(scope: VisibleScope, filters: RunFilters, summary: dict[str, Any]) -> bool:
    return scope.sees(summary.get("user_id")) and filters.matches(summary)


def _recent_summaries(scope: VisibleScope, window: Window, filters: RunFilters) -> list[dict[str, Any]]:
    """The newest matching runs of a day-aligned window, newest day file first.

    A day file holds the runs that ended that day, so a long run started
    yesterday can sit in today's file. Reading stops once the five newest
    runs found so far all started on or after the day just read: no older
    file holds a run that started later. A run's newest copy wins.
    """
    latest: dict[str, dict[str, Any]] = {}
    seen: set[str] = set()
    directories = [log_dir(workspace_id) for workspace_id in scope.narrowed(filters.workspace)]
    listings = [(directory, day_partitions(directory, window.days())) for directory in directories if directory]
    for day in reversed(window.days()):
        for directory, files in listings:
            for summary in window_summaries(directory, window, paths=files.get(day, [])):
                run_id = str(summary.get("run_id"))
                # Only a run's newest copy decides whether it matches.
                if run_id in seen:
                    continue
                seen.add(run_id)
                if _visible_match(scope, filters, summary):
                    latest[run_id] = summary
        newest = sorted((int(summary.get("start_ms") or 0) for summary in latest.values()), reverse=True)
        if len(newest) >= RECENT_RUNS and newest[RECENT_RUNS - 1] >= day_start_ms(day):
            break
    return list(latest.values())


def encode_cursor(sort_value: int, run_id: str) -> str:
    raw = json.dumps([sort_value, run_id], separators=(",", ":")).encode("utf-8")
    return base64.urlsafe_b64encode(raw).decode("ascii")


def decode_cursor(cursor: Optional[str]) -> Optional[tuple[int, str]]:
    if not cursor:
        return None
    try:
        value, run_id = json.loads(base64.urlsafe_b64decode(cursor.encode("ascii")))
        return int(value), str(run_id)
    # A crafted cursor (e.g. Infinity or deep nesting) restarts from page one.
    except (ValueError, TypeError, OverflowError, RecursionError, binascii.Error, UnicodeEncodeError):
        return None


def list_runs(
    scope: VisibleScope,
    window: Window,
    filters: RunFilters,
    *,
    sort: str = "start_ms",
    order: str = "desc",
    cursor: Optional[str] = None,
    limit: int = DEFAULT_PAGE_SIZE,
) -> dict[str, Any]:
    sort_key = sort if sort in SORT_KEYS else "start_ms"
    descending = order != "asc"
    page_size = min(max(int(limit or DEFAULT_PAGE_SIZE), 1), MAX_PAGE_SIZE)
    matches = []
    for workspace_id in scope.narrowed(filters.workspace):
        directory = log_dir(workspace_id)
        if directory is not None:
            matches.extend(
                summary for summary in window_summaries(directory, window) if _visible_match(scope, filters, summary)
            )

    def key(summary: dict[str, Any]) -> tuple[int, str]:
        return int(summary.get(sort_key) or 0), str(summary.get("run_id"))

    matches.sort(key=key, reverse=descending)
    position = decode_cursor(cursor)
    if position is not None:
        matches_after = [summary for summary in matches if _after_cursor(key(summary), position, descending)]
    else:
        matches_after = matches
    page = matches_after[:page_size]
    has_more = len(matches_after) > page_size
    return {
        "window": {"id": window.id, "from_ms": window.from_ms, "to_ms": window.to_ms},
        "filters": filters.list_dict(),
        "sort": sort_key,
        "order": "desc" if descending else "asc",
        "total": len(matches),
        "runs": [run_row(summary) for summary in page],
        "next_cursor": encode_cursor(*key(page[-1])) if page and has_more else None,
    }


def locate_run(
    scope_ids: Iterable[str],
    run_id: str,
    *,
    now_ms: int,
    retention_days: int,
    initiator: Optional[str] = None,
) -> Optional[tuple[str, dict[str, Any]]]:
    """Find a run's summary within the retention period of the given workspaces.

    With ``initiator`` set, a run started by someone else is not found.
    """
    days = days_between(now_ms - (max(1, retention_days) - 1) * DAY_MS, now_ms)
    for workspace_id in scope_ids:
        directory = log_dir(workspace_id)
        if directory is None:
            continue
        summary = find_summary(directory, run_id, days)
        if summary is not None:
            return (workspace_id, summary) if initiator is None or summary.get("user_id") == initiator else None
    return None


def next_session_run(
    workspace_id: str,
    summary: dict[str, Any],
    *,
    now_ms: int,
    initiator: Optional[str] = None,
) -> Optional[dict[str, Any]]:
    """The session's run after this one, if it exists yet.

    A run that asks the user for input ends there; the answer starts the
    session's next run. Turns of a session run one at a time, so that run is
    the earliest later turn, and its summary lands no earlier than this run's
    end day.
    """
    directory = log_dir(workspace_id)
    session_id, turn_id = summary.get("session_id"), int(summary.get("turn_id") or 0)
    if directory is None or not session_id:
        return None
    end_ms = int(summary.get("end_ms") or summary.get("start_ms") or 0)
    # Session ids are only unique per user (protocol clients may choose them),
    # so the next turn must also be the same user's.
    user_id = summary.get("user_id")

    def is_later_turn(candidate: dict[str, Any]) -> bool:
        return (
            candidate.get("session_id") == session_id
            and candidate.get("user_id") == user_id
            and int(candidate.get("turn_id") or 0) > turn_id
            and initiator in (None, candidate.get("user_id"))
        )

    days = days_between(end_ms, now_ms)
    files = day_partitions(directory, days)
    for day in days:
        later: dict[str, dict[str, Any]] = {}
        for candidate in summaries_in(files.get(day, [])):
            if is_later_turn(candidate):
                later[str(candidate.get("run_id"))] = candidate  # the newest copy of a run wins
        if later:
            following = min(later.values(), key=lambda candidate: int(candidate.get("turn_id") or 0))
            return {key: following.get(key) for key in ("run_id", "status", "start_ms")}
    return None


def build_run_detail(workspace_id: str, summary: dict[str, Any]) -> dict[str, Any]:
    directory = log_dir(workspace_id)
    records = run_events(directory, summary) if directory is not None else []
    root = next((record for record in records if record.get("event") == FactEvent.RUN_ENDED), None)
    started = next((record for record in records if record.get("event") == FactEvent.RUN_STARTED), None)
    root_span_id = (root or started or {}).get("span_id") or "run:{}".format(summary.get("run_id"))
    projected = [_project_event(record) for record in records if record.get("event") in _EVENT_KINDS]
    if root is None:
        # Recovered or interrupted runs have no run.ended line; the summary stands in.
        projected.append(_summary_root(summary, root_span_id))
    span_ids = {event["span_id"] for event in projected}
    tool_spans = {event["span_id"] for event in projected if event["kind"] == "tool"}
    for event in projected:
        if event["kind"] == "run":
            event["parent_span_id"] = None
            continue
        if event["parent_span_id"] not in span_ids:
            event["parent_span_id"] = root_span_id
            event["detached"] = True
        event["nested"] = event["kind"] == "tool" and event["parent_span_id"] in tool_spans
    projected.sort(key=lambda event: (event["start_ms"], event["kind"] != "run", event["end_ms"]))
    llm_events = [event for event in projected if event["kind"] == "llm"]
    run = {
        **run_row(summary),
        "trace_id": summary.get("trace_id"),
        "breakdown": summary.get("breakdown"),
    }
    return {
        "run": run,
        "events": projected,
        "llm_total": {
            "calls": len(llm_events),
            "tokens_input": sum(int(event["attrs"].get("tokens_input") or 0) for event in llm_events),
            "tokens_output": sum(int(event["attrs"].get("tokens_output") or 0) for event in llm_events),
            "duration_ms": sum(event["duration_ms"] for event in llm_events),
        },
        "tools": sorted(
            (
                {"tool_name": name, **totals}
                for name, totals in ((summary.get("tools") or {}).get("by_name") or {}).items()
            ),
            key=lambda row: (-row["sum_ms"], row["tool_name"]),
        ),
    }


def _project_event(record: dict[str, Any]) -> dict[str, Any]:
    return {
        "span_id": record.get("span_id"),
        "parent_span_id": record.get("parent_span_id"),
        "kind": _EVENT_KINDS[record["event"]],
        "start_ms": int(record.get("start_ms") or 0),
        "end_ms": int(record.get("end_ms") or 0),
        "duration_ms": int(record.get("duration_ms") or 0),
        "status": record.get("status"),
        "failure_category": record.get("failure_category"),
        "iteration": record.get("iteration"),
        "attrs": dict(record.get("attrs") or {}),
        "nested": False,
        "detached": False,
    }


def _summary_root(summary: dict[str, Any], span_id: str) -> dict[str, Any]:
    return {
        "span_id": span_id,
        "parent_span_id": None,
        "kind": "run",
        "start_ms": int(summary.get("start_ms") or 0),
        "end_ms": int(summary.get("end_ms") or 0),
        "duration_ms": int(summary.get("duration_ms") or 0),
        "status": summary.get("status"),
        "failure_category": summary.get("failure_category"),
        "iteration": None,
        "attrs": {},
        "nested": False,
        "detached": False,
    }


def modeling_run_tools(workspace_id: str, summary: dict[str, Any]) -> dict[str, Any]:
    """The Modeling fallback contract: direct tool calls ordered by start time."""
    detail = build_run_detail(workspace_id, summary)
    tools = [
        event
        for event in detail["events"]
        if event["kind"] == "tool" and not event["nested"]
    ]
    return {
        "run_id": summary.get("run_id"),
        "session_id": summary.get("session_id"),
        "status": summary.get("status"),
        "tools": [
            {
                "labels": {"tool_name": event["attrs"].get("tool_name")},
                "status": event["status"],
                "duration_ms": event["duration_ms"],
            }
            for event in tools
        ],
    }


def today_utc(now_ms: int) -> str:
    return utc_day(now_ms)
