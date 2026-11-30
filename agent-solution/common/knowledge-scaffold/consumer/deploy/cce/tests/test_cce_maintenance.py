# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Maintenance safety tests use only synthetic data in pytest temporary roots."""
import json
from pathlib import Path
import sqlite3
import subprocess
import sys

import pytest


SCRIPT = Path(__file__).resolve().parents[1] / "maintenance.py"


def invoke(tmp_path, action, *, operation="operation-1", component="runtime", extra=(), success=True):
    result = subprocess.run(
        [sys.executable, str(SCRIPT), "--action", action, "--component", component,
         "--operation-id", operation, "--data-root", str(tmp_path / "data"),
         *extra],
        capture_output=True, text=True, check=False,
    )
    payload = json.loads(result.stdout)
    assert payload["status"] == ("succeeded" if success else "failed"), payload
    assert (result.returncode == 0) == success
    return payload


@pytest.mark.parametrize("component", ["runtime", "auth"])
def test_initialize_preserves_data_across_reinstallation(tmp_path, component):
    result = invoke(tmp_path, "initialize", component=component)
    assert result["filesystemChecks"]["sqliteWal"] is True
    root = tmp_path / "data"
    config = root / "config.json"
    config.write_text('{"synthetic": true}')
    config.chmod(0o640)
    database = root / "synthetic.db"
    with sqlite3.connect(database) as db:
        db.execute("CREATE TABLE entries (value TEXT)")
        db.execute("INSERT INTO entries VALUES ('preserved')")
    unrelated = root / "unrelated.txt"
    unrelated.write_text("preserve unrelated data")
    before = {p.name: (p.read_bytes(), p.stat().st_mode) for p in (config, database, unrelated)}
    for operation in ("operation-1", "operation-2"):
        result = invoke(tmp_path, "initialize", operation=operation, component=component)
        assert result["changed"] is False
        assert result["filesystemChecks"]["sqliteReopen"] is True
        assert {p.name: (p.read_bytes(), p.stat().st_mode) for p in (config, database, unrelated)} == before
    with sqlite3.connect(database) as db:
        assert db.execute("SELECT value FROM entries").fetchall() == [("preserved",)]


def test_runtime_system_config_migration_and_idempotency(tmp_path):
    invoke(tmp_path, "initialize")
    config = tmp_path / "data" / "config" / "system_config.json"
    config.parent.mkdir()
    config.write_text(json.dumps({"agent": {"context_prune_tools": True}}))
    invoke(tmp_path, "migrate", extra=("--confirm-writes-stopped",))
    assert "context_prune_tools" not in json.loads(config.read_text())["agent"]
    invoke(tmp_path, "migrate", extra=("--confirm-writes-stopped",))


def test_migrate_requires_stopped_writers_and_blocks_retry_of_failed_operation(tmp_path):
    invoke(tmp_path, "initialize")
    assert invoke(tmp_path, "migrate", success=False)["errorCode"] == "WRITES_NOT_STOPPED"
    config = tmp_path / "data" / "config" / "system_config.json"
    config.parent.mkdir()
    config.write_text("invalid synthetic json")
    invoke(tmp_path, "migrate", extra=("--confirm-writes-stopped",), success=False)
    config.write_text("{}")
    for operation in ("operation-1", "operation-2"):
        result = invoke(
            tmp_path, "migrate", operation=operation, extra=("--confirm-writes-stopped",), success=False
        )
        assert result["errorCode"] == "MIGRATION_REVIEW_REQUIRED"


def test_legacy_failed_backend_migration_blocks_completed_tools_retry(tmp_path):
    invoke(tmp_path, "initialize")
    invoke(tmp_path, "migrate", extra=("--confirm-writes-stopped",))
    marker = tmp_path / "data" / ".cce-maintenance" / "runtime-migrate-backend-legacy.json"
    marker.write_text(json.dumps({"status": "failed"}))
    assert invoke(tmp_path, "migrate", extra=("--confirm-writes-stopped",),
                  success=False)["errorCode"] == "MIGRATION_REVIEW_REQUIRED"
    assert marker.read_text() == json.dumps({"status": "failed"})
