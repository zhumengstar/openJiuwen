"""API 层测试：探针、租户请求头、轨迹查询与统一错误载荷。"""

from __future__ import annotations

from collections.abc import Iterator
from datetime import UTC, datetime, timedelta

import pytest
from fastapi.testclient import TestClient

from agent_observe.api.deps import get_connection
from agent_observe.common.config import (
    DataSourceSettings,
    ServerSettings,
    Settings,
    StorageSettings,
)
from agent_observe.main import create_app
from helpers import FakeAdapter, FakeConnection

_PROJECT_HEADERS = {"X-Project-Id": "p-1"}


def _settings() -> Settings:
    return Settings(
        env="test",
        storage=StorageSettings(
            default_source="clickhouse",
            table_prefix="obs_",
            datasources={
                "clickhouse": DataSourceSettings(dialect="clickhouse"),
            },
        ),
        server=ServerSettings(api_prefix="/api/v1"),
    )


def _trace_row(trace_id: str = "tr-1") -> dict[str, object]:
    start = datetime(2026, 1, 1, 12, 0, tzinfo=UTC)
    return {
        "trace_id": trace_id,
        "project_id": "p-1",
        "workspace_id": "default",
        "agent_id": "agent-a",
        "agent_version": "v1",
        "session_id": "s-1",
        "status": "ok",
        "start_time": start,
        "end_time": start + timedelta(seconds=2),
        "duration_ms": 2000.0,
        "span_count": 3,
        "input_tokens": 10,
        "output_tokens": 20,
        "cost": 0.5,
    }


class TraceConnection(FakeConnection):
    """按 SQL 区分 count 与明细查询的假连接。"""

    def __init__(self, rows: list[dict[str, object]] | None = None) -> None:
        super().__init__()
        self.trace_rows = list(rows or [])

    def query(self, sql, params=None):  # type: ignore[no-untyped-def]
        self.queries.append((sql, dict(params or {})))
        if "COUNT(" in sql.upper():
            return [{"cnt": len(self.trace_rows)}]
        return list(self.trace_rows)


def _use_fake(client: TestClient, fake: TraceConnection) -> None:
    """把路由使用的连接替换为假连接。"""

    def _override():
        yield fake

    client.app.dependency_overrides[get_connection] = _override


@pytest.fixture()
def make_client() -> Iterator[callable]:
    created: list[TestClient] = []

    def _make(adapter: FakeAdapter | None = None) -> TestClient:
        client = TestClient(
            create_app(settings=_settings(), adapter=adapter or FakeAdapter())
        )
        client.__enter__()
        created.append(client)
        return client

    yield _make

    for client in created:
        client.__exit__(None, None, None)


def test_health_is_public(make_client) -> None:
    client = make_client()
    resp = client.get("/api/v1/health")

    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["env"] == "test"
    assert body["dialect"] == "clickhouse"
    assert resp.headers["x-trace-id"]


def test_readyz_pings_storage(make_client) -> None:
    client = make_client()
    resp = client.get("/api/v1/readyz")

    assert resp.status_code == 200
    assert resp.json() == {"status": "ready", "dialect": "clickhouse"}


def test_missing_project_header_returns_401(make_client) -> None:
    client = make_client()
    resp = client.get("/api/v1/traces", headers={"X-Trace-Id": "trace-abc"})

    assert resp.status_code == 401
    assert resp.headers["x-trace-id"] == "trace-abc"
    error = resp.json()["error"]
    assert error["code"] == 106601
    assert error["name"] == "UNAUTHORIZED"
    assert error["trace_id"] == "trace-abc"


def test_list_traces_is_scoped_to_project(make_client) -> None:
    client = make_client()
    fake = TraceConnection([_trace_row()])
    _use_fake(client, fake)

    resp = client.get("/api/v1/traces", headers=_PROJECT_HEADERS)

    assert resp.status_code == 200
    body = resp.json()
    assert body["total"] == 1
    assert body["limit"] == 50
    assert body["offset"] == 0
    assert body["items"][0]["trace_id"] == "tr-1"
    # 第一条是 count 查询，project_id 必须由 DAO 强制注入
    assert fake.queries[0][1] == {"w0": "p-1"}
    assert "obs_traces" in fake.queries[0][0]


def test_list_traces_applies_filters(make_client) -> None:
    client = make_client()
    fake = TraceConnection([])
    _use_fake(client, fake)

    resp = client.get(
        "/api/v1/traces?status=error&agent_id=agent-a&limit=10&offset=5",
        headers=_PROJECT_HEADERS,
    )

    assert resp.status_code == 200
    assert fake.queries[0][1] == {
        "w0": "p-1",
        "w1": "error",
        "w2": "agent-a",
    }
    assert "LIMIT 10 OFFSET 5" in fake.queries[1][0].upper()


def test_get_trace_returns_detail(make_client) -> None:
    client = make_client()
    fake = TraceConnection([_trace_row("tr-9")])
    _use_fake(client, fake)

    resp = client.get("/api/v1/traces/tr-9", headers=_PROJECT_HEADERS)

    assert resp.status_code == 200
    assert resp.json()["trace_id"] == "tr-9"


def test_get_trace_missing_returns_404(make_client) -> None:
    client = make_client()
    fake = TraceConnection([])
    _use_fake(client, fake)

    resp = client.get("/api/v1/traces/nope", headers=_PROJECT_HEADERS)

    assert resp.status_code == 404
    error = resp.json()["error"]
    assert error["code"] == 100002
    assert error["name"] == "NOT_FOUND"


def test_invalid_query_returns_400(make_client) -> None:
    client = make_client()
    fake = TraceConnection([])
    _use_fake(client, fake)

    resp = client.get("/api/v1/traces?limit=0", headers=_PROJECT_HEADERS)

    assert resp.status_code == 400
    error = resp.json()["error"]
    assert error["code"] == 100001
    assert error["detail"]["errors"]


def test_health_does_not_require_pool() -> None:
    """存活探针不依赖连接池：lifespan 未执行时也应返回 200。"""

    client = TestClient(create_app(settings=_settings(), adapter=FakeAdapter()))
    resp = client.get("/api/v1/health")

    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["dialect"] == "clickhouse"
    assert body["pool_size"] == 0
    assert body["idle"] == 0


def test_unknown_route_returns_unified_error(make_client) -> None:
    client = make_client()
    resp = client.get("/api/v1/unknown", headers=_PROJECT_HEADERS)

    assert resp.status_code == 404
    error = resp.json()["error"]
    assert error["code"] == 100002
    assert error["name"] == "NOT_FOUND"
    assert error["trace_id"]


def test_method_not_allowed_returns_unified_error(make_client) -> None:
    client = make_client()
    resp = client.post("/api/v1/health")

    assert resp.status_code == 405
    error = resp.json()["error"]
    assert error["code"] == 100012
    assert error["name"] == "UNSUPPORTED_OPERATION"
