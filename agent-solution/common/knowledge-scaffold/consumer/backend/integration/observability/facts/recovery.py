# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Backfill summaries for runs a previous process never finished.

A process killed mid-run (OOM, SIGKILL) leaves ``run.started`` and some
detail lines on disk but no summary, which would hide the run from every
page. On startup the recorder replays those details through the same
accumulator as the live path and appends an ``Interrupted`` summary.
"""

from __future__ import annotations

from pathlib import Path
from typing import Any, Callable, Iterable

from integration.observability.facts.accumulator import RunAccumulator
from integration.observability.facts.schema import FactEvent, FactStatus, FailureCategory, RecordKind, sanitize_record
from integration.observability.facts.store import (
    EVENTS_LAYOUT,
    RUNS_LAYOUT,
    iter_records,
    partition_paths,
    recent_utc_days,
)
from utils.logging import get_logger

logger = get_logger("observability.facts.recovery")

RECOVERY_DAYS = 2
_BASE_KEYS = ("run_id", "session_id", "turn_id", "workspace_id", "user_id", "trace_id")


def recover_interrupted_runs(
    *,
    log_dirs: Iterable[Path],
    started_before_ms: int,
    now_ms: int,
    write_summary: Callable[[Path, dict[str, Any]], None],
    live_run_ids: Iterable[str] = (),
) -> int:
    """Return how many interrupted runs received a backfilled summary.

    Only runs started before ``started_before_ms`` are considered, so runs the
    current process is still executing are never touched; ``live_run_ids``
    are runs another process is still executing.
    """
    live = set(live_run_ids)
    days = recent_utc_days(now_ms, RECOVERY_DAYS)
    recovered = 0
    for log_dir in log_dirs:
        # One unreadable or full workspace must not cost the others their recovery.
        try:
            recovered += _recover_directory(log_dir, days, started_before_ms, live, write_summary)
        except Exception:
            logger.warning("Failed to recover interrupted runs in %s", log_dir, exc_info=True)
    return recovered


def _recover_directory(
    log_dir: Path,
    days: list[str],
    started_before_ms: int,
    live: set[str],
    write_summary: Callable[[Path, dict[str, Any]], None],
) -> int:
    summarized = {
        record.get("run_id")
        for record in iter_records(partition_paths(log_dir, RUNS_LAYOUT, days))
        if record.get("record") == RecordKind.RUN
    }
    details: dict[str, list[dict[str, Any]]] = {}
    for record in iter_records(partition_paths(log_dir, EVENTS_LAYOUT, days)):
        run_id = record.get("run_id")
        if record.get("record") == RecordKind.EVENT and run_id not in summarized and run_id not in live:
            details.setdefault(run_id, []).append(record)
    recovered = 0
    for run_id, records in details.items():
        try:
            summary = _interrupted_summary(records, started_before_ms)
        except (KeyError, TypeError, ValueError):
            # A damaged line costs its own run, not the workspace's recovery.
            logger.warning("Skipped recovering run %s: its detail lines are malformed", run_id)
            continue
        if summary is not None:
            write_summary(log_dir, summary)
            recovered += 1
    return recovered


def _interrupted_summary(records: list[dict[str, Any]], started_before_ms: int) -> dict[str, Any] | None:
    started = next((record for record in records if record.get("event") == FactEvent.RUN_STARTED), None)
    if started is None or int(started["start_ms"]) >= started_before_ms:
        return None
    accumulator = RunAccumulator(
        base={key: started.get(key) for key in _BASE_KEYS},
        start_ms=int(started["start_ms"]),
    )
    for record in sorted(records, key=lambda item: (int(item["end_ms"]), item.get("event") != FactEvent.RUN_STARTED)):
        accumulator.add(record)
    accumulator.mark_incomplete()
    # A run whose end is on disk but whose summary was lost keeps its outcome.
    ended = next((record for record in records if record.get("event") == FactEvent.RUN_ENDED), None)
    end_ms = int(ended["end_ms"]) if ended else max(int(record["end_ms"]) for record in records)
    status = str(ended.get("status")) if ended else FactStatus.ERROR
    category = ended.get("failure_category") if ended else FailureCategory.INTERRUPTED
    result = sanitize_record(accumulator.build_summary(end_ms=end_ms, status=status, failure_category=category))
    return result.record
