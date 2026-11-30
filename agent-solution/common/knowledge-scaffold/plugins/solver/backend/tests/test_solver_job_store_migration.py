# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Migration of an owner-scoped jobs.sqlite3 to workspace-scoped bindings (v2)."""

from __future__ import annotations

from datetime import datetime, timezone
import os
import sqlite3
import stat
from typing import NamedTuple

import pytest
from solver_coordination.canonical import canonical_json_bytes, sha256_digest
from solver_coordination.job_store import (
    BINDING_BACKUP_MARKER,
    SCHEMA_VERSION,
    BindingRevisionUnavailable,
    JobStoreMigrationError,
    SolverJobStore,
)

WORKSPACE = "workspace-migrate"
OTHER_WORKSPACE = "workspace-migrate-other"
CHILD_TABLES = (
    "solve_attempts",
    "job_subscriptions",
    "solve_artifacts",
    "verification_results",
    "run_solver_links",
    "outbox_events",
)
# The owner-scoped DDL shipped before the workspace-scoped binding schema.
LEGACY_DDL = """
CREATE TABLE solver_binding_revisions (
    workspace_id TEXT NOT NULL,
    owner_id TEXT NOT NULL,
    binding_revision_id TEXT NOT NULL,
    configuration_json TEXT NOT NULL,
    configuration_digest TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY(workspace_id, owner_id, binding_revision_id)
);
CREATE TABLE solve_jobs (
    workspace_id TEXT NOT NULL,
    owner_id TEXT NOT NULL,
    job_id TEXT NOT NULL,
    logical_job_key TEXT NOT NULL,
    binding_revision_id TEXT NOT NULL,
    problem_digest TEXT NOT NULL,
    problem_json TEXT NOT NULL,
    run_policy_json TEXT NOT NULL,
    deadline_at TEXT NOT NULL,
    phase TEXT NOT NULL,
    status TEXT NOT NULL,
    error_code TEXT,
    version INTEGER NOT NULL DEFAULT 0,
    lease_owner TEXT,
    lease_until TEXT,
    fencing_token INTEGER NOT NULL DEFAULT 0,
    terminal_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY(workspace_id, owner_id, job_id),
    UNIQUE(workspace_id, owner_id, logical_job_key),
    FOREIGN KEY(workspace_id, owner_id, binding_revision_id)
        REFERENCES solver_binding_revisions(workspace_id, owner_id, binding_revision_id)
);
CREATE INDEX idx_solve_jobs_recovery ON solve_jobs(workspace_id, owner_id, status, updated_at);
CREATE TABLE solve_attempts (
    workspace_id TEXT NOT NULL,
    owner_id TEXT NOT NULL,
    attempt_id TEXT NOT NULL,
    job_id TEXT NOT NULL,
    attempt_number INTEGER NOT NULL,
    request_digest TEXT NOT NULL,
    request_json TEXT NOT NULL,
    backend_idempotency_key TEXT NOT NULL,
    backend_job_id TEXT,
    status TEXT NOT NULL,
    result_digest TEXT,
    result_json TEXT,
    error_code TEXT,
    version INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    terminal_at TEXT,
    PRIMARY KEY(workspace_id, owner_id, attempt_id),
    UNIQUE(workspace_id, owner_id, job_id, attempt_number),
    UNIQUE(workspace_id, owner_id, job_id, attempt_id),
    FOREIGN KEY(workspace_id, owner_id, job_id)
        REFERENCES solve_jobs(workspace_id, owner_id, job_id)
);
"""


def _configuration(marker: str = "a") -> dict:
    return {
        "endpoint": "https://solver.example.com",
        "connector_type": "ortools",
        "service_api_version": "ortools.solver.v1",
        "service_credential_ref": "secret-ref://solver/{}".format(marker),
        "capability_fingerprint": "sha256:" + marker * 64,
        "allowed_families": {"binary_ordered_route": ["1.0"]},
        "neutral_limits": {"max_payload_bytes": 1024, "max_solve_time_ms": 1000, "max_workers": 1},
        "execution_profile_ref": None,
        "enabled": True,
    }


