# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Observability lifecycle: storage maintenance, leases and configuration refresh."""

from __future__ import annotations

import json
import threading
import time

import pytest

from integration.observability import config as config_module
from integration.observability import lifecycle
from integration.observability.facts import runtime as facts_runtime
from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.writer import FactWriter


@pytest.fixture
def fresh_observability(tmp_path, monkeypatch):
    monkeypatch.setenv("PROJECT_ROOT", str(tmp_path / ".onto-runtime"))
    monkeypatch.setattr(config_module, "_current", None)
    monkeypatch.setattr(config_module, "_listeners", [])
    recorder = FactRecorder(writer=FactWriter(detail_capacity=10, summary_capacity=10), log_dir_for=lambda _ws: None)
    monkeypatch.setattr(facts_runtime, "_recorder", recorder)
    monkeypatch.setattr(facts_runtime, "_closed", False)
    monkeypatch.setattr(lifecycle, "_maintenance", None)
    monkeypatch.setattr(lifecycle, "_usage_cache", None)
    monkeypatch.setattr(lifecycle, "_observability_dirs", lambda: [tmp_path / "facts"])
    yield recorder
    lifecycle.shutdown_observability(timeout=2.0)


def test_storage_maintenance_pauses_details_when_today_is_full(fresh_observability, tmp_path):
    from integration.observability.facts.store import utc_day

    today = utc_day(int(time.time() * 1000))
    (tmp_path / "facts").mkdir()
    (tmp_path / "facts" / "events-{}.jsonl".format(today)).write_bytes(b"x" * 2048)
    config_module.save_config({"max_storage_bytes": 1024})

    lifecycle.run_storage_maintenance()

    assert fresh_observability.writer.submit(tmp_path, {"end_ms": 1}, summary=False) is False
    assert fresh_observability.writer.submit(tmp_path, {"end_ms": 1}, summary=True) is True


def test_storage_usage_ratio_follows_a_newly_saved_limit(fresh_observability, tmp_path):
    from integration.observability.facts.store import utc_day

    del fresh_observability
    (tmp_path / "facts").mkdir()
    today = utc_day(int(time.time() * 1000))
    (tmp_path / "facts" / "events-{}.jsonl".format(today)).write_bytes(b"x" * 1000)
    config_module.save_config({"max_storage_bytes": 4000})
    assert lifecycle.storage_usage().usage_ratio == 0.25

    config_module.save_config({"max_storage_bytes": 2000})

    assert lifecycle.storage_usage().as_dict() == {"used_bytes": 1000, "max_bytes": 2000, "usage_ratio": 0.5}


@pytest.mark.usefixtures("fresh_observability")
def test_start_refresh_and_shutdown_are_idempotent():
    lifecycle.start_observability()
    lifecycle.start_observability()
    config_module.save_config({"retention_days": 5})

    assert lifecycle.shutdown_observability(timeout=2.0) is True
    assert lifecycle.shutdown_observability(timeout=2.0) is True
    assert facts_runtime.current_fact_recorder() is None


def test_maintenance_publishes_leases_and_follows_saves_from_other_processes(
    fresh_observability, tmp_path, monkeypatch
):
    lease_dir = tmp_path / "leases"
    monkeypatch.setattr(lifecycle, "_lease_dir", lambda: lease_dir)
    monkeypatch.setattr(lifecycle, "TICK_S", 0.05)
    lifecycle.start_observability()
    loop = lifecycle._maintenance  # pylint: disable=protected-access
    monkeypatch.setattr(fresh_observability, "live_run_ids", lambda: frozenset({"run-live"}))
    config_path = tmp_path / ".onto-runtime" / "runtime" / "observability" / "config.json"
    config_path.parent.mkdir(parents=True, exist_ok=True)
    config_path.write_text(json.dumps({"enabled": False}), encoding="utf-8")  # saved by another process

    deadline = time.monotonic() + 5
    lease = lease_dir / "{}.json".format(loop.instance_id)
    while time.monotonic() < deadline:
        leased = lease.exists() and "run-live" in lease.read_text(encoding="utf-8")
        if leased and not config_module.current_config().enabled:
            break
        time.sleep(0.05)

    assert config_module.current_config().enabled is False
    assert json.loads(lease.read_text(encoding="utf-8"))["run_ids"] == ["run-live"]
    assert lifecycle.shutdown_observability(timeout=2.0) is True
    assert not lease.exists()


@pytest.mark.usefixtures("fresh_observability")
def test_a_maintenance_thread_that_cannot_start_leaves_observability_off(monkeypatch):
    def cannot_start(_loop):
        raise RuntimeError("synthetic: no thread available")

    monkeypatch.setattr(lifecycle._MaintenanceLoop, "start", cannot_start)  # pylint: disable=protected-access

    lifecycle.start_observability()

    assert lifecycle._maintenance is None  # pylint: disable=protected-access


def test_lease_heartbeat_continues_while_crash_recovery_waits(fresh_observability, tmp_path, monkeypatch):
    lease_dir = tmp_path / "leases"
    recovering, release = threading.Event(), threading.Event()

    def slow_recovery(_recorder, _instance_id):
        recovering.set()
        release.wait(5)
        return 0

    monkeypatch.setattr(lifecycle, "_lease_dir", lambda: lease_dir)
    monkeypatch.setattr(lifecycle, "TICK_S", 0.05)
    monkeypatch.setattr(lifecycle, "RECOVERY_DELAY_S", 0.0)
    monkeypatch.setattr(lifecycle, "recover_crashed_runs", slow_recovery)
    live = {"ids": frozenset()}
    monkeypatch.setattr(fresh_observability, "live_run_ids", lambda: live["ids"])
    lifecycle.start_observability()
    lease = lease_dir / "{}.json".format(lifecycle._maintenance.instance_id)  # pylint: disable=protected-access
    try:
        assert recovering.wait(5)
        live["ids"] = frozenset({"run-during-recovery"})
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            if lease.exists() and "run-during-recovery" in lease.read_text(encoding="utf-8"):
                break
            time.sleep(0.05)
        published_during_recovery = "run-during-recovery" in lease.read_text(encoding="utf-8")
    finally:
        release.set()

    assert published_during_recovery
