# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Day-partitioned v3 fact files: ``runs-*`` summaries and ``events-*`` details.

Both families reuse the indexed append-only partitions of ``local_storage``;
only the file names, the UTC partition day and the index fields differ.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import time
from typing import Any, Iterable, Iterator

from integration.observability.facts.schema import SCHEMA_VERSION
from integration.observability.local_storage import PartitionLayout

_INDEX_FIELDS = ("run_id", "event", "start_ms", "end_ms", "status")


def utc_day(timestamp_ms: int) -> str:
    return datetime.fromtimestamp(timestamp_ms / 1000, tz=timezone.utc).date().isoformat()


def recent_utc_days(now_ms: int, count: int) -> list[str]:
    today = datetime.fromtimestamp(now_ms / 1000, tz=timezone.utc).date()
    return [(today - timedelta(days=offset)).isoformat() for offset in range(count)]


def _partition_day(record: dict[str, Any]) -> str:
    # A record lands in the UTC day it ended, so a run summary sits in the
    # file of its end day even when the run started before midnight.
    end_ms = record.get("end_ms")
    return utc_day(int(end_ms) if isinstance(end_ms, int) and end_ms > 0 else int(time.time() * 1000))


def _index_entry(record: Any, *, offset: int, length: int, data_size: int) -> dict[str, Any]:
    valid = isinstance(record, dict) and record.get("schema_version") == SCHEMA_VERSION
    entry: dict[str, Any] = {
        "offset": int(offset),
        "length": int(length),
        "data_size": int(data_size),
        "valid": valid,
    }
    if valid:
        entry.update({name: record[name] for name in _INDEX_FIELDS if record.get(name) is not None})
    return entry


EVENTS_LAYOUT = PartitionLayout(stem="events", day_of=_partition_day, index_entry=_index_entry)
RUNS_LAYOUT = PartitionLayout(stem="runs", day_of=_partition_day, index_entry=_index_entry)


def partition_paths(log_dir: Path, layout: PartitionLayout, days: Iterable[str]) -> list[Path]:
    pattern = layout.pattern
    wanted = set(days)
    # An unreadable directory (permissions, mid-deletion) reads as empty, so
    # one workspace cannot fail every page that spans all of them.
    try:
        entries = list(log_dir.iterdir()) if log_dir.is_dir() else []
    except OSError:
        return []
    matches = []
    for path in entries:
        match = pattern.match(path.name)
        if match and match.group(1) in wanted:
            matches.append((match.group(1), int(match.group(2) or 0), path))
    return [path for _day, _number, path in sorted(matches)]


def iter_records(paths: Iterable[Path]) -> Iterator[dict[str, Any]]:
    """Yield v3 records, skipping torn or foreign lines."""
    for path in paths:
        try:
            # A corrupt byte costs its line, not the whole day file: records are
            # written ASCII-only, so a replacement character marks a damaged line.
            with path.open("r", encoding="utf-8", errors="replace") as lines:
                for line in lines:
                    if "\ufffd" in line:
                        continue
                    try:
                        record = json.loads(line)
                    except json.JSONDecodeError:
                        continue
                    if isinstance(record, dict) and record.get("schema_version") == SCHEMA_VERSION:
                        yield record
        except OSError:
            continue