def _legacy_database(path, *, bindings, jobs=()):
    with sqlite3.connect(path) as connection:
        connection.execute("PRAGMA journal_mode=WAL")
        connection.executescript(LEGACY_DDL)
        for workspace, owner, revision, configuration, created_at in bindings:
            connection.execute(
                "INSERT INTO solver_binding_revisions VALUES (?, ?, ?, ?, ?, ?)",
                (
                    workspace,
                    owner,
                    revision,
                    canonical_json_bytes(configuration).decode("utf-8"),
                    sha256_digest(configuration),
                    created_at,
                ),
            )
        for workspace, owner, job_id, revision, status in jobs:
            connection.execute(
                """
                INSERT INTO solve_jobs (
                    workspace_id, owner_id, job_id, logical_job_key, binding_revision_id,
                    problem_digest, problem_json, run_policy_json, deadline_at, phase, status,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, '{}', '{}', ?, 'created', ?, ?, ?)
                """,
                (
                    workspace,
                    owner,
                    job_id,
                    "logical-" + job_id,
                    revision,
                    "sha256:" + "f" * 64,
                    "2099-01-01T00:00:00+00:00",
                    status,
                    "2026-01-01T00:00:00+00:00",
                    "2026-01-01T00:00:00+00:00",
                ),
            )
            connection.execute(
                """
                INSERT INTO solve_attempts (
                    workspace_id, owner_id, attempt_id, job_id, attempt_number, request_digest,
                    request_json, backend_idempotency_key, status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 1, 'sha256:x', '{}', 'key', 'created', ?, ?)
                """,
                (
                    workspace,
                    owner,
                    "attempt-" + job_id,
                    job_id,
                    "2026-01-01T00:00:00+00:00",
                    "2026-01-01T00:00:00+00:00",
                ),
            )


def _fixed_clock():
    return datetime(2026, 9, 1, 12, 0, tzinfo=timezone.utc)


class _Schema(NamedTuple):
    version: int
    binding_columns: list
    job_keys: list
    indexes: set
    child_targets: set
    tables: set


def _schema(path):
    with sqlite3.connect(path) as connection:
        version = connection.execute("PRAGMA user_version").fetchone()[0]
        binding_columns = [row[1] for row in connection.execute("PRAGMA table_info(solver_binding_revisions)")]
        job_keys = [(row[2], row[3], row[4]) for row in connection.execute("PRAGMA foreign_key_list(solve_jobs)")]
        indexes = {row[1] for row in connection.execute("PRAGMA index_list(solve_jobs)")}
        child_targets = set()
        for table in CHILD_TABLES:
            for row in connection.execute("PRAGMA foreign_key_list({})".format(table)):
                child_targets.add(row[2])
        tables = {row[0] for row in connection.execute("SELECT name FROM sqlite_master WHERE type = 'table'")}
    return _Schema(version, binding_columns, job_keys, indexes, child_targets, tables)


def _backups(tmp_path):
    return sorted(tmp_path.glob("jobs.sqlite3.{}.*.bak".format(BINDING_BACKUP_MARKER)))


def test_fresh_database_starts_at_the_workspace_scoped_schema(tmp_path):
    store = SolverJobStore(tmp_path / "jobs.sqlite3")

    version, columns, job_keys, indexes, child_targets, tables = _schema(store.database_path)

    assert version == SCHEMA_VERSION
    assert "owner_id" not in columns
    assert {"registered_by", "disabled_at", "disabled_by", "disabled_reason"}.issubset(columns)
    assert sorted(job_keys) == [
        ("solver_binding_revisions", "binding_revision_id", "binding_revision_id"),
        ("solver_binding_revisions", "workspace_id", "workspace_id"),
    ]
    assert {"idx_solve_jobs_recovery", "idx_solve_jobs_binding"}.issubset(indexes)
    assert child_targets <= {"solve_jobs", "solve_attempts", "job_subscriptions"}
    assert {"solver_binding_workspace_state", "solver_binding_revision_legacy_conflicts"}.issubset(tables)
    assert _backups(tmp_path) == []


