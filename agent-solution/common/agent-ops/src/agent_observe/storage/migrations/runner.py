"""Schema 迁移执行器。

版本约定：
- 版本 1 = 基线，来自 ddl/<dialect>/schema.sql（幂等建表）；
- 版本 ≥ 2 = 增量，来自 migrations/<dialect>/V{n}__<name>.sql；
- 已执行版本记录在 <prefix>schema_migrations，checksum 不一致立即报错。
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Sequence

from ...common.errors import ErrorCode, ObserveError
from ..connection import Connection
from ..dialect import Dialect, get_dialect
from ..ddl.loader import DDL_ROOT, render_sql, split_statements

MIGRATIONS_ROOT = Path(__file__).resolve().parent
_VERSION_TABLE = "schema_migrations"
_BASELINE_VERSION = 1
_FILE_PATTERN = re.compile(r"^V(\d+)__(.+)\.sql$")


@dataclass(frozen=True)
class Migration:
    version: int
    name: str
    statements: tuple[str, ...]
    checksum: str

    @property
    def is_baseline(self) -> bool:
        return self.version == _BASELINE_VERSION


def _checksum(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class MigrationRunner:
    def __init__(
        self,
        connection: Connection,
        dialect: str | Dialect,
        *,
        table_prefix: str = "",
        ttl_days: int = 7,
        migrations_root: Path | None = None,
    ) -> None:
        self._conn = connection
        self._dialect = get_dialect(dialect)
        self._prefix = table_prefix
        self._ttl_days = ttl_days
        self._root = Path(migrations_root) if migrations_root else MIGRATIONS_ROOT
        self._variables = {"prefix": table_prefix, "ttl_days": ttl_days}
        self._baseline_sql = DDL_ROOT / self._dialect.name / "schema.sql"

    # ---- 元信息 ----
    @property
    def version_table(self) -> str:
        return f"{self._prefix}{_VERSION_TABLE}"

    # ---- 建版本表 ----
    def version_table_ddl(self) -> list[str]:
        table = self._dialect.quote(self.version_table)
        name = self._dialect.name
        if name == "clickhouse":
            return [
                f"CREATE TABLE IF NOT EXISTS {table} ("
                " version UInt32,"
                " name String,"
                " checksum String,"
                " applied_at DateTime64(3, 'UTC') DEFAULT now64(3)"
                ") ENGINE = ReplacingMergeTree(applied_at)"
                " ORDER BY version"
            ]
        if name == "doris":
            return [
                f"CREATE TABLE IF NOT EXISTS {table} ("
                " version INT NOT NULL,"
                " name VARCHAR(255) NOT NULL,"
                " checksum VARCHAR(64) NOT NULL,"
                " applied_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)"
                ") ENGINE = OLAP"
                " UNIQUE KEY(version)"
                " DISTRIBUTED BY HASH(version) BUCKETS 1"
                ' PROPERTIES ("replication_num" = "1")'
            ]
        if name == "mysql":
            return [
                f"CREATE TABLE IF NOT EXISTS {table} ("
                " version INT NOT NULL,"
                " name VARCHAR(255) NOT NULL,"
                " checksum VARCHAR(64) NOT NULL,"
                " applied_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),"
                " PRIMARY KEY (version)"
                ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4"
            ]
        return [
            f"CREATE TABLE IF NOT EXISTS {table} ("
            " version INTEGER NOT NULL PRIMARY KEY,"
            " name VARCHAR(255) NOT NULL,"
            " checksum VARCHAR(64) NOT NULL,"
            " applied_at TIMESTAMPTZ NOT NULL DEFAULT now()"
            ")"
        ]

    def ensure_version_table(self) -> None:
        for statement in self.version_table_ddl():
            self._conn.command(statement)

    # ---- 已执行版本 ----
    def applied(self) -> dict[int, str]:
        table = self._dialect.quote(self.version_table)
        suffix = " FINAL" if self._dialect.name == "clickhouse" else ""
        rows = self._conn.query(f"SELECT version, checksum FROM {table}{suffix} ORDER BY version")
        return {int(row["version"]): str(row["checksum"]) for row in rows}

    # ---- 待执行版本 ----
    def _discover(self) -> list[Migration]:
        baseline_sql = self._baseline_sql.read_text(encoding="utf-8")
        migrations: list[Migration] = [
            Migration(
                version=_BASELINE_VERSION,
                name="baseline",
                statements=tuple(
                    split_statements(render_sql(baseline_sql, self._variables))
                ),
                checksum=_checksum(baseline_sql),
            )
        ]

        directory = self._root / self._dialect.name
        if directory.is_dir():
            discovered: dict[int, Migration] = {}
            for path in directory.glob("V*__*.sql"):
                match = _FILE_PATTERN.match(path.name)
                if not match:
                    continue
                version = int(match.group(1))
                if version <= _BASELINE_VERSION:
                    raise ObserveError(
                        ErrorCode.MIGRATION_FAILED,
                        f"增量迁移版本号必须 ≥ 2: {path.name}",
                        detail={"path": str(path)},
                    )
                if version in discovered:
                    raise ObserveError(
                        ErrorCode.MIGRATION_FAILED,
                        f"迁移版本号重复: V{version}",
                        detail={
                            "version": version,
                            "files": [
                                f"V{version}__{discovered[version].name}.sql",
                                path.name,
                            ],
                        },
                    )
                raw = path.read_text(encoding="utf-8")
                discovered[version] = Migration(
                    version=version,
                    name=match.group(2),
                    statements=tuple(
                        split_statements(render_sql(raw, self._variables))
                    ),
                    checksum=_checksum(raw),
                )
            migrations.extend(discovered[version] for version in sorted(discovered))
        return migrations

    def pending(self) -> list[Migration]:
        applied = self.applied()
        result: list[Migration] = []
        for migration in self._discover():
            recorded = applied.get(migration.version)
            if recorded is None:
                result.append(migration)
                continue
            if recorded != migration.checksum:
                raise ObserveError(
                    ErrorCode.MIGRATION_CHECKSUM_MISMATCH,
                    f"迁移 V{migration.version} 内容已变更，但已执行过",
                    detail={
                        "version": migration.version,
                        "expected": migration.checksum,
                        "recorded": recorded,
                    },
                )
        return result

    # ---- 执行 ----
    def _record(self, migration: Migration, applied_at: datetime) -> None:
        table = self._dialect.quote(self.version_table)
        sql = (
            f"INSERT INTO {table} (version, name, checksum, applied_at) VALUES ("
            f"{self._dialect.placeholder('version', 'int')}, "
            f"{self._dialect.placeholder('name')}, "
            f"{self._dialect.placeholder('checksum')}, "
            f"{self._dialect.placeholder('applied_at', 'datetime')}"
            ")"
        )
        self._conn.command(
            sql,
            {
                "version": migration.version,
                "name": migration.name,
                "checksum": migration.checksum,
                "applied_at": applied_at,
            },
        )

    def apply(self) -> list[Migration]:
        """按版本顺序执行全部待执行迁移，返回已执行的迁移列表。"""

        self.ensure_version_table()
        executed: list[Migration] = []
        for migration in self.pending():
            try:
                for statement in migration.statements:
                    self._conn.command(statement)
                self._record(migration, datetime.now(timezone.utc))
            except ObserveError as exc:
                raise ObserveError(
                    ErrorCode.MIGRATION_FAILED,
                    f"迁移 V{migration.version} 执行失败: {exc.message}",
                    detail={"version": migration.version, "name": migration.name},
                ) from exc
            except Exception as exc:
                raise ObserveError(
                    ErrorCode.MIGRATION_FAILED,
                    f"迁移 V{migration.version} 执行失败: {exc}",
                    detail={"version": migration.version, "name": migration.name},
                ) from exc
            executed.append(migration)
        return executed

    # ---- 辅助 ----
    def statements_of(self, version: int) -> Sequence[str]:
        for migration in self._discover():
            if migration.version == version:
                return migration.statements
        raise ObserveError(ErrorCode.NOT_FOUND, f"迁移版本不存在: {version}")


__all__ = ["MIGRATIONS_ROOT", "Migration", "MigrationRunner"]
