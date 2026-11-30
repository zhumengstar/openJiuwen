# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Retention and capacity control for every local observability file.

All day-partitioned files -- run facts, their indexes and day rollups in each
workspace directory, metric snapshots under ``_system`` -- share one rule set:

- days older than ``retention_days`` are deleted;
- when the total reaches 90% of ``max_storage_bytes``, past days are evicted
  oldest first until it drops below 80%: first their details (events,
  metric snapshots, old-format files), which are most of the volume, then
  -- if that is not enough -- their run summaries and rollups too, so the
  overview and run list keep their history as long as possible;
- if the current UTC day alone reaches 90% of the limit, detail writing is
  paused and only run summaries are kept until the UTC day changes.

Business data is never touched: only files whose names match the
observability day-partition pattern are candidates. Files of the retired
``otel_trace-*`` format are kept until they age out under the same rule.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
import re
import time
from typing import Iterable, Optional

from utils.logging import get_logger

logger = get_logger("observability.storage")

EVICT_HIGH_WATERMARK = 0.9
EVICT_LOW_WATERMARK = 0.8
_DETAIL_PREFIXES = ("events-", "metrics-", "otel_trace-")
_DAY_FILE = re.compile(r"^(?:runs|events|rollup|metrics|otel_trace)-(\d{4}-\d{2}-\d{2})(?:\.[A-Za-z0-9.]+)?$")
_UNREADABLE_WARNING_INTERVAL_S = 600.0
_unreadable_warned_at: dict[str, float] = {}


@dataclass(frozen=True)
class StorageUsage:
    used_bytes: int
    max_bytes: int

    @property
    def usage_ratio(self) -> float:
        return round(self.used_bytes / self.max_bytes, 4) if self.max_bytes else 0.0

    def as_dict(self) -> dict[str, float]:
        return {"used_bytes": self.used_bytes, "max_bytes": self.max_bytes, "usage_ratio": self.usage_ratio}


@dataclass(frozen=True)
class MaintenanceResult:
    usage: StorageUsage
    retention_deleted_days: int
    evicted_days: int
    details_paused: bool


def _day_files(directories: Iterable[Path]) -> dict[str, list[tuple[Path, int]]]:
    by_day: dict[str, list[tuple[Path, int]]] = {}
    for directory in directories:
        # One unreadable directory (wrong permissions, mid-deletion) is skipped
        # so the limits keep applying to all the others.
        try:
            entries = list(directory.iterdir()) if directory.is_dir() else []
        except OSError:
            _report_unreadable(directory)
            continue
        for path in entries:
            match = _DAY_FILE.match(path.name)
            if not match or not path.is_file():
                continue
            try:
                size = path.stat().st_size
            except OSError:
                continue
            by_day.setdefault(match.group(1), []).append((path, size))
    return by_day


def _report_unreadable(directory: Path) -> None:
    now = time.monotonic()
    key = str(directory)
    if now - _unreadable_warned_at.get(key, float("-inf")) < _UNREADABLE_WARNING_INTERVAL_S:
        return
    _unreadable_warned_at[key] = now
    logger.warning("Observability storage skipped an unreadable directory: %s", directory, exc_info=True)


def measure(directories: Iterable[Path], max_bytes: int) -> StorageUsage:
    total = sum(size for files in _day_files(directories).values() for _path, size in files)
    return StorageUsage(used_bytes=total, max_bytes=int(max_bytes))


def maintain(
    directories: Iterable[Path],
    *,
    retention_days: int,
    max_bytes: int,
    today: Optional[date] = None,
) -> MaintenanceResult:
    resolved_dirs = list(directories)
    current_day = today or datetime.now(timezone.utc).date()
    cutoff = (current_day - timedelta(days=max(1, int(retention_days)) - 1)).isoformat()
    by_day = _day_files(resolved_dirs)

    retention_deleted = 0
    for day in sorted(by_day):
        if day >= cutoff:
            continue
        _delete(path for path, _size in by_day.pop(day))
        retention_deleted += 1

    limit = max(1, int(max_bytes))
    total = sum(size for files in by_day.values() for _path, size in files)
    evicted: set[str] = set()
    if total >= limit * EVICT_HIGH_WATERMARK:
        past_days = [day for day in sorted(by_day) if day < current_day.isoformat()]
        for details_only in (True, False):
            for day in past_days:
                if total < limit * EVICT_LOW_WATERMARK:
                    break
                files = by_day.get(day, [])
                doomed = [item for item in files if not details_only or item[0].name.startswith(_DETAIL_PREFIXES)]
                if not doomed:
                    continue
                _delete(path for path, _size in doomed)
                total -= sum(size for _path, size in doomed)
                by_day[day] = [item for item in files if item not in doomed]
                evicted.add(day)
    today_bytes = sum(size for _path, size in by_day.get(current_day.isoformat(), ()))
    return MaintenanceResult(
        usage=StorageUsage(used_bytes=total, max_bytes=limit),
        retention_deleted_days=retention_deleted,
        # A day losing its details and then its summaries is one evicted day.
        evicted_days=len(evicted),
        # Pausing at the high watermark keeps room for the summaries.
        details_paused=today_bytes >= limit * EVICT_HIGH_WATERMARK,
    )


def _delete(paths: Iterable[Path]) -> None:
    for path in paths:
        try:
            path.unlink()
        except FileNotFoundError:
            continue
        except OSError:
            continue