def test_legacy_rows_with_identical_digests_merge_into_one_workspace_revision(tmp_path):
    path = tmp_path / "jobs.sqlite3"
    _legacy_database(
        path,
        bindings=[
            (WORKSPACE, "owner-b", "rev-shared", _configuration(), "2026-01-02T00:00:00+00:00"),
            (WORKSPACE, "owner-a", "rev-shared", _configuration(), "2026-01-03T00:00:00+00:00"),
            (OTHER_WORKSPACE, "owner-a", "rev-shared", _configuration("b"), "2026-01-01T00:00:00+00:00"),
        ],
        jobs=[
            (WORKSPACE, "owner-a", "job-a", "rev-shared", "running"),
            (WORKSPACE, "owner-b", "job-b", "rev-shared", "completed"),
            (OTHER_WORKSPACE, "owner-a", "job-c", "rev-shared", "running"),
        ],
    )

    store = SolverJobStore(path, clock=_fixed_clock)

    version, columns, job_keys, indexes, child_targets, _tables = _schema(path)
    assert version == SCHEMA_VERSION
    assert "owner_id" not in columns
    assert {key[0] for key in job_keys} == {"solver_binding_revisions"}
    assert "idx_solve_jobs_recovery" in indexes
    assert "idx_solve_jobs_binding" in indexes
    assert child_targets <= {"solve_jobs", "solve_attempts", "job_subscriptions"}
    merged = store.list_binding_revisions(workspace_id=WORKSPACE)
    assert len(merged) == 1
    assert merged[0]["binding_revision_id"] == "rev-shared"
    assert merged[0]["created_at"] == "2026-01-02T00:00:00+00:00"
    assert merged[0]["registered_by"] == "owner-b"
    assert merged[0]["disabled_at"] is None
    assert merged[0]["configuration"] == _configuration()
    other = store.get_binding_revision("rev-shared", workspace_id=OTHER_WORKSPACE)
    assert other["configuration"] == _configuration("b")
    # Revision ids are never renamed and jobs stay owner-scoped.
    assert store.get_job("job-a", workspace_id=WORKSPACE, owner_id="owner-a")["binding_revision_id"] == "rev-shared"
    assert store.get_job("job-a", workspace_id=WORKSPACE, owner_id="owner-b") is None
    assert store.latest_attempt("job-a", workspace_id=WORKSPACE, owner_id="owner-a")["attempt_id"] == "attempt-job-a"
    assert store.binding_generation(WORKSPACE) == 1
    assert store.binding_generation(OTHER_WORKSPACE) == 1
    with sqlite3.connect(path) as connection:
        assert connection.execute("PRAGMA foreign_key_check").fetchall() == []
        assert connection.execute("PRAGMA integrity_check").fetchone()[0] == "ok"


def test_migration_takes_a_private_backup_only_when_bindings_exist(tmp_path):
    path = tmp_path / "jobs.sqlite3"
    _legacy_database(
        path,
        bindings=[(WORKSPACE, "owner-a", "rev-a", _configuration(), "2026-01-01T00:00:00+00:00")],
    )

    SolverJobStore(path, clock=_fixed_clock)

    (backup,) = _backups(tmp_path)
    assert backup.name == "jobs.sqlite3.{}.20260901T120000Z.bak".format(BINDING_BACKUP_MARKER)
    if os.name == "posix":
        assert stat.S_IMODE(backup.stat().st_mode) == 0o600
    with sqlite3.connect(backup) as connection:
        columns = [row[1] for row in connection.execute("PRAGMA table_info(solver_binding_revisions)")]
        count = connection.execute("SELECT COUNT(*) FROM solver_binding_revisions").fetchone()[0]
    assert "owner_id" in columns
    assert count == 1

    empty = tmp_path / "empty" / "jobs.sqlite3"
    empty.parent.mkdir()
    _legacy_database(empty, bindings=[])
    SolverJobStore(empty)
    assert list(empty.parent.glob("*.bak")) == []
    assert _schema(empty)[0] == SCHEMA_VERSION


def test_migration_is_idempotent_and_reopening_keeps_data(tmp_path):
    path = tmp_path / "jobs.sqlite3"
    _legacy_database(
        path,
        bindings=[(WORKSPACE, "owner-a", "rev-a", _configuration(), "2026-01-01T00:00:00+00:00")],
        jobs=[(WORKSPACE, "owner-a", "job-a", "rev-a", "running")],
    )
    SolverJobStore(path, clock=_fixed_clock)
    first_schema = _schema(path)

    reopened = SolverJobStore(path, clock=_fixed_clock)
    # Even a lost user_version is re-detected from the table layout.
    with sqlite3.connect(path) as connection:
        connection.execute("PRAGMA user_version = 0")
    again = SolverJobStore(path, clock=_fixed_clock)

    assert _schema(path) == first_schema
    assert len(_backups(tmp_path)) == 1
    assert reopened.get_job("job-a", workspace_id=WORKSPACE, owner_id="owner-a") is not None
    assert len(again.list_binding_revisions(workspace_id=WORKSPACE)) == 1


