from __future__ import annotations

from datetime import datetime

import pytest

from agent_observe.common.context import RequestContext, bind
from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.storage.dao.base import BaseDAO, Condition
from agent_observe.storage.models import TraceRecord
from helpers import FakeConnection


class TraceDAO(BaseDAO):
    table = "traces"


def _record(trace_id: str = "t-1") -> TraceRecord:
    return TraceRecord(
        trace_id=trace_id,
        project_id="p-1",
        start_time=datetime(2026, 1, 1, 0, 0, 0),
    )


def test_insert_batch_builds_named_placeholders() -> None:
    conn = FakeConnection()
    dao = TraceDAO(conn, "clickhouse", table_prefix="obs_")

    assert dao.insert_batch([_record()]) == 1

    sql, params = conn.commands[0]
    assert sql.startswith("INSERT INTO `obs_traces` (`trace_id`, `project_id`")
    assert "{p0_trace_id:String}" in sql
    assert "{p0_start_time:DateTime64(3)}" in sql
    assert params["p0_trace_id"] == "t-1"
    assert params["p0_tags"] == "{}"


def test_insert_batch_rejects_empty_and_mismatched() -> None:
    conn = FakeConnection()
    dao = TraceDAO(conn, "clickhouse")
    assert dao.insert_batch([]) == 0
    assert conn.commands == []


def test_fetch_scopes_to_current_project() -> None:
    conn = FakeConnection()
    conn.rows = [{"trace_id": "t-1"}]

    with bind(RequestContext(project_id="p-42")):
        dao = TraceDAO(conn, "clickhouse", table_prefix="obs_")
        rows = dao.fetch(
            [Condition("status", "=", "ok")],
            order_by="start_time DESC",
            limit=5,
            offset=10,
        )

    assert rows == [{"trace_id": "t-1"}]
    sql, params = conn.queries[0]
    assert (
        "WHERE `project_id` = {w0:String} AND `status` = {w1:String}" in sql
    )
    assert "ORDER BY `start_time` DESC" in sql
    assert sql.endswith("LIMIT 5 OFFSET 10")
    assert params == {"w0": "p-42", "w1": "ok"}


def test_count_and_exists_use_dialect_count() -> None:
    conn = FakeConnection()
    conn.rows = [{"cnt": 3}]
    dao = TraceDAO(conn, "doris")

    with bind(RequestContext(project_id="p-1")):
        assert dao.count() == 3
        assert dao.exists() is True

    sql, params = conn.queries[0]
    assert sql == "SELECT COUNT(*) AS cnt FROM `traces` WHERE `project_id` = %(w0)s"
    assert params == {"w0": "p-1"}


def test_in_condition_expands_placeholders() -> None:
    conn = FakeConnection()
    dao = TraceDAO(conn, "clickhouse")

    with bind(RequestContext(project_id="p")):
        dao.fetch([Condition("trace_id", "IN", ["t-1", "t-2"])], limit=10)

    sql, params = conn.queries[0]
    assert "`trace_id` IN ({w1_0:String}, {w1_1:String})" in sql
    assert params["w1_0"] == "t-1"
    assert params["w1_1"] == "t-2"


def test_invalid_conditions_rejected() -> None:
    with pytest.raises(ObserveError) as err:
        Condition("trace_id", "IN", [])
    assert err.value.code is ErrorCode.INVALID_ARGUMENT

    with pytest.raises(ObserveError):
        Condition("trace_id", "DROP", "x")

    with pytest.raises(ObserveError):
        Condition("trace_id; drop", "=", "x")

    with pytest.raises(ObserveError):
        Condition("trace_id", "=", None)


def test_invalid_order_rejected() -> None:
    dao = TraceDAO(FakeConnection(), "clickhouse")
    with bind(RequestContext(project_id="p")):
        with pytest.raises(ObserveError) as err:
            dao.fetch(order_by="start_time; drop table obs_traces")
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_missing_context() -> None:
    dao = TraceDAO(FakeConnection(), "clickhouse")
    with pytest.raises(ObserveError) as err:
        dao.fetch()
    assert err.value.code is ErrorCode.CONTEXT_MISSING
