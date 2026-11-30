"""内置驱动适配器：ClickHouse、Doris / MySQL（pymysql）与 PostgreSQL / GaussDB（psycopg）。

驱动为可选依赖，只在真正建连时 import；缺失则给出 STORAGE_DRIVER_MISSING。
"""

from __future__ import annotations

import importlib
from typing import Any, ClassVar, Mapping

from ..common.config import DataSourceSettings
from ..common.errors import ErrorCode, ObserveError
from .connection import Connection, available_adapters, register_adapter


def _query_error(code: ErrorCode, exc: Exception, sql: str) -> ObserveError:
    return ObserveError(
        code,
        f"SQL 执行失败: {exc}",
        detail={"sql": sql.strip().splitlines()[0][:500] if sql.strip() else ""},
    )


class ClickHouseConnection:
    """clickhouse-connect 客户端的薄封装。"""

    def __init__(self, client: Any) -> None:
        self._client = client

    def command(self, sql: str, params: Mapping[str, Any] | None = None) -> Any:
        try:
            return self._client.command(sql, parameters=dict(params or {}))
        except Exception as exc:
            raise _query_error(ErrorCode.CLICKHOUSE_QUERY_FAILED, exc, sql) from exc

    def query(
        self,
        sql: str,
        params: Mapping[str, Any] | None = None,
    ) -> list[dict[str, Any]]:
        try:
            result = self._client.query(sql, parameters=dict(params or {}))
        except Exception as exc:
            raise _query_error(ErrorCode.CLICKHOUSE_QUERY_FAILED, exc, sql) from exc
        columns = list(getattr(result, "column_names", ()) or ())
        rows = getattr(result, "result_rows", ()) or ()
        return [dict(zip(columns, row)) for row in rows]

    def ping(self) -> bool:
        try:
            self._client.command("SELECT 1")
            return True
        except Exception:
            return False

    def close(self) -> None:
        self._client.close()


class ClickHouseAdapter:
    name = "clickhouse"

    @staticmethod
    def connect(settings: DataSourceSettings) -> Connection:
        try:
            import clickhouse_connect
        except ImportError as exc:
            raise ObserveError(
                ErrorCode.STORAGE_DRIVER_MISSING,
                "缺少 clickhouse-connect，请安装 agent-observe[clickhouse]",
            ) from exc

        try:
            client = clickhouse_connect.get_client(
                host=settings.host,
                port=settings.port,
                username=settings.username,
                password=settings.password,
                database=settings.database,
                connect_timeout=settings.connect_timeout,
                send_receive_timeout=settings.query_timeout,
                **settings.extra,
            )
        except Exception as exc:
            raise ObserveError(
                ErrorCode.CLICKHOUSE_CONNECT_FAILED,
                f"连接 ClickHouse 失败: {exc}",
                detail={"host": settings.host, "port": settings.port},
            ) from exc
        return ClickHouseConnection(client)


class _PymysqlConnection:
    """pymysql 连接的薄封装（Doris / MySQL 共用 MySQL 协议）。"""

    query_error: ClassVar[ErrorCode] = ErrorCode.UNKNOWN

    def __init__(self, conn: Any) -> None:
        self._conn = conn

    def command(self, sql: str, params: Mapping[str, Any] | None = None) -> Any:
        try:
            with self._conn.cursor() as cursor:
                cursor.execute(sql, dict(params) or None)
                return cursor.rowcount
        except Exception as exc:
            raise _query_error(self.query_error, exc, sql) from exc

    def query(
        self,
        sql: str,
        params: Mapping[str, Any] | None = None,
    ) -> list[dict[str, Any]]:
        try:
            with self._conn.cursor() as cursor:
                cursor.execute(sql, dict(params) or None)
                columns = [item[0] for item in (cursor.description or ())]
                return [dict(zip(columns, row)) for row in cursor.fetchall()]
        except Exception as exc:
            raise _query_error(self.query_error, exc, sql) from exc

    def ping(self) -> bool:
        try:
            self._conn.ping(reconnect=False)
            return True
        except Exception:
            return False

    def close(self) -> None:
        self._conn.close()


class DorisConnection(_PymysqlConnection):
    query_error = ErrorCode.DORIS_QUERY_FAILED


class MySQLConnection(_PymysqlConnection):
    query_error = ErrorCode.MYSQL_QUERY_FAILED


def _pymysql_connect(
    settings: DataSourceSettings,
    *,
    label: str,
    connect_code: ErrorCode,
    extra_name: str,
) -> Any:
    try:
        import pymysql
    except ImportError as exc:
        raise ObserveError(
            ErrorCode.STORAGE_DRIVER_MISSING,
            f"缺少 pymysql，请安装 agent-observe[{extra_name}]",
        ) from exc

    try:
        conn = pymysql.connect(
            host=settings.host,
            port=settings.port,
            user=settings.username,
            password=settings.password,
            database=settings.database,
            connect_timeout=settings.connect_timeout,
            read_timeout=settings.query_timeout,
            autocommit=True,
            charset="utf8mb4",
            **settings.extra,
        )
    except Exception as exc:
        raise ObserveError(
            connect_code,
            f"连接 {label} 失败: {exc}",
            detail={"host": settings.host, "port": settings.port},
        ) from exc
    return conn


