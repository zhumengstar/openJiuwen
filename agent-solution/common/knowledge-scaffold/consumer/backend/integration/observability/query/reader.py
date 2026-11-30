# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Read side of the v3 run facts: visible scope, time windows, summaries.

Summaries live in the file of the UTC day the run *ended*, so a window that
filters on ``start_ms`` reads the files from the window's first day through
today. Ended days of 7d / 30d windows are served from ``rollup-*.json``:
per-day aggregates keyed by (start hour, user, model, status) that keep every
duration sample, so percentiles stay exact. A rollup is rebuilt whenever its
source ``runs`` files changed size (e.g. a crash-recovery backfill).
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
from typing import Any, Iterable, Iterator, Optional
import uuid

from integration.observability.facts.schema import SCHEMA_VERSION, RecordKind
from integration.observability.facts.store import (
    EVENTS_LAYOUT,
    RUNS_LAYOUT,
    iter_records,
    partition_paths,
)
from integration.observability.local_storage import read_or_rebuild_index
from integration.observability.paths import log_dir_workspace_exists, workspace_log_dir
from workspace.workspaces import list_workspaces, user_can_access_workspace

HOUR_MS = 3_600_000
DAY_MS = 24 * HOUR_MS
WINDOWS = {
    "1h": (HOUR_MS, 5 * 60_000, False),
    "24h": (DAY_MS, HOUR_MS, False),
    "7d": (7 * DAY_MS, DAY_MS, True),
    "30d": (30 * DAY_MS, DAY_MS, True),
}
DEFAULT_WINDOW = "24h"
ROLLUP_STEM = "rollup"
# Bumped whenever what a bucket aggregates changes: a finished day's runs file
# never changes size again, so the size alone would keep an old cache forever.
ROLLUP_VERSION = 3


@dataclass(frozen=True)
class Window:
    id: str
    from_ms: int
    to_ms: int
    bucket_ms: int
    day_aligned: bool

    def contains(self, start_ms: int) -> bool:
        return self.from_ms <= start_ms < self.to_ms

    def days(self) -> list[str]:
        first = datetime.fromtimestamp(self.from_ms / 1000, tz=timezone.utc).date()
        last = datetime.fromtimestamp((self.to_ms - 1) / 1000, tz=timezone.utc).date()
        return [(first + timedelta(days=offset)).isoformat() for offset in range((last - first).days + 1)]

    def as_dict(self) -> dict[str, Any]:
        return {"id": self.id, "from_ms": self.from_ms, "to_ms": self.to_ms, "bucket_ms": self.bucket_ms}


def _utc_midnight(timestamp_ms: int) -> int:
    return timestamp_ms - timestamp_ms % DAY_MS


