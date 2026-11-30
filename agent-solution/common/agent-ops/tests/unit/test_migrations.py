from __future__ import annotations

from pathlib import Path

import pytest

from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.storage.migrations.runner import MigrationRunner
from helpers import FakeConnection


def _runner(conn: FakeConnection, root: Path | None = None) -> MigrationRunner:
    return MigrationRunner(
        conn,
        "clickhouse",
        table_prefix="obs_",
        ttl_days=3,
        migrations_root=root,
    )


def test_baseline_renders_and_is_idempotent() -> None:
    conn = FakeConnection()
    runner = _runner(conn)

    executed = runner.apply()

    assert [migration.version for migration in executed] == [1]
    assert all("${" not in sql for sql, _ in conn.commands)
    assert any(
        "CREATE TABLE IF NOT EXISTS obs_traces" in sql for sql, _ in conn.commands
    )
    assert any("tags String DEFAULT '{}'" in sql for sql, _ in conn.commands)
    assert any("dims String DEFAULT '{}'" in sql for sql, _ in conn.commands)
    assert all("Map(String, String)" not in sql for sql, _ in conn.commands)
    assert any("INTERVAL 3 DAY" in sql for sql, _ in conn.commands)
    assert conn.applied_rows[0]["version"] == 1

    assert runner.apply() == []


def test_incremental_migration_applied_once(tmp_path: Path) -> None:
    (tmp_path / "clickhouse").mkdir()
    (tmp_path / "clickhouse" / "V002__add_env.sql").write_text(
        "-- 新增 env 列\n"
        "ALTER TABLE ${prefix}traces ADD COLUMN IF NOT EXISTS env String DEFAULT '';\n"
        "ALTER TABLE ${prefix}spans ADD COLUMN IF NOT EXISTS env String DEFAULT '';\n",
        encoding="utf-8",
    )
    conn = FakeConnection()
    runner = _runner(conn, tmp_path)

    executed = runner.apply()

    assert [migration.version for migration in executed] == [1, 2]
    assert sum(
        1 for sql, _ in conn.commands if "ALTER TABLE obs_traces ADD COLUMN IF NOT EXISTS env" in sql
    ) == 1
    assert sum(
        1 for sql, _ in conn.commands if "ALTER TABLE obs_spans ADD COLUMN IF NOT EXISTS env" in sql
    ) == 1
    assert [row["version"] for row in conn.applied_rows] == [1, 2]
    assert runner.apply() == []


def test_checksum_mismatch_detected(tmp_path: Path) -> None:
    (tmp_path / "clickhouse").mkdir()
    script = tmp_path / "clickhouse" / "V002__add_env.sql"
    script.write_text("SELECT 1;", encoding="utf-8")

    conn = FakeConnection()
    runner = _runner(conn, tmp_path)
    runner.apply()

    script.write_text("SELECT 2;", encoding="utf-8")

    with pytest.raises(ObserveError) as err:
        runner.pending()
    assert err.value.code is ErrorCode.MIGRATION_CHECKSUM_MISMATCH
    assert err.value.detail["version"] == 2


def test_invalid_incremental_version_rejected(tmp_path: Path) -> None:
    (tmp_path / "clickhouse").mkdir()
    (tmp_path / "clickhouse" / "V001__shadow.sql").write_text(
        "SELECT 1;", encoding="utf-8"
    )

    with pytest.raises(ObserveError) as err:
        _runner(FakeConnection(), tmp_path).pending()
    assert err.value.code is ErrorCode.MIGRATION_FAILED


def test_migrations_sorted_by_numeric_version(tmp_path: Path) -> None:
    (tmp_path / "clickhouse").mkdir()
    (tmp_path / "clickhouse" / "V010__ten.sql").write_text(
        "SELECT 10;", encoding="utf-8"
    )
    (tmp_path / "clickhouse" / "V002__two.sql").write_text(
        "SELECT 2;", encoding="utf-8"
    )

    executed = _runner(FakeConnection(), tmp_path).apply()

    assert [migration.version for migration in executed] == [1, 2, 10]


def test_duplicate_migration_version_rejected(tmp_path: Path) -> None:
    (tmp_path / "clickhouse").mkdir()
    (tmp_path / "clickhouse" / "V002__a.sql").write_text("SELECT 1;", encoding="utf-8")
    (tmp_path / "clickhouse" / "V002__b.sql").write_text("SELECT 2;", encoding="utf-8")

    with pytest.raises(ObserveError) as err:
        _runner(FakeConnection(), tmp_path).pending()
    assert err.value.code is ErrorCode.MIGRATION_FAILED
    assert err.value.detail["version"] == 2


def test_version_table_ddl_differs_by_dialect() -> None:
    ch = _runner(FakeConnection())
    doris = MigrationRunner(FakeConnection(), "doris", table_prefix="obs_")
    mysql = MigrationRunner(FakeConnection(), "mysql", table_prefix="obs_")
    pg = MigrationRunner(FakeConnection(), "postgresql", table_prefix="obs_")
    gauss = MigrationRunner(FakeConnection(), "gaussdb", table_prefix="obs_")

    assert "ReplacingMergeTree" in ch.version_table_ddl()[0]
    assert "UNIQUE KEY(version)" in doris.version_table_ddl()[0]
    assert "PRIMARY KEY (version)" in mysql.version_table_ddl()[0]
    assert "InnoDB" in mysql.version_table_ddl()[0]
    assert "TIMESTAMPTZ" in pg.version_table_ddl()[0]
    assert pg.version_table_ddl()[0].startswith('CREATE TABLE IF NOT EXISTS "obs_schema_migrations"')
    assert "DISTRIBUTE BY" not in gauss.version_table_ddl()[0]
    assert "TIMESTAMPTZ" in gauss.version_table_ddl()[0]


def test_baseline_schemas_render_for_all_dialects() -> None:
    for dialect in ("mysql", "postgresql", "gaussdb"):
        conn = FakeConnection()
        runner = MigrationRunner(conn, dialect, table_prefix="obs_", ttl_days=3)

        executed = runner.apply()

        assert [migration.version for migration in executed] == [1]
        assert all("${" not in sql for sql, _ in conn.commands)
        assert any(
            "CREATE TABLE IF NOT EXISTS obs_traces" in sql for sql, _ in conn.commands
        )
        assert sum(
            1 for sql, _ in conn.commands if sql.startswith("CREATE TABLE")
        ) >= 6
