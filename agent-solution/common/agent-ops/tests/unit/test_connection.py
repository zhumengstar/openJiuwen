from __future__ import annotations

import pytest

from agent_observe.common.config import DataSourceSettings
from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.storage.connection import (
    ConnectionPool,
    available_adapters,
    get_adapter,
)
from helpers import FakeAdapter


def _settings(**overrides: object) -> DataSourceSettings:
    payload: dict[str, object] = {
        "dialect": "clickhouse",
        "connect_retries": 0,
        "acquire_timeout": 0.05,
        "pool_size": 1,
    }
    payload.update(overrides)
    return DataSourceSettings(**payload)  # type: ignore[arg-type]


def test_reuses_idle_connection() -> None:
    adapter = FakeAdapter()
    pool = ConnectionPool(_settings(), adapter=adapter)

    with pool.acquire() as first:
        assert pool.size == 1
    with pool.acquire() as second:
        pass

    assert first is second
    assert adapter.calls == 1
    assert pool.idle == 1

    pool.close()
    assert first.closed is True
    assert pool.closed is True


def test_reconnects_when_ping_fails() -> None:
    adapter = FakeAdapter()
    pool = ConnectionPool(_settings(), adapter=adapter)

    with pool.acquire() as stale:
        stale.alive = False

    with pool.acquire() as fresh:
        assert fresh is not stale

    assert adapter.calls == 2
    assert stale.closed is True
    assert pool.size == 1


def test_pool_exhausted() -> None:
    adapter = FakeAdapter()
    pool = ConnectionPool(_settings(), adapter=adapter)

    with pool.acquire():
        with pytest.raises(ObserveError) as err:
            with pool.acquire():
                pass

    assert err.value.code is ErrorCode.STORAGE_POOL_EXHAUSTED
    pool.close()


def test_closed_pool_rejects_acquire() -> None:
    pool = ConnectionPool(_settings(), adapter=FakeAdapter())
    pool.close()
    with pytest.raises(ObserveError) as err:
        with pool.acquire():
            pass
    assert err.value.code is ErrorCode.UNSUPPORTED_OPERATION


def test_close_discards_connections_returned_later() -> None:
    adapter = FakeAdapter()
    pool = ConnectionPool(_settings(), adapter=adapter)

    with pool.acquire() as conn:
        pool.close()
        assert pool.closed is True

    assert conn.closed is True
    assert pool.idle == 0
    assert pool.size == 0


def test_connect_failure_is_wrapped() -> None:
    class BrokenAdapter:
        name = "clickhouse"

        @staticmethod
        def connect(settings: DataSourceSettings) -> None:  # type: ignore[override]
            raise RuntimeError("boom")

    pool = ConnectionPool(_settings(), adapter=BrokenAdapter())
    with pytest.raises(ObserveError) as err:
        with pool.acquire():
            pass
    assert err.value.code is ErrorCode.CLICKHOUSE_CONNECT_FAILED
    assert "boom" in err.value.message


def test_builtin_adapters_registered() -> None:
    assert {"clickhouse", "doris", "mysql", "postgresql", "gaussdb"} <= set(
        available_adapters()
    )
    assert get_adapter("clickhouse").name == "clickhouse"
    assert get_adapter("mysql").name == "mysql"
    assert get_adapter("postgresql").name == "postgresql"
    assert get_adapter("gaussdb").name == "gaussdb"
