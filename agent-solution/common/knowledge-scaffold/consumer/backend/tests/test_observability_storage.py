# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Retention, capacity watermarks and metric snapshots of local observability."""

from __future__ import annotations

from contextlib import contextmanager
from datetime import date
import json
import threading
import time

from integration.observability import local_storage
from integration.observability.facts.store import EVENTS_LAYOUT, RUNS_LAYOUT, iter_records
from integration.observability.facts.writer import FactWriter, wait_until_idle
from integration.observability.metrics import OTHER_LABEL, TOOL_NAME_LIMIT, MetricRegistry, write_snapshot
from integration.observability.storage import maintain, measure

TODAY = date(2025, 10, 20)


def _day_file(directory, name, size):
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / name
    path.write_bytes(b"x" * size)
    return path


def test_retention_deletes_whole_days_and_never_touches_other_files(tmp_path):
    workspace = tmp_path / "ws"
    old = [
        _day_file(workspace, "runs-2025-09-20.jsonl", 10),
        _day_file(workspace, "runs-2025-09-20.jsonl.idx", 10),
        _day_file(workspace, "events-2025-09-20.jsonl.1", 10),
        _day_file(workspace, "otel_trace-2025-09-20.log", 10),
        _day_file(tmp_path / "_system", "metrics-2025-09-20.jsonl", 10),
    ]
    kept = [
        _day_file(workspace, "runs-2025-10-01.jsonl", 10),
        _day_file(workspace, "rollup-2025-10-01.json", 10),
        _day_file(workspace, "workspace.json", 10),
        _day_file(workspace, "notes-2025-09-20.txt", 10),
    ]

    result = maintain([workspace, tmp_path / "_system"], retention_days=30, max_bytes=10_000, today=TODAY)

    assert result.retention_deleted_days == 1
    assert not any(path.exists() for path in old)
    assert all(path.exists() for path in kept)


def test_capacity_evicts_oldest_days_to_the_low_watermark_and_spares_today(tmp_path):
    workspace = tmp_path / "ws"
    for day in ("2025-10-17", "2025-10-18", "2025-10-19"):
        _day_file(workspace, "events-{}.jsonl".format(day), 300)
    today_file = _day_file(workspace, "events-2025-10-20.jsonl", 100)

    result = maintain([workspace], retention_days=30, max_bytes=1000, today=TODAY)

    # 1000 bytes reach the 90% mark; dropping the oldest day leaves 700 (< 80%).
    assert result.evicted_days == 1
    assert sorted(path.name for path in workspace.iterdir()) == [
        "events-2025-10-18.jsonl",
        "events-2025-10-19.jsonl",
        "events-2025-10-20.jsonl",
    ]
    assert today_file.exists()
    assert (result.usage.used_bytes, result.details_paused) == (700, False)
    assert measure([workspace], 1000).usage_ratio == 0.7


def test_details_pause_when_today_alone_exceeds_the_limit(tmp_path):
    workspace = tmp_path / "ws"
    _day_file(workspace, "events-2025-10-20.jsonl", 1200)

    result = maintain([workspace], retention_days=30, max_bytes=1000, today=TODAY)

    assert result.details_paused is True
    assert result.evicted_days == 0


def test_paused_writer_drops_details_but_keeps_summaries(tmp_path):
    writer = FactWriter(detail_capacity=10, summary_capacity=10)
    writer.pause_details(True)
    record = {"schema_version": 3, "run_id": "run-a", "end_ms": 1760054400000}

    assert writer.submit(tmp_path, record, summary=False) is False
    assert writer.submit(tmp_path, record, summary=True) is True
    writer.pause_details(False)
    assert writer.submit(tmp_path, record, summary=False) is True
    assert wait_until_idle(writer)
    writer.close()


