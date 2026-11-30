# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Bounded background writer for v3 fact records.

Callers never block on disk I/O: ``submit`` only enqueues. Detail lines and
run summaries use separate capacity, so a burst of detail events can fill
its lane while summaries still have room -- a summary is never dropped just
because details were. When storage maintenance pauses details (the current
day alone exceeds the storage limit), only summaries are written until the
pause is lifted. Write failures are counted, never raised.
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
import os
from pathlib import Path
import threading
import time
from typing import Any, Callable, Optional

from integration.observability.facts.store import EVENTS_LAYOUT, RUNS_LAYOUT
from integration.observability.local_storage import IndexedPartitionStore, PartitionLayout
from integration.observability.metrics import METRICS
from utils.logging import get_logger

logger = get_logger("observability.facts.writer")

_BATCH_SIZE = 512
_FAILURE_WARNING_INTERVAL_S = 60.0
# Bounds the runs remembered as having lost detail lines to a failed write.
_MAX_LOSSY_RUNS = 10_000


@dataclass(frozen=True)
class _Item:
    log_dir: Path
    layout: PartitionLayout
    record: dict[str, Any]


class FactWriter:
    def __init__(
        self,
        *,
        detail_capacity: int,
        summary_capacity: int,
        target_exists: Optional[Callable[[Path], bool]] = None,
    ) -> None:
        # Checked before each write: a directory whose owner is being deleted
        # must not get files recreated in it under the deletion.
        self._target_exists = target_exists
        self._details_paused = False
        self._capacity = {False: max(1, int(detail_capacity)), True: max(1, int(summary_capacity))}
        self._pending = {False: 0, True: 0}
        self._items: deque[object] = deque()
        self._condition = threading.Condition()
        self._closed = False
        self._stores: dict[tuple[str, str], IndexedPartitionStore] = {}
        self._peak_depth = 0
        # Writer thread only: runs whose detail lines failed to reach disk, and
        # when a failing directory was last reported.
        self._lossy_runs: set[str] = set()
        self._failure_warned_at: dict[str, float] = {}
        self._worker = threading.Thread(target=self._run, name="agentic-observability-facts", daemon=True)
        self._worker.start()

    def submit(self, log_dir: Path, record: dict[str, Any], *, summary: bool) -> bool:
        layout = RUNS_LAYOUT if summary else EVENTS_LAYOUT
        with self._condition:
            paused = self._details_paused and not summary
            if self._closed or paused or self._pending[summary] >= self._capacity[summary]:
                reason = "closed" if self._closed else ("storage_full" if paused else "queue_full")
                METRICS.add("agent.observability.events.dropped", reason=reason)
                return False
            self._pending[summary] += 1
            self._items.append(_Item(log_dir=Path(log_dir), layout=layout, record=record))
            self._peak_depth = max(self._peak_depth, len(self._items))
            self._condition.notify()
        METRICS.add("agent.observability.events.accepted")
        return True

    def pause_details(self, paused: bool) -> None:
        """Storage maintenance: stop (or resume) writing detail lines."""
        with self._condition:
            if self._details_paused != paused:
                logger.warning("Observability detail writing %s", "paused: storage full" if paused else "resumed")
            self._details_paused = paused

    def submit_task(self, task: Callable[[], None]) -> bool:
        """Run ``task`` on the writer thread, ordered with queued records."""
        with self._condition:
            if self._closed:
                return False
            self._items.append(task)
            self._condition.notify()
        return True

    def queue_gauges(self) -> dict[str, float]:
        with self._condition:
            return {
                "agent.observability.queue.depth": len(self._items),
                "agent.observability.queue.peak_depth": self._peak_depth,
            }

    def close(self, timeout: float = 5.0) -> bool:
        """Stop accepting work and wait for queued records to reach disk."""
        with self._condition:
            self._closed = True
            self._condition.notify_all()
        if threading.current_thread() is not self._worker:
            self._worker.join(max(0.0, float(timeout)))
        return not self._worker.is_alive()

    def _run(self) -> None:
        while True:
            with self._condition:
                while not self._items and not self._closed:
                    self._condition.wait()
                if not self._items:
                    return
                batch = [self._items.popleft() for _ in range(min(_BATCH_SIZE, len(self._items)))]
            self._process(batch)

    def _process(self, batch: list[object]) -> None:
        grouped: dict[tuple[str, str], list[_Item]] = {}
        for item in batch:
            if isinstance(item, _Item):
                grouped.setdefault((os.fspath(item.log_dir), item.layout.stem), []).append(item)
                continue
            self._flush(grouped)
            grouped = {}
            try:
                item()
            except Exception:
                logger.warning("Observability fact writer task failed", exc_info=True)
        self._flush(grouped)

    def _flush(self, grouped: dict[tuple[str, str], list[_Item]]) -> None:
        # A run's detail lines are queued before its summary; writing every
        # detail group first lets a failed detail write mark that summary incomplete.
        for key in sorted(grouped, key=lambda group: group[1] == RUNS_LAYOUT.stem):
            items = grouped[key]
            is_summary = key[1] == RUNS_LAYOUT.stem
            written = 0
            try:
                if self._target_exists is not None and not self._target_exists(Path(key[0])):
                    raise FileNotFoundError(key[0])
                records = [self._summary_record(item.record) if is_summary else item.record for item in items]
                self._store(key, items[0]).append_many(records)
                written = len(items)
            except FileNotFoundError:
                # The workspace was deleted while its facts were queued.
                self._stores.pop(key, None)
                METRICS.add("agent.observability.events.dropped", len(items), reason="target_missing")
            except Exception:
                self._report_write_failure(key[0])
                METRICS.add("agent.observability.events.write_failed", len(items))
                if not is_summary and len(self._lossy_runs) < _MAX_LOSSY_RUNS:
                    self._lossy_runs.update(str(item.record.get("run_id")) for item in items)
            with self._condition:
                for item in items:
                    self._pending[item.layout is RUNS_LAYOUT] -= 1
            if written:
                record_kind = "run" if key[1] == RUNS_LAYOUT.stem else "event"
                METRICS.add("agent.observability.events.written", written, record=record_kind)

    def _summary_record(self, record: dict[str, Any]) -> dict[str, Any]:
        """A summary whose run lost detail lines on disk says it is incomplete."""
        run_id = str(record.get("run_id"))
        if run_id not in self._lossy_runs:
            return record
        self._lossy_runs.discard(run_id)
        if record.get("complete", True):
            METRICS.add("agent.observability.runs.incomplete")
        return {**record, "complete": False}

    def _report_write_failure(self, directory: str) -> None:
        # A full or read-only disk fails every batch: one warning per directory a minute.
        now = time.monotonic()
        if now - self._failure_warned_at.get(directory, float("-inf")) < _FAILURE_WARNING_INTERVAL_S:
            logger.debug("Failed to write observability facts to %s", directory, exc_info=True)
            return
        self._failure_warned_at[directory] = now
        logger.warning(
            "Failed to write observability facts to %s; repeats within a minute are logged at debug level",
            directory,
            exc_info=True,
        )

    def _store(self, key: tuple[str, str], item: _Item) -> IndexedPartitionStore:
        store = self._stores.get(key)
        if store is None:
            store = IndexedPartitionStore(item.log_dir, layout=item.layout)
            self._stores[key] = store
        return store


def wait_until_idle(writer: FactWriter, timeout: float = 5.0) -> bool:
    """Block until everything submitted so far is processed (used by tests)."""
    done = threading.Event()
    writer.submit_task(done.set)
    deadline = time.monotonic() + max(0.0, timeout)
    return done.wait(max(0.0, deadline - time.monotonic()))
