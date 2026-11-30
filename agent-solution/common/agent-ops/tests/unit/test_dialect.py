from __future__ import annotations

import pytest

from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.storage.dialect import (
    Capability,
    ClickHouseDialect,
    DorisDialect,
    GaussDBDialect,
    MySQLDialect,
    PostgresDialect,
    available_dialects,
    get_dialect,
)


def test_placeholders() -> None:
    ch = ClickHouseDialect()
    assert ch.placeholder("pid") == "{pid:String}"
    assert ch.placeholder("pid", "int") == "{pid:Int64}"
    assert ch.placeholder("pid", "datetime") == "{pid:DateTime64(3)}"
    assert DorisDialect().placeholder("pid") == "%(pid)s"

    with pytest.raises(ObserveError) as err:
        ch.placeholder("pid", "blob")
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_time_bucket() -> None:
    ch = ClickHouseDialect()
    assert ch.time_bucket("t", "minute") == "toStartOfInterval(t, INTERVAL 1 MINUTE)"
    assert ch.time_bucket("t", "hour") == "toStartOfInterval(t, INTERVAL 1 HOUR)"
    assert ch.time_bucket("t", "week") == "toStartOfWeek(t)"
    assert ch.time_bucket("t", "month") == "toStartOfMonth(t)"

    doris = DorisDialect()
    assert doris.time_bucket("t", "day") == "date_trunc(t, 'day')"

    with pytest.raises(ObserveError) as err:
        ch.time_bucket("t", "year")
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_limit_and_json_extract() -> None:
    ch = ClickHouseDialect()
    assert ch.limit_clause(10) == "LIMIT 10"
    assert ch.limit_clause(10, 20) == "LIMIT 10 OFFSET 20"
    assert DorisDialect().limit_clause(10, 20) == "LIMIT 20, 10"

    assert ch.json_extract("attrs", "meta.retry") == "JSONExtractString(attrs, 'meta.retry')"
    assert (
        DorisDialect().json_extract("attrs", "meta.retry")
        == "get_json_string(attrs, '$.meta.retry')"
    )

    with pytest.raises(ObserveError):
        ch.limit_clause(0)
    with pytest.raises(ObserveError):
        ch.json_extract("attrs", "../etc")


def test_quote_and_capabilities() -> None:
    ch = ClickHouseDialect()
    assert ch.quote("obs.traces") == "`obs`.`traces`"
    assert ch.count_expr() == "count()"
    assert DorisDialect().count_expr() == "COUNT(*)"

    assert ch.supports(Capability.TTL)
    assert not DorisDialect().supports(Capability.TTL)
    assert DorisDialect().supports(Capability.UNIQUE_KEY)

    with pytest.raises(ObserveError) as err:
        ch.quote("traces; drop table x")
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_dialect_registry() -> None:
    assert available_dialects() == (
        "clickhouse",
        "doris",
        "gaussdb",
        "mysql",
        "postgresql",
    )
    assert get_dialect("ClickHouse").name == "clickhouse"
    assert get_dialect("MySQL").name == "mysql"
    assert get_dialect("gaussdb").name == "gaussdb"

    with pytest.raises(ObserveError) as err:
        get_dialect("oracle")
    assert err.value.code is ErrorCode.DIALECT_UNSUPPORTED


def test_mysql_dialect() -> None:
    mysql = MySQLDialect()
    assert mysql.placeholder("pid", "int") == "%(pid)s"
    assert mysql.time_bucket("t", "minute") == "DATE_FORMAT(t, '%%Y-%%m-%%d %%H:%%i:00')"
    assert mysql.time_bucket("t", "hour") == "DATE_FORMAT(t, '%%Y-%%m-%%d %%H:00:00')"
    assert mysql.time_bucket("t", "day") == "DATE(t)"
    assert (
        mysql.time_bucket("t", "week")
        == "DATE_SUB(DATE(t), INTERVAL WEEKDAY(t) DAY)"
    )
    assert mysql.time_bucket("t", "month") == "DATE_FORMAT(t, '%%Y-%%m-01')"
    assert mysql.limit_clause(10, 20) == "LIMIT 20, 10"
    assert mysql.limit_clause(10) == "LIMIT 10"
    assert (
        mysql.json_extract("attrs", "meta.retry")
        == "JSON_UNQUOTE(JSON_EXTRACT(attrs, '$.meta.retry'))"
    )
    assert mysql.quote("obs.traces") == "`obs`.`traces`"
    assert mysql.supports(Capability.UNIQUE_KEY)
    assert not mysql.supports(Capability.TTL)


def test_postgres_dialect() -> None:
    pg = PostgresDialect()
    assert pg.placeholder("pid") == "%(pid)s"
    assert pg.time_bucket("t", "hour") == "date_trunc('hour', t)"
    assert pg.limit_clause(10, 20) == "LIMIT 10 OFFSET 20"
    assert pg.json_extract("attrs", "meta.retry") == "attrs #>> '{meta,retry}'"
    assert pg.quote("obs.traces") == '"obs"."traces"'
    assert pg.count_expr() == "COUNT(*)"
    assert pg.supports(Capability.MATERIALIZED_VIEW)


def test_gaussdb_reuses_postgres_syntax() -> None:
    gauss = GaussDBDialect()
    assert gauss.name == "gaussdb"
    assert isinstance(gauss, PostgresDialect)
    assert gauss.time_bucket("t", "day") == "date_trunc('day', t)"
    assert gauss.quote("traces") == '"traces"'