def resolve_window(window_id: Optional[str], *, now_ms: int, retention_days: int) -> Window:
    """Bucket-aligned windows ending now.

    1h / 24h cover the current (partial) bucket plus the preceding full
    buckets, so the trend has exactly 12 / 24 buckets and every KPI counts the
    same runs as the trend; 7d / 30d cover whole UTC days through today. The
    window never reaches past the retention period.
    """
    resolved_id = window_id if window_id in WINDOWS else DEFAULT_WINDOW
    span_ms, bucket_ms, day_aligned = WINDOWS[resolved_id]
    from_ms = now_ms - now_ms % bucket_ms - (span_ms // bucket_ms - 1) * bucket_ms
    retention_floor = _utc_midnight(now_ms) - (max(1, int(retention_days)) - 1) * DAY_MS
    return Window(
        id=resolved_id,
        from_ms=max(from_ms, retention_floor),
        to_ms=now_ms + 1,
        bucket_ms=bucket_ms,
        day_aligned=day_aligned,
    )


@dataclass(frozen=True)
class VisibleScope:
    """What a user may read: admins every run, other users only the runs they started.

    ``workspaces`` are the workspaces the user can access (all of them for an
    admin); ``initiator`` is set for non-admin users, whose reads are limited
    to their own runs inside those workspaces.
    """

    workspaces: dict[str, dict[str, Any]]
    default_workspace_id: Optional[str] = None
    initiator: Optional[str] = None

    @classmethod
    def for_user(cls, user: Any) -> "VisibleScope":
        visible = {}
        default_id = None
        for workspace in list_workspaces():
            workspace_id = str(workspace.get("id") or "")
            if not workspace_id:
                continue
            is_default = bool(workspace.get("is_default"))
            if is_default:
                default_id = workspace_id
            if user_can_access_workspace(user, workspace, is_default):
                visible[workspace_id] = workspace
        initiator = None if getattr(user, "role", None) == "admin" else str(getattr(user, "username", "") or "")
        return cls(workspaces=visible, default_workspace_id=default_id, initiator=initiator)

    def sees(self, user_id: Optional[str]) -> bool:
        """Whether runs started by ``user_id`` are visible to this user."""
        return self.initiator is None or user_id == self.initiator

    def narrowed(self, workspace_id: Optional[str]) -> list[str]:
        if workspace_id:
            return [workspace_id] if workspace_id in self.workspaces else []
        return sorted(self.workspaces)

    def owned_workspaces(self) -> dict[str, set[str]]:
        """``{username: visible workspaces they own or are a member of}``.

        This is what each user's workspace switcher lists; the global default
        and unowned workspaces are open to everyone but belong to no one.
        """
        owned: dict[str, set[str]] = {}
        for workspace_id, workspace in self.workspaces.items():
            for username in (workspace.get("owner"), *(workspace.get("members") or ())):
                if isinstance(username, str) and username:
                    owned.setdefault(username, set()).add(workspace_id)
        return owned

    def workspace_display(self) -> dict[str, dict[str, str]]:
        """``{id: {"workspace_name", "workspace_owner"}}`` for run rows.

        The owner is given only when several visible workspaces share the name
        (every user's personal workspace has the same one).
        """
        names = Counter(str(workspace.get("name") or key) for key, workspace in self.workspaces.items())
        display = {}
        for workspace_id, workspace in self.workspaces.items():
            name = str(workspace.get("name") or workspace_id)
            owner = str(workspace.get("owner") or "") if names[name] > 1 else ""
            display[workspace_id] = {"workspace_name": name, "workspace_owner": owner}
        return display

    def options(self, workspace_ids: Iterable[str]) -> list[dict[str, Any]]:
        """Filter choices; the owner tells apart same-named personal workspaces."""
        choices = []
        for workspace_id in sorted(workspace_ids):
            workspace = self.workspaces[workspace_id]
            choices.append(
                {
                    "id": workspace_id,
                    "name": str(workspace.get("name") or workspace_id),
                    "owner": str(workspace.get("owner") or ""),
                    "is_default": workspace_id == self.default_workspace_id,
                }
            )
        return choices


def log_dir(workspace_id: str) -> Optional[Path]:
    try:
        return workspace_log_dir(workspace_id)
    except (KeyError, ValueError, OSError):
        return None


_SUMMARY_INTEGERS = ("start_ms", "end_ms", "duration_ms", "turn_id", "iterations")
_SUMMARY_TEXTS = ("run_id", "session_id", "user_id", "model", "status", "entry", "failure_category", "workspace_id")


def _counters(value: Any) -> bool:
    return isinstance(value, dict) and all(isinstance(count, int) for count in value.values())


def _well_formed(record: dict[str, Any]) -> bool:
    """Whether the read models can aggregate a summary line.

    The writer validates every record; this cheap shape check keeps a
    hand-edited or foreign line from failing every read of its day.
    """
    tools = record.get("tools") or {}
    if not isinstance(tools, dict):
        return False
    by_name = tools.get("by_name") or {}
    return (
        all(isinstance(record.get(key), (int, type(None))) for key in _SUMMARY_INTEGERS)
        and all(isinstance(record.get(key), (str, type(None))) for key in _SUMMARY_TEXTS)
        and _counters(record.get("llm") or {})
        and _counters(record.get("breakdown") or {})
        and isinstance(tools.get("calls", 0), int)
        and isinstance(tools.get("failures", 0), int)
        and isinstance(by_name, dict)
        and all(_counters(totals) for totals in by_name.values())
    )


_EVENT_INTEGERS = ("start_ms", "end_ms", "duration_ms", "iteration")
_EVENT_TEXTS = ("span_id", "parent_span_id", "event", "status", "failure_category")
_EVENT_COUNTS = ("tokens_input", "tokens_output", "tokens_cache_hit", "input_chars", "output_chars", "iterations")


def _well_formed_event(record: dict[str, Any]) -> bool:
    """The detail-line counterpart of ``_well_formed``: one bad line costs itself, not the run's detail."""
    attrs = record.get("attrs") or {}
    return (
        all(isinstance(record.get(key), (int, type(None))) for key in _EVENT_INTEGERS)
        and all(isinstance(record.get(key), (str, type(None))) for key in _EVENT_TEXTS)
        and isinstance(attrs, dict)
        and all(isinstance(attrs.get(key), (int, type(None))) for key in _EVENT_COUNTS)
        and isinstance(attrs.get("tool_name"), (str, type(None)))
    )


def summaries_in(paths: Iterable[Path]) -> Iterator[dict[str, Any]]:
    for record in iter_records(paths):
        if record.get("record") == RecordKind.RUN and _well_formed(record):
            yield record


def day_partitions(log_dir_path: Path, days: Iterable[str]) -> dict[str, list[Path]]:
    """The ``runs`` files of ``days`` by day, from one directory listing.

    Reading a window day by day would list the directory once per day; with
    many workspaces that listing, not the parsing, dominates a request.
    """
    by_day: dict[str, list[Path]] = {}
    for path in partition_paths(log_dir_path, RUNS_LAYOUT, days):
        by_day.setdefault(RUNS_LAYOUT.pattern.match(path.name).group(1), []).append(path)
    return by_day


def window_summaries(
    log_dir_path: Path,
    window: Window,
    days: Optional[Iterable[str]] = None,
    *,
    paths: Optional[list[Path]] = None,
) -> list[dict[str, Any]]:
    """Summaries whose run started inside ``window``; the last copy of a run wins."""
    if paths is None:
        paths = partition_paths(log_dir_path, RUNS_LAYOUT, window.days() if days is None else days)
    latest: dict[str, dict[str, Any]] = {}
    for record in summaries_in(paths):
        if window.contains(int(record.get("start_ms") or 0)):
            latest[str(record.get("run_id"))] = record
    return list(latest.values())


@dataclass
class RollupBucket:
    hour_ms: int
    user_id: Optional[str]
    model: Optional[str]
    status: str
    runs: int = 0
    incomplete: int = 0
    durations: list[int] = field(default_factory=list)
    tokens_input: int = 0
    tokens_output: int = 0
    tokens_cache_hit: int = 0
    breakdown: dict[str, int] = field(default_factory=dict)
    tools: dict[str, dict[str, int]] = field(default_factory=dict)

    def add(self, summary: dict[str, Any]) -> None:
        llm = summary.get("llm") or {}
        self.runs += 1
        self.incomplete += int(not summary.get("complete", True))
        self.durations.append(int(summary.get("duration_ms") or 0))
        self.tokens_input += int(llm.get("tokens_input") or 0)
        self.tokens_output += int(llm.get("tokens_output") or 0)
        self.tokens_cache_hit += int(llm.get("tokens_cache_hit") or 0)
        for key, value in (summary.get("breakdown") or {}).items():
            self.breakdown[key] = self.breakdown.get(key, 0) + int(value or 0)
        for name, totals in ((summary.get("tools") or {}).get("by_name") or {}).items():
            merged = self.tools.setdefault(name, {"calls": 0, "failures": 0, "sum_ms": 0})
            for key in merged:
                merged[key] += int(totals.get(key) or 0)

    def as_dict(self) -> dict[str, Any]:
        return dict(self.__dict__)


def _source_bytes(paths: list[Path]) -> int:
    total = 0
    for path in paths:
        try:
            total += path.stat().st_size
        except OSError:
            continue
    return total


def day_rollup(log_dir_path: Path, day: str, sources: Optional[list[Path]] = None) -> list[RollupBucket]:
    """Aggregates of the runs that ended on ``day`` (an already ended UTC day).

    ``sources`` are the day's ``runs`` files when the caller already listed them.
    """
    if sources is None:
        sources = partition_paths(log_dir_path, RUNS_LAYOUT, [day])
    source_bytes = _source_bytes(sources)
    if not source_bytes:
        return []
    path = log_dir_path / "{}-{}.json".format(ROLLUP_STEM, day)
    cached = _load_rollup(path, source_bytes)
    if cached is not None:
        return cached
    buckets: dict[tuple, RollupBucket] = {}
    latest: dict[str, dict[str, Any]] = {}
    for summary in summaries_in(sources):
        latest[str(summary.get("run_id"))] = summary
    for summary in latest.values():
        start_ms = int(summary.get("start_ms") or 0)
        key = (start_ms - start_ms % HOUR_MS, summary.get("user_id"), summary.get("model"), summary.get("status"))
        bucket = buckets.get(key)
        if bucket is None:
            bucket = buckets[key] = RollupBucket(*key)
        bucket.add(summary)
    result = list(buckets.values())
    # A cache file written into a workspace being deleted would make its removal fail.
    if log_dir_workspace_exists(log_dir_path):
        _write_rollup(path, day, source_bytes, result)
    return result


def _load_rollup(path: Path, source_bytes: int) -> Optional[list[RollupBucket]]:
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if (
        not isinstance(payload, dict)
        or payload.get("source_bytes") != source_bytes
        or payload.get("rollup_version") != ROLLUP_VERSION
    ):
        return None
    try:
        return [RollupBucket(**bucket) for bucket in payload.get("buckets") or ()]
    except TypeError:
        return None


def _write_rollup(path: Path, day: str, source_bytes: int, buckets: list[RollupBucket]) -> None:
    payload = {
        "schema_version": SCHEMA_VERSION,
        "record": "rollup",
        "day": day,
        "rollup_version": ROLLUP_VERSION,
        "source_bytes": source_bytes,
        "buckets": [bucket.as_dict() for bucket in buckets],
    }
    temporary = path.with_name("{}.{}.tmp".format(path.name, uuid.uuid4().hex))
    try:
        temporary.write_text(json.dumps(payload, ensure_ascii=True, separators=(",", ":")), encoding="utf-8")
        os.replace(temporary, path)
    except OSError:
        try:
            temporary.unlink()
        except OSError:
            pass


def find_summary(log_dir_path: Path, run_id: str, days: Iterable[str]) -> Optional[dict[str, Any]]:
    """Locate one run's summary through the ``runs`` indexes.

    Files are read newest first: the newest copy of a run is the one that
    counts, so the search stops at the first file holding it.
    """
    for path in reversed(partition_paths(log_dir_path, RUNS_LAYOUT, days)):
        found = None
        for record in _indexed_lines(path, RUNS_LAYOUT, run_id):
            if record.get("record") == RecordKind.RUN and _well_formed(record):
                found = record
        if found is not None:
            return found
    return None


def day_start_ms(day: str) -> int:
    """Start of a ``YYYY-MM-DD`` UTC day in epoch milliseconds."""
    return int(datetime.fromisoformat(day).replace(tzinfo=timezone.utc).timestamp() * 1000)


def days_between(start_ms: int, end_ms: int) -> list[str]:
    first = datetime.fromtimestamp(start_ms / 1000, tz=timezone.utc).date()
    last = datetime.fromtimestamp(max(start_ms, end_ms) / 1000, tz=timezone.utc).date()
    return [(first + timedelta(days=offset)).isoformat() for offset in range((last - first).days + 1)]


def run_events(log_dir_path: Path, summary: dict[str, Any]) -> list[dict[str, Any]]:
    """A run's detail lines, from its start day through its end day."""
    run_id = str(summary.get("run_id"))
    days = days_between(int(summary.get("start_ms") or 0), int(summary.get("end_ms") or 0))
    events = []
    for path in partition_paths(log_dir_path, EVENTS_LAYOUT, days):
        for record in _indexed_lines(path, EVENTS_LAYOUT, run_id):
            if record.get("record") == RecordKind.EVENT and _well_formed_event(record):
                events.append(record)
    return events


def _indexed_lines(path: Path, layout: Any, run_id: str) -> Iterator[dict[str, Any]]:
    # Reading an index takes a lock file and may rebuild the index; neither may
    # land in a workspace being deleted, whose runs are gone anyway.
    if not log_dir_workspace_exists(path.parent):
        return
    try:
        entries = read_or_rebuild_index(path, layout)
        with path.open("rb") as stream:
            for entry in entries:
                if entry.get("valid") and entry.get("run_id") != run_id:
                    continue
                stream.seek(int(entry.get("offset") or 0))
                raw = stream.read(int(entry.get("length") or 0))
                try:
                    record = json.loads(raw.decode("utf-8"))
                except (UnicodeDecodeError, ValueError):
                    continue
                if not isinstance(record, dict) or record.get("schema_version") != SCHEMA_VERSION:
                    continue
                if record.get("run_id") == run_id:
                    yield record
    except OSError:
        return
