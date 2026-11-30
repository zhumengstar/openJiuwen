"""测试用假连接与假适配器。"""

from __future__ import annotations

from typing import Any, Mapping


class FakeConnection:
    """记录 SQL 的假连接；可选模拟 schema_migrations 表。"""

    def __init__(self) -> None:
        self.commands: list[tuple[str, dict[str, Any]]] = []
        self.queries: list[tuple[str, dict[str, Any]]] = []
        self.rows: list[dict[str, Any]] = []
        self.applied_rows: list[dict[str, Any]] = []
        self.alive = True
        self.closed = False
        self.emit_queries = True

    def command(self, sql: str, params: Mapping[str, Any] | None = None) -> Any:
        payload = dict(params or {})
        self.commands.append((sql, payload))
        if sql.lstrip().upper().startswith("INSERT") and "schema_migrations" in sql:
            self.applied_rows.append(
                {
                    "version": payload["version"],
                    "name": payload["name"],
                    "checksum": payload["checksum"],
                }
            )
        return 1

    def query(
        self, sql: str, params: Mapping[str, Any] | None = None
    ) -> list[dict[str, Any]]:
        self.queries.append((sql, dict(params or {})))
        if "schema_migrations" in sql:
            return list(self.applied_rows)
        return list(self.rows)

    def ping(self) -> bool:
        return self.alive

    def close(self) -> None:
        self.closed = True
        self.alive = False


class FakeAdapter:
    """每次 connect 都新建一个 FakeConnection，并记录调用次数。"""

    name = "clickhouse"

    def __init__(self) -> None:
        self.calls = 0
        self.connections: list[FakeConnection] = []

    def connect(self, settings: Any) -> FakeConnection:
        self.calls += 1
        conn = FakeConnection()
        self.connections.append(conn)
        return conn