def test_waiting_on_one_lock_file_does_not_block_another(tmp_path):
    held, release = threading.Event(), threading.Event()

    def hold_recovery_lock():
        with local_storage.local_file_lock(tmp_path / ".recovery.lock"):
            held.set()
            release.wait(5)

    holder = threading.Thread(target=hold_recovery_lock)
    holder.start()
    assert held.wait(5)
    started = time.monotonic()
    try:
        local_storage.IndexedPartitionStore(tmp_path, layout=EVENTS_LAYOUT).append(
            {"schema_version": 3, "run_id": "run-a", "end_ms": 1760054400000}
        )
        elapsed = time.monotonic() - started
    finally:
        release.set()
        holder.join(5)

    assert elapsed < 1.0


def test_append_many_takes_the_file_lock_once(tmp_path, monkeypatch):
    lock_entries = 0

    @contextmanager
    def counting_lock(_path):
        nonlocal lock_entries
        lock_entries += 1
        yield

    monkeypatch.setattr(local_storage, "local_file_lock", counting_lock)
    store = local_storage.IndexedPartitionStore(tmp_path, layout=EVENTS_LAYOUT)
    records = [{"schema_version": 3, "run_id": "run-{}".format(index), "end_ms": 1760054400000} for index in range(3)]

    store.append_many(records)

    assert lock_entries == 1
    [data_path] = list(tmp_path.glob("events-*.jsonl"))
    assert [json.loads(line) for line in data_path.read_text(encoding="utf-8").splitlines()] == records
    assert len(local_storage.read_or_rebuild_index(data_path, EVENTS_LAYOUT)) == 3


def test_metrics_keep_only_catalog_labels_and_report_deltas():
    registry = MetricRegistry(enabled=lambda: True)
    registry.add("agent.run.count", status="success", agent_mode="quick", run_id="run-secret", user_id="user-a")
    registry.add("agent.run.count", status="success", agent_mode="quick")
    registry.add("agent.unknown.metric")
    registry.observe("agent.run.duration", 1200, status="success")
    registry.set("agent.observability.queue.depth", 3)

    first = {record["name"]: record for record in registry.snapshot(now_ms=1760054400000)}
    second = {record["name"]: record for record in registry.snapshot(now_ms=1760054460000)}

    assert first["agent.run.count"]["labels"] == {"agent_mode": "quick", "status": "success"}
    assert first["agent.run.count"]["value"] == 2
    assert first["agent.run.duration"]["value"]["count"] == 1
    assert "agent.unknown.metric" not in first
    assert set(second) == {"agent.observability.queue.depth"}


def test_metrics_cap_tool_names_and_stay_silent_while_disabled():
    registry = MetricRegistry(enabled=lambda: True)
    labels = [registry.tool_label("tool_{}".format(index)) for index in range(TOOL_NAME_LIMIT + 2)]
    disabled = MetricRegistry(enabled=lambda: False)
    disabled.add("agent.run.count", status="success")

    assert labels[:TOOL_NAME_LIMIT] == ["tool_{}".format(index) for index in range(TOOL_NAME_LIMIT)]
    assert labels[TOOL_NAME_LIMIT:] == [OTHER_LABEL, OTHER_LABEL]
    assert registry.tool_label("tool_0") == "tool_0"
    assert disabled.snapshot() == []


def test_metric_snapshots_land_in_the_utc_day_file(tmp_path):
    registry = MetricRegistry(enabled=lambda: True)
    registry.add("agent.observability.events.dropped", 2, reason="queue_full")

    write_snapshot(tmp_path, registry.snapshot(now_ms=1760054400000), instance_id="process-a")

    [line] = (tmp_path / "metrics-2025-10-10.jsonl").read_text(encoding="utf-8").splitlines()
    assert (json.loads(line)["labels"], json.loads(line)["instance_id"]) == ({"reason": "queue_full"}, "process-a")


def test_a_torn_tail_line_does_not_swallow_the_next_record(tmp_path):
    store = local_storage.IndexedPartitionStore(tmp_path, layout=RUNS_LAYOUT)
    store.append({"schema_version": 3, "run_id": "a", "end_ms": 1760054400000})
    [data_path] = list(tmp_path.glob("runs-*.jsonl"))
    with data_path.open("ab") as stream:
        stream.write(b'{"schema_version": 3, "run_id": "torn"')  # a crash mid-write
    store.append({"schema_version": 3, "run_id": "b", "end_ms": 1760054400000})

    assert [record["run_id"] for record in iter_records([data_path])] == ["a", "b"]
    indexed = local_storage.read_or_rebuild_index(data_path, RUNS_LAYOUT)
    assert [entry.get("run_id") for entry in indexed if entry["valid"]] == ["a", "b"]