class DorisAdapter:
    name = "doris"

    @staticmethod
    def connect(settings: DataSourceSettings) -> Connection:
        return DorisConnection(
            _pymysql_connect(
                settings,
                label="Doris",
                connect_code=ErrorCode.DORIS_CONNECT_FAILED,
                extra_name="doris",
            )
        )


class MySQLAdapter:
    name = "mysql"

    @staticmethod
    def connect(settings: DataSourceSettings) -> Connection:
        return MySQLConnection(
            _pymysql_connect(
                settings,
                label="MySQL",
                connect_code=ErrorCode.MYSQL_CONNECT_FAILED,
                extra_name="mysql",
            )
        )


class _PostgresConnection:
    """psycopg（3 或 2）连接的薄封装（PostgreSQL / GaussDB 共用）。"""

    query_error: ClassVar[ErrorCode] = ErrorCode.UNKNOWN

    def __init__(self, conn: Any) -> None:
        self._conn = conn

    def command(self, sql: str, params: Mapping[str, Any] | None = None) -> Any:
        try:
            with self._conn.cursor() as cursor:
                cursor.execute(sql, dict(params) or None)
                return cursor.rowcount
        except Exception as exc:
            raise _query_error(self.query_error, exc, sql) from exc

    def query(
        self,
        sql: str,
        params: Mapping[str, Any] | None = None,
    ) -> list[dict[str, Any]]:
        try:
            with self._conn.cursor() as cursor:
                cursor.execute(sql, dict(params) or None)
                columns = [item[0] for item in (cursor.description or ())]
                return [dict(zip(columns, row)) for row in cursor.fetchall()]
        except Exception as exc:
            raise _query_error(self.query_error, exc, sql) from exc

    def ping(self) -> bool:
        try:
            with self._conn.cursor() as cursor:
                cursor.execute("SELECT 1")
            return True
        except Exception:
            return False

    def close(self) -> None:
        self._conn.close()


class PostgresConnection(_PostgresConnection):
    query_error = ErrorCode.POSTGRESQL_QUERY_FAILED


class GaussDBConnection(_PostgresConnection):
    query_error = ErrorCode.GAUSSDB_QUERY_FAILED


def _postgres_connect(
    settings: DataSourceSettings,
    *,
    label: str,
    connect_code: ErrorCode,
    extra_name: str,
    prefer_psycopg2: bool = False,
) -> Any:
    order = ("psycopg2", "psycopg") if prefer_psycopg2 else ("psycopg", "psycopg2")
    module: Any = None
    tried: list[str] = []
    for driver in order:
        try:
            module = importlib.import_module(driver)
            break
        except ImportError:
            tried.append(driver)
    if module is None:
        raise ObserveError(
            ErrorCode.STORAGE_DRIVER_MISSING,
            f"缺少 PostgreSQL 驱动，请安装 agent-observe[{extra_name}]",
            detail={"tried": tried},
        )

    try:
        conn = module.connect(
            host=settings.host,
            port=settings.port,
            user=settings.username,
            password=settings.password,
            dbname=settings.database,
            connect_timeout=max(1, int(round(settings.connect_timeout))),
            **settings.extra,
        )
        conn.autocommit = True
    except Exception as exc:
        raise ObserveError(
            connect_code,
            f"连接 {label} 失败: {exc}",
            detail={"host": settings.host, "port": settings.port},
        ) from exc
    return conn


class PostgresAdapter:
    name = "postgresql"

    @staticmethod
    def connect(settings: DataSourceSettings) -> Connection:
        return PostgresConnection(
            _postgres_connect(
                settings,
                label="PostgreSQL",
                connect_code=ErrorCode.POSTGRESQL_CONNECT_FAILED,
                extra_name="postgresql",
            )
        )


class GaussDBAdapter:
    """GaussDB 优先使用 psycopg2（openGauss 生态兼容性更好）。"""

    name = "gaussdb"

    @staticmethod
    def connect(settings: DataSourceSettings) -> Connection:
        return GaussDBConnection(
            _postgres_connect(
                settings,
                label="GaussDB",
                connect_code=ErrorCode.GAUSSDB_CONNECT_FAILED,
                extra_name="gaussdb",
                prefer_psycopg2=True,
            )
        )


def register_builtin_adapters() -> None:
    """幂等注册内置适配器。"""

    for adapter in (
        ClickHouseAdapter(),
        DorisAdapter(),
        MySQLAdapter(),
        PostgresAdapter(),
        GaussDBAdapter(),
    ):
        if adapter.name not in available_adapters():
            register_adapter(adapter)


__all__ = [
    "ClickHouseAdapter",
    "ClickHouseConnection",
    "DorisAdapter",
    "DorisConnection",
    "GaussDBAdapter",
    "GaussDBConnection",
    "MySQLAdapter",
    "MySQLConnection",
    "PostgresAdapter",
    "PostgresConnection",
    "register_builtin_adapters",
]
