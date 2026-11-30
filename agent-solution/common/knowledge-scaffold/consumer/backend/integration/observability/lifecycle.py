# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Single lifecycle for local observability: start, refresh, shutdown.

The backend, the process that executes runs (the standalone MCP service
forwards chat runs to it), calls ``start_observability`` at startup and
``shutdown_observability`` at exit. Start opens fact recording and one maintenance thread that, on a
one-second tick:

- picks up configuration saved by any process (``reload_if_changed``);
- publishes this process's live runs as a lease (see ``facts/leases.py``);
- once, ``RECOVERY_DELAY_S`` after start, backfills summaries of runs a
  crashed process left unfinished, skipping runs leased by live processes;
- enforces retention and capacity every ``STORAGE_CHECK_INTERVAL_S`` and
  after each configuration change;
- writes a metric snapshot every ``metrics_snapshot_interval_s``.

Every step swallows its own failures so observability can never fail the app.
"""

from __future__ import annotations

import os
from pathlib import Path
import threading
import time
from typing import Callable, Optional
import uuid

from integration.observability.config import (
    ObservabilityConfig,
    add_config_listener,
    current_config,
    reload_if_changed,
)
from integration.observability.facts.leases import (
    LEASE_HEARTBEAT_S,
    publish_lease,
    runs_leased_elsewhere,
    withdraw_lease,
)
from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.recovery import recover_interrupted_runs
from integration.observability.facts.runtime import (
    current_fact_recorder,
    open_fact_recording,
    shutdown_fact_recorder,
)
from integration.observability.facts.store import RUNS_LAYOUT, utc_day
from integration.observability.local_storage import IndexedPartitionStore, local_file_lock
from integration.observability.metrics import METRICS, write_snapshot
from integration.observability.paths import all_workspace_log_dirs, system_dir
from integration.observability.storage import StorageUsage, maintain, measure
from utils.logging import get_logger

logger = get_logger("observability.lifecycle")

TICK_S = 1.0
STORAGE_CHECK_INTERVAL_S = 600
STORAGE_USAGE_MAX_AGE_S = 60
# Longer than the lease TTL, so a crashed process's lease is stale by the
# time recovery runs while every live process has refreshed its own.
RECOVERY_DELAY_S = 20

_lock = threading.Lock()
_maintenance: Optional["_MaintenanceLoop"] = None
_usage_cache: Optional[tuple[float, StorageUsage]] = None


def _observability_dirs() -> list[Path]:
    return [*all_workspace_log_dirs().values(), system_dir()]


def _lease_dir() -> Path:
    return system_dir() / "live-runs"


def storage_usage() -> StorageUsage:
    """Total observability storage; the size is re-measured at most once a minute.

    The ratio always uses the current limit, so a saved limit shows at once.
    """
    global _usage_cache
    max_bytes = current_config().max_storage_bytes
    with _lock:
        cached = _usage_cache
    if cached is not None and time.monotonic() - cached[0] < STORAGE_USAGE_MAX_AGE_S:
        return StorageUsage(used_bytes=cached[1].used_bytes, max_bytes=max_bytes)
    try:
        usage = measure(_observability_dirs(), max_bytes)
    except Exception:
        # The status endpoints show the last known size rather than failing.
        logger.debug("Failed to measure observability storage", exc_info=True)
        return StorageUsage(used_bytes=cached[1].used_bytes if cached else 0, max_bytes=max_bytes)
    with _lock:
        _usage_cache = (time.monotonic(), usage)
    return usage


def run_storage_maintenance() -> None:
    global _usage_cache
    config = current_config()
    result = maintain(
        _observability_dirs(),
        retention_days=config.retention_days,
        max_bytes=config.max_storage_bytes,
    )
    with _lock:
        _usage_cache = (time.monotonic(), result.usage)
    recorder = current_fact_recorder()
    if recorder is not None:
        recorder.writer.pause_details(result.details_paused)
    METRICS.set("agent.observability.storage.bytes", result.usage.used_bytes)
    METRICS.set("agent.observability.storage.usage_ratio", result.usage.usage_ratio)
    if result.evicted_days:
        METRICS.add("agent.observability.storage.evicted_days", result.evicted_days)
        logger.warning(
            "Observability storage over %d bytes: evicted %d oldest days",
            result.usage.max_bytes,
            result.evicted_days,
        )


def recover_crashed_runs(recorder: FactRecorder, instance_id: str) -> int:
    """Backfill ``Interrupted`` summaries; serialised across processes."""
    now_ms = int(time.time() * 1000)
    live = runs_leased_elsewhere(_lease_dir(), instance_id, now_ms=now_ms) | recorder.live_run_ids()
    system_dir().mkdir(parents=True, exist_ok=True)
    with local_file_lock(system_dir() / ".recovery.lock"):
        recovered = recover_interrupted_runs(
            log_dirs=list(all_workspace_log_dirs().values()),
            started_before_ms=recorder.created_ms,
            now_ms=now_ms,
            write_summary=lambda log_dir, summary: IndexedPartitionStore(log_dir, layout=RUNS_LAYOUT).append(summary),
            live_run_ids=live,
        )
    if recovered:
        METRICS.add("agent.observability.runs.recovered", recovered)
        logger.warning("Backfilled %d interrupted run summaries", recovered)
    return recovered


def write_metric_snapshot(instance_id: str) -> None:
    if not current_config().enabled:
        return
    write_snapshot(system_dir(), METRICS.snapshot(), instance_id=instance_id)


class _MaintenanceLoop:
    def __init__(self, recorder: FactRecorder) -> None:
        self.instance_id = "{}-{}".format(os.getpid(), uuid.uuid4().hex[:12])
        self._recorder = recorder
        self._stop = threading.Event()
        self._storage_due = threading.Event()
        self._storage_due.set()
        self._thread = threading.Thread(target=self._run, name="agentic-observability-maintenance", daemon=True)
        # Recovery may wait on another process's recovery and scans two days
        # of details; it runs apart so the lease heartbeat never stalls.
        self._recovery = threading.Thread(
            target=lambda: _safe("crash recovery", lambda: recover_crashed_runs(recorder, self.instance_id)),
            name="agentic-observability-recovery",
            daemon=True,
        )

    def start(self) -> None:
        self._thread.start()

    def request_storage_check(self) -> None:
        """Run storage maintenance on the next tick."""
        self._storage_due.set()

    def stop(self, timeout: float) -> None:
        self._stop.set()
        self._thread.join(max(0.0, timeout))

    def _run(self) -> None:
        started = time.monotonic()
        next_storage = started
        next_snapshot = started + _snapshot_interval()
        next_heartbeat = started
        published: Optional[frozenset[str]] = None
        recovered = False
        day = utc_day(int(time.time() * 1000))
        while not self._stop.is_set():
            now = time.monotonic()
            today = utc_day(int(time.time() * 1000))
            if today != day:
                # A new UTC day lifts a detail pause and moves the retention cutoff.
                day = today
                self._storage_due.set()
            _safe("config refresh", reload_if_changed)
            live = self._recorder.live_run_ids()
            if live != published or now >= next_heartbeat:
                _safe("lease", lambda: publish_lease(
                    _lease_dir(), self.instance_id, live, now_ms=int(time.time() * 1000)
                ))
                # A failed publish (e.g. a full disk) is retried at the next
                # heartbeat or change, not on every tick.
                published, next_heartbeat = live, now + LEASE_HEARTBEAT_S
            if not recovered and now - started >= RECOVERY_DELAY_S:
                recovered = True
                _safe("crash recovery", self._recovery.start)
            if self._storage_due.is_set() or now >= next_storage:
                self._storage_due.clear()
                next_storage = now + STORAGE_CHECK_INTERVAL_S
                _safe("storage maintenance", run_storage_maintenance)
            if now >= next_snapshot:
                next_snapshot = now + _snapshot_interval()
                _safe("metric snapshot", lambda: write_metric_snapshot(self.instance_id))
            self._stop.wait(TICK_S)
        _safe("final metric snapshot", lambda: write_metric_snapshot(self.instance_id))
        _safe("lease withdrawal", lambda: withdraw_lease(_lease_dir(), self.instance_id))


def _snapshot_interval() -> float:
    try:
        return float(current_config().metrics_snapshot_interval_s)
    except Exception:
        return 60.0


def start_observability() -> None:
    global _maintenance
    with _lock:
        if _maintenance is not None:
            return
    try:
        recorder = open_fact_recording()
        add_config_listener(refresh_observability)
        METRICS.add_gauge_source(recorder.writer.queue_gauges)
        loop = _MaintenanceLoop(recorder)
    except Exception:
        logger.warning("Local observability failed to start; runs are not recorded", exc_info=True)
        return
    with _lock:
        if _maintenance is not None:
            return
        _maintenance = loop
    if not _safe("maintenance start", loop.start):
        with _lock:
            if _maintenance is loop:
                _maintenance = None


def refresh_observability(config: ObservabilityConfig) -> None:
    """Hot refresh after a configuration change.

    ``enabled`` takes effect for runs started from now on; runs in flight
    finish their records. Retention and capacity are applied right away.
    """
    del config
    with _lock:
        loop = _maintenance
    if loop is not None:
        loop.request_storage_check()
    else:
        _safe("storage maintenance", run_storage_maintenance)


def shutdown_observability(timeout: float = 5.0) -> bool:
    global _maintenance
    deadline = time.monotonic() + max(0.0, timeout)
    with _lock:
        loop, _maintenance = _maintenance, None
    recorder = current_fact_recorder()
    if recorder is not None:
        METRICS.remove_gauge_source(recorder.writer.queue_gauges)
    flushed = shutdown_fact_recorder(timeout=max(0.0, deadline - time.monotonic()))
    if loop is not None:
        loop.stop(max(0.0, deadline - time.monotonic()))
    return flushed


_STEP_WARNING_INTERVAL_S = 60.0
_step_warned_at: dict[str, float] = {}


def _safe(name: str, step: Callable[[], object]) -> bool:
    try:
        step()
        return True
    except Exception:
        # A full or read-only disk fails the same step every few seconds.
        now = time.monotonic()
        if now - _step_warned_at.get(name, float("-inf")) >= _STEP_WARNING_INTERVAL_S:
            _step_warned_at[name] = now
            logger.warning("Observability %s failed; repeats within a minute are logged at debug level", name,
                           exc_info=True)
        else:
            logger.debug("Observability %s failed", name, exc_info=True)
        return False