def test_writing_never_recreates_a_deleted_directory(tmp_path):
    workspace_dir = tmp_path / "workspace-deleted"
    log_dir = workspace_dir / "runtime" / "observability"
    writer = FactWriter(detail_capacity=10, summary_capacity=10)

    assert writer.submit(log_dir, {"schema_version": 3, "run_id": "r", "end_ms": 1760054400000}, summary=True)
    assert wait_until_idle(writer)
    writer.close()

    assert not workspace_dir.exists()


def test_fact_writer_close_reports_timeout_and_still_drains():
    release_write = threading.Event()
    writer = FactWriter(detail_capacity=10, summary_capacity=10)
    writer.submit_task(lambda: release_write.wait(timeout=1))
    try:
        assert writer.close(timeout=0.01) is False
        release_write.set()
        assert writer.close(timeout=1) is True
    finally:
        release_write.set()


def test_the_writer_never_recreates_files_under_a_workspace_being_deleted(tmp_path):
    alive = {"value": True}
    writer = FactWriter(detail_capacity=10, summary_capacity=10, target_exists=lambda _path: alive["value"])
    alive["value"] = False
    writer.submit(tmp_path, {"schema_version": 3, "run_id": "run-a", "end_ms": 1760054400000}, summary=False)
    assert wait_until_idle(writer)
    writer.close()

    assert list(tmp_path.iterdir()) == []


def test_details_pause_at_the_high_watermark_to_keep_room_for_summaries(tmp_path):
    today = date(2025, 10, 10)
    (tmp_path / "events-2025-10-10.jsonl").write_bytes(b"x" * 920)

    result = maintain([tmp_path], retention_days=30, max_bytes=1000, today=today)

    assert result.details_paused is True


def test_a_corrupt_byte_costs_its_line_not_the_day(tmp_path):
    good = {"schema_version": 3, "record": "run", "run_id": "run-good", "end_ms": 1760054400000}
    path = tmp_path / "runs-2025-10-10.jsonl"
    damaged = b'{"schema_version": 3, "record": "run", "run_id": "run-\xffbad", "end_ms": 1760054400000}\n'
    path.write_bytes(b"\xff\xfe broken\n" + damaged + (json.dumps(good) + "\n").encode("utf-8"))

    assert [record["run_id"] for record in iter_records([path])] == ["run-good"]


def test_eviction_takes_old_details_before_old_summaries(tmp_path):
    today = date(2025, 10, 10)
    (tmp_path / "events-2025-10-08.jsonl").write_bytes(b"x" * 500)
    (tmp_path / "runs-2025-10-08.jsonl").write_bytes(b"x" * 50)
    (tmp_path / "events-2025-10-10.jsonl").write_bytes(b"x" * 400)

    result = maintain([tmp_path], retention_days=30, max_bytes=1000, today=today)

    assert sorted(path.name for path in tmp_path.iterdir()) == ["events-2025-10-10.jsonl", "runs-2025-10-08.jsonl"]
    assert result.usage.used_bytes == 450


def test_an_unreadable_directory_does_not_stop_maintenance_elsewhere(tmp_path, monkeypatch):
    from pathlib import Path

    broken, healthy = tmp_path / "broken", tmp_path / "healthy"
    broken.mkdir()
    _day_file(healthy, "events-2025-09-01.jsonl", 10)
    original_iterdir = Path.iterdir

    def iterdir(self):
        if self == broken:
            raise PermissionError(13, "Permission denied")
        return original_iterdir(self)

    monkeypatch.setattr(Path, "iterdir", iterdir)

    result = maintain([broken, healthy], retention_days=7, max_bytes=1000, today=TODAY)

    assert result.retention_deleted_days == 1
    assert not (healthy / "events-2025-09-01.jsonl").exists()
    assert measure([broken, healthy], 1000).used_bytes == 0