def test_conflicting_digests_without_active_losing_jobs_archive_and_disable(tmp_path):
    path = tmp_path / "jobs.sqlite3"
    _legacy_database(
        path,
        bindings=[
            (WORKSPACE, "owner-a", "rev-split", _configuration("a"), "2026-01-01T00:00:00+00:00"),
            (WORKSPACE, "owner-b", "rev-split", _configuration("b"), "2026-01-02T00:00:00+00:00"),
            (WORKSPACE, "owner-c", "rev-split", _configuration("a"), "2026-01-03T00:00:00+00:00"),
        ],
        jobs=[
            (WORKSPACE, "owner-a", "job-kept", "rev-split", "running"),
            (WORKSPACE, "owner-b", "job-loser-done", "rev-split", "completed"),
        ],
    )

    store = SolverJobStore(path, clock=_fixed_clock)

    (kept,) = store.list_binding_revisions(workspace_id=WORKSPACE)
    assert kept["configuration"] == _configuration("a")
    assert kept["registered_by"] == "owner-a"
    assert kept["disabled_by"] == "migration"
    assert kept["disabled_reason"] == "legacy_owner_conflict"
    assert kept["disabled_at"] is not None
    with sqlite3.connect(path) as connection:
        archived = connection.execute(
            """
            SELECT owner_id, configuration_digest FROM solver_binding_revision_legacy_conflicts
            ORDER BY owner_id
            """
        ).fetchall()
    assert archived == [
        ("owner-b", sha256_digest(_configuration("b"))),
        ("owner-c", sha256_digest(_configuration("a"))),
    ]
    # The in-flight job keeps its frozen revision; no new job may use it.
    assert store.get_job("job-kept", workspace_id=WORKSPACE, owner_id="owner-a")["binding_revision_id"] == "rev-split"
    with pytest.raises(BindingRevisionUnavailable, match="disabled"):
        store.create_or_get_job(
            workspace_id=WORKSPACE,
            owner_id="owner-a",
            binding_revision_id="rev-split",
            problem_digest="sha256:" + "e" * 64,
            problem={"problem_id": "sha256:" + "e" * 64},
            run_policy={},
            deadline_at="2099-01-01T00:00:00+00:00",
        )


def test_conflicting_digests_with_an_active_losing_job_roll_back(tmp_path):
    path = tmp_path / "jobs.sqlite3"
    _legacy_database(
        path,
        bindings=[
            (WORKSPACE, "owner-a", "rev-split", _configuration("a"), "2026-01-01T00:00:00+00:00"),
            (WORKSPACE, "owner-b", "rev-split", _configuration("b"), "2026-01-02T00:00:00+00:00"),
        ],
        jobs=[(WORKSPACE, "owner-b", "job-loser-running", "rev-split", "running")],
    )

    with pytest.raises(JobStoreMigrationError) as raised:
        SolverJobStore(path, clock=_fixed_clock)

    message = str(raised.value)
    assert WORKSPACE in message
    assert "rev-split" in message
    assert "owners=2" in message
    assert sha256_digest(_configuration("b")) in message
    assert "solver.example.com" not in message
    assert "secret-ref" not in message
    # A refused migration leaves the database untouched and takes no copy.
    assert _backups(tmp_path) == []
    version, columns, job_keys, _indexes, _children, tables = _schema(path)
    assert version == 0
    assert "owner_id" in columns
    assert ("solver_binding_revisions", "owner_id", "owner_id") in job_keys
    assert "solver_binding_revisions_v2" not in tables
    with sqlite3.connect(path) as connection:
        assert connection.execute("SELECT COUNT(*) FROM solver_binding_revisions").fetchone()[0] == 2
        assert connection.execute("SELECT COUNT(*) FROM solve_jobs").fetchone()[0] == 1


