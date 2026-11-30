# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Low-cardinality process metrics with periodic local snapshots.

Every metric is defined once in ``CATALOG`` with its label whitelist. Values
are aggregated in memory and written to ``_system/metrics-YYYY-MM-DD.jsonl``
by the maintenance loop: counters and histograms as deltas since the previous
snapshot, gauges as current values. Pages never read these snapshots; run
facts are the only page data source. Recording is a no-op while local
observability is disabled.
"""

from __future__ import annotations

import bisect
from dataclasses import dataclass, field
import json
from pathlib import Path
import threading
import time
from typing import Any, Callable, Optional

from integration.observability.config import current_config
from utils.logging import get_logger

logger = get_logger("observability.metrics")

SNAPSHOT_STEM = "metrics"
DURATION_BUCKETS_MS = (5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000, 30000, 60000, 120000, 300000)
TOOL_NAME_LIMIT = 50
OTHER_LABEL = "other"
_MAX_LABEL_CHARS = 64

COUNTER = "counter"
GAUGE = "gauge"
HISTOGRAM = "histogram"

CATALOG: dict[str, tuple[str, frozenset[str]]] = {
    "agent.run.count": (COUNTER, frozenset({"status", "agent_mode"})),
    "agent.run.duration": (HISTOGRAM, frozenset({"status"})),
    "agent.llm.call.count": (COUNTER, frozenset({"model_provider", "status", "scope"})),
    "agent.llm.duration": (HISTOGRAM, frozenset({"model_provider"})),
    "agent.llm.token.count": (COUNTER, frozenset({"model_provider", "token_type", "scope"})),
    "agent.tool.call.count": (COUNTER, frozenset({"tool_name", "status"})),
    "agent.tool.duration": (HISTOGRAM, frozenset({"tool_name"})),
    "agent.request.phase.duration": (HISTOGRAM, frozenset({"phase_name"})),
    "agent.cache.event.count": (COUNTER, frozenset({"cache_name", "result"})),
    "agent.observability.events.accepted": (COUNTER, frozenset()),
    "agent.observability.events.written": (COUNTER, frozenset({"record"})),
    "agent.observability.events.dropped": (COUNTER, frozenset({"reason"})),
    # Fields removed by the whitelist; the record itself is kept.
    "agent.observability.fields.dropped": (COUNTER, frozenset()),
    "agent.observability.events.write_failed": (COUNTER, frozenset()),
    "agent.observability.queue.depth": (GAUGE, frozenset()),
    "agent.observability.queue.peak_depth": (GAUGE, frozenset()),
    "agent.observability.storage.bytes": (GAUGE, frozenset()),
    "agent.observability.storage.usage_ratio": (GAUGE, frozenset()),
    "agent.observability.storage.evicted_days": (COUNTER, frozenset()),
    "agent.observability.runs.incomplete": (COUNTER, frozenset()),
    "agent.observability.runs.recovered": (COUNTER, frozenset()),
    "agent.observability.shutdown.drain_timeout": (COUNTER, frozenset()),
}

# Counted into the warning written to the application log after a snapshot.
_ALERT_METRICS = (
    "agent.observability.events.dropped",
    "agent.observability.events.write_failed",
    "agent.observability.storage.evicted_days",
)

_LabelKey = tuple[tuple[str, str], ...]


@dataclass
class _Histogram:
    count: int = 0
    total: float = 0.0
    minimum: Optional[float] = None
    maximum: Optional[float] = None
    buckets: list[int] = field(default_factory=lambda: [0] * (len(DURATION_BUCKETS_MS) + 1))

    def observe(self, value: float) -> None:
        self.count += 1
        self.total += value
        self.minimum = value if self.minimum is None else min(self.minimum, value)
        self.maximum = value if self.maximum is None else max(self.maximum, value)
        self.buckets[bisect.bisect_left(DURATION_BUCKETS_MS, value)] += 1

    def as_value(self) -> dict[str, Any]:
        bounds = [*DURATION_BUCKETS_MS, None]
        return {
            "count": self.count,
            "sum": round(self.total, 3),
            "min": self.minimum,
            "max": self.maximum,
            "buckets": [{"le": bound, "count": count} for bound, count in zip(bounds, self.buckets) if count],
        }


class MetricRegistry:
    def __init__(self, *, enabled: Callable[[], bool]) -> None:
        self._enabled = enabled
        self._lock = threading.Lock()
        self._counters: dict[tuple[str, _LabelKey], float] = {}
        self._gauges: dict[tuple[str, _LabelKey], float] = {}
        self._histograms: dict[tuple[str, _LabelKey], _Histogram] = {}
        self._tool_names: set[str] = set()
        self._gauge_sources: list[Callable[[], dict[str, float]]] = []

    def add(self, name: str, value: float = 1, **labels: Any) -> None:
        key = self._key(name, COUNTER, labels)
        if key is None or value <= 0:
            return
        with self._lock:
            self._counters[key] = self._counters.get(key, 0) + value

    def set(self, name: str, value: float, **labels: Any) -> None:
        key = self._key(name, GAUGE, labels)
        if key is None:
            return
        with self._lock:
            self._gauges[key] = value

    def observe(self, name: str, value: float, **labels: Any) -> None:
        key = self._key(name, HISTOGRAM, labels)
        if key is None or value < 0:
            return
        with self._lock:
            self._histograms.setdefault(key, _Histogram()).observe(float(value))

    def tool_label(self, tool_name: str) -> str:
        """Keep the first ``TOOL_NAME_LIMIT`` distinct tool names; the rest are ``other``."""
        name = str(tool_name or "").strip() or "unknown_tool"
        with self._lock:
            if name in self._tool_names:
                return name
            if len(self._tool_names) < TOOL_NAME_LIMIT:
                self._tool_names.add(name)
                return name
        return OTHER_LABEL

    def add_gauge_source(self, source: Callable[[], dict[str, float]]) -> None:
        """Register a callback polled at snapshot time for gauge values."""
        with self._lock:
            if source not in self._gauge_sources:
                self._gauge_sources.append(source)

    def remove_gauge_source(self, source: Callable[[], dict[str, float]]) -> None:
        with self._lock:
            if source in self._gauge_sources:
                self._gauge_sources.remove(source)

    def snapshot(self, now_ms: Optional[int] = None) -> list[dict[str, Any]]:
        """Take the delta since the previous snapshot and reset it."""
        timestamp = int(now_ms if now_ms is not None else time.time() * 1000)
        with self._lock:
            sources = list(self._gauge_sources)
        for source in sources:
            try:
                for name, value in source().items():
                    self.set(name, value)
            except Exception:
                logger.debug("Metric gauge source failed", exc_info=True)
        with self._lock:
            counters, self._counters = self._counters, {}
            histograms, self._histograms = self._histograms, {}
            gauges = dict(self._gauges)
        records = []
        for (name, labels), value in sorted(counters.items()):
            records.append(_record(timestamp, name, COUNTER, labels, value))
        for (name, labels), value in sorted(gauges.items()):
            records.append(_record(timestamp, name, GAUGE, labels, value))
        for (name, labels), histogram in sorted(histograms.items()):
            records.append(_record(timestamp, name, HISTOGRAM, labels, histogram.as_value()))
        return records

    def _key(self, name: str, kind: str, labels: dict[str, Any]) -> Optional[tuple[str, _LabelKey]]:
        definition = CATALOG.get(name)
        if definition is None or definition[0] != kind:
            return None
        if not self._is_enabled():
            return None
        allowed = definition[1]
        label_key = tuple(
            sorted(
                (key, str(value)[:_MAX_LABEL_CHARS])
                for key, value in labels.items()
                if key in allowed and value not in (None, "")
            )
        )
        return name, label_key

    def _is_enabled(self) -> bool:
        try:
            return bool(self._enabled())
        except Exception:
            return False


def _record(timestamp: int, name: str, kind: str, labels: _LabelKey, value: Any) -> dict[str, Any]:
    return {
        "schema_version": 3,
        "record": "metric",
        "ts_ms": timestamp,
        "name": name,
        "type": kind,
        "labels": dict(labels),
        "value": value,
    }


def write_snapshot(system_dir: Path, records: list[dict[str, Any]], *, instance_id: str) -> None:
    """Append one snapshot to the UTC-day metrics file; logs drop/fail alerts.

    Several processes share the file, so lines carry the writing process and
    appends are serialised by a file lock.
    """
    if not records:
        return
    from integration.observability.facts.store import utc_day
    from integration.observability.local_storage import local_file_lock

    system_dir.mkdir(parents=True, exist_ok=True)
    path = system_dir / "{}-{}.jsonl".format(SNAPSHOT_STEM, utc_day(records[0]["ts_ms"]))
    text = "".join(
        json.dumps({**record, "instance_id": instance_id}, ensure_ascii=True, separators=(",", ":")) + "\n"
        for record in records
    )
    with local_file_lock(system_dir / ".metrics.lock"):
        with path.open("a", encoding="utf-8") as stream:
            stream.write(text)
    alerts = {}
    for record in records:
        if record["name"] in _ALERT_METRICS:
            alerts[record["name"]] = alerts.get(record["name"], 0) + record["value"]
    if alerts:
        logger.warning("Local observability lost or evicted data in the last interval: %s", alerts)


METRICS = MetricRegistry(enabled=lambda: current_config().enabled)