def test_dangling_job_reference_fails_the_foreign_key_check_and_rolls_back(tmp_path):
    path = tmp_path / "jobs.sqlite3"
    _legacy_database(
        path,
        bindings=[(WORKSPACE, "owner-a", "rev-a", _configuration(), "2026-01-01T00:00:00+00:00")],
    )
    with sqlite3.connect(path) as connection:
        connection.execute("PRAGMA foreign_keys=OFF")
        connection.execute(
            """
            INSERT INTO solve_jobs (
                workspace_id, owner_id, job_id, logical_job_key, binding_revision_id,
                problem_digest, problem_json, run_policy_json, deadline_at, phase, status,
                created_at, updated_at
            ) VALUES (?, 'owner-a', 'job-orphan', 'logical-orphan', 'rev-missing', 'sha256:x',
                      '{}', '{}', '2099-01-01T00:00:00+00:00', 'created', 'running', 'now', 'now')
            """,
            (WORKSPACE,),
        )

    with pytest.raises(JobStoreMigrationError, match="dangling"):
        SolverJobStore(path, clock=_fixed_clock)

    version, columns, _job_keys, _indexes, _children, _tables = _schema(path)
    assert version == 0
    assert "owner_id" in columns


def test_new_jobs_need_an_enabled_revision_but_existing_logical_jobs_replay(tmp_path):
    store = SolverJobStore(tmp_path / "jobs.sqlite3")
    store.register_binding_revision(workspace_id=WORKSPACE, binding_revision_id="rev-a", configuration={"k": 1})
    request = {
        "workspace_id": WORKSPACE,
        "owner_id": "owner-a",
        "binding_revision_id": "rev-a",
        "problem_digest": "sha256:" + "a" * 64,
        "problem": {"problem_id": "sha256:" + "a" * 64},
        "run_policy": {"mode": "bounded"},
        "deadline_at": "2099-01-01T00:00:00+00:00",
        "run_id": "run-a",
    }
    job, created = store.create_or_get_job(**request)
    store.disable_binding_revision("rev-a", workspace_id=WORKSPACE, disabled_by="admin-a")

    replayed, replay_created = store.create_or_get_job(**request)
    assert created is True
    assert replay_created is False
    assert replayed["job_id"] == job["job_id"]
    with pytest.raises(BindingRevisionUnavailable, match="disabled"):
        store.create_or_get_job(**dict(request, run_id="run-b"))
    with pytest.raises(BindingRevisionUnavailable, match="not registered"):
        store.create_or_get_job(**dict(request, binding_revision_id="rev-unknown", run_id="run-c"))
    # The frozen configuration stays readable for in-flight work.
    assert store.get_binding_revision("rev-a", workspace_id=WORKSPACE)["configuration"] == {"k": 1}


def test_register_and_disable_bump_the_workspace_generation_once(tmp_path):
    store = SolverJobStore(tmp_path / "jobs.sqlite3")
    assert store.binding_generation(WORKSPACE) == 0

    _row, created = store.create_or_get_binding_revision(
        workspace_id=WORKSPACE,
        binding_revision_id="rev-a",
        configuration={"k": 1},
        registered_by="admin-a",
    )
    assert created is True
    assert store.binding_generation(WORKSPACE) == 1
    _row, created = store.create_or_get_binding_revision(
        workspace_id=WORKSPACE, binding_revision_id="rev-a", configuration={"k": 1}
    )
    assert created is False
    assert store.binding_generation(WORKSPACE) == 1

    store.disable_binding_revision("rev-a", workspace_id=WORKSPACE, disabled_by="admin-a", reason="rotate")
    assert store.binding_generation(WORKSPACE) == 2
    store.disable_binding_revision("rev-a", workspace_id=WORKSPACE, disabled_by="admin-b")
    assert store.binding_generation(WORKSPACE) == 2
    assert store.binding_generation(OTHER_WORKSPACE) == 0


def test_disable_validates_the_reason_and_unknown_revisions(tmp_path):
    from solver_coordination.job_store import BindingRevisionNotFound, JobStoreError

    store = SolverJobStore(tmp_path / "jobs.sqlite3")
    store.register_binding_revision(workspace_id=WORKSPACE, binding_revision_id="rev-a", configuration={"k": 1})

    with pytest.raises(BindingRevisionNotFound):
        store.disable_binding_revision("rev-missing", workspace_id=WORKSPACE, disabled_by="admin-a")
    with pytest.raises(BindingRevisionNotFound):
        store.disable_binding_revision("rev-a", workspace_id=OTHER_WORKSPACE, disabled_by="admin-a")
    with pytest.raises(JobStoreError, match="too long"):
        store.disable_binding_revision("rev-a", workspace_id=WORKSPACE, disabled_by="admin-a", reason="x" * 201)
    assert store.get_binding_revision("rev-a", workspace_id=WORKSPACE)["disabled_at"] is None
