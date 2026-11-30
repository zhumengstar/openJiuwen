"""SQL 方言：把 ClickHouse / Doris / MySQL / PostgreSQL / GaussDB 的能力差异收敛到统一抽象。

上层（DAO / 迁移 / 指标）只依赖 Dialect 接口，不出现任何方言分支。
"""

from __future__ import annotations

import re
from abc import ABC, abstractmethod
from enum import Enum
from typing import ClassVar

from ..common.errors import ErrorCode, ObserveError

_IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_JSON_PATH = re.compile(r"^[A-Za-z0-9_.\-]+$")
_TIME_UNITS = ("minute", "hour", "day", "week", "month")


class Capability(str, Enum):
    """方言能力位；业务侧通过 supports() 判断，而非按方言名硬编码。"""

    TTL = "ttl"
    REPLACING_MERGE_TREE = "replacing_merge_tree"
    UNIQUE_KEY = "unique_key"
    MATERIALIZED_VIEW = "materialized_view"
    WINDOW_FUNCTION = "window_function"
    APPROX_DISTINCT = "approx_distinct"
    ASYNC_INSERT = "async_insert"
    DELETE = "delete"
    JSON_EXTRACT = "json_extract"


class Dialect(ABC):
    """方言基类。"""

    name: ClassVar[str] = ""
    quote_char: ClassVar[str] = "`"
    capabilities: ClassVar[frozenset[Capability]] = frozenset()

    def supports(self, capability: Capability) -> bool:
        return capability in self.capabilities

    # ---- 通用实现 ----
    def quote(self, identifier: str) -> str:
        """安全引用标识符（支持 db.table 与表前缀），拒绝非法字符。"""

        parts = identifier.split(".")
        if not parts or any(not _IDENTIFIER.match(part) for part in parts):
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                f"非法标识符: {identifier!r}",
            )
        return ".".join(
            f"{self.quote_char}{part}{self.quote_char}" for part in parts
        )

    def count_expr(self, column: str = "*") -> str:
        return f"COUNT({column})"

    # ---- 方言差异点 ----
    @abstractmethod
    def placeholder(self, name: str, dtype: str = "string") -> str:
        """返回命名参数占位符。"""

    @abstractmethod
    def time_bucket(self, column: str, unit: str) -> str:
        """时间分桶表达式，unit ∈ minute/hour/day/week/month。"""

    @abstractmethod
    def limit_clause(self, limit: int, offset: int = 0) -> str:
        """LIMIT 子句。"""

    @abstractmethod
    def json_extract(self, column: str, path: str) -> str:
        """JSON 字段取值（返回字符串）。"""


def _check_limit(limit: int, offset: int) -> None:
    if not isinstance(limit, int) or isinstance(limit, bool) or limit <= 0:
        raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"limit 必须为正整数: {limit!r}")
    if not isinstance(offset, int) or isinstance(offset, bool) or offset < 0:
        raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"offset 必须为非负整数: {offset!r}")


def _check_unit(unit: str) -> str:
    normalized = unit.strip().lower()
    if normalized not in _TIME_UNITS:
        raise ObserveError(
            ErrorCode.INVALID_ARGUMENT,
            f"不支持的时间粒度: {unit!r}",
            detail={"supported": list(_TIME_UNITS)},
        )
    return normalized


def _check_path(path: str) -> str:
    normalized = path.strip()
    if not normalized or not _JSON_PATH.match(normalized):
        raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法 JSON 路径: {path!r}")
    return normalized


class ClickHouseDialect(Dialect):
    name = "clickhouse"
    capabilities = frozenset(
        {
            Capability.TTL,
            Capability.REPLACING_MERGE_TREE,
            Capability.MATERIALIZED_VIEW,
            Capability.WINDOW_FUNCTION,
            Capability.APPROX_DISTINCT,
            Capability.ASYNC_INSERT,
            Capability.DELETE,
            Capability.JSON_EXTRACT,
        }
    )

    _DTYPE: ClassVar[dict[str, str]] = {
        "string": "String",
        "int": "Int64",
        "float": "Float64",
        "bool": "Bool",
        "datetime": "DateTime64(3)",
    }

    def placeholder(self, name: str, dtype: str = "string") -> str:
        if not _IDENTIFIER.match(name):
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法参数名: {name!r}")
        try:
            click_type = self._DTYPE[dtype]
        except KeyError as exc:
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                f"不支持的参数类型: {dtype!r}",
                detail={"supported": sorted(self._DTYPE)},
            ) from exc
        return f"{{{name}:{click_type}}}"

    def count_expr(self, column: str = "*") -> str:
        return "count()"

    def time_bucket(self, column: str, unit: str) -> str:
        normalized = _check_unit(unit)
        if normalized == "week":
            return f"toStartOfWeek({column})"
        if normalized == "month":
            return f"toStartOfMonth({column})"
        return f"toStartOfInterval({column}, INTERVAL 1 {normalized.upper()})"

    def limit_clause(self, limit: int, offset: int = 0) -> str:
        _check_limit(limit, offset)
        if offset:
            return f"LIMIT {limit} OFFSET {offset}"
        return f"LIMIT {limit}"

    def json_extract(self, column: str, path: str) -> str:
        return f"JSONExtractString({column}, '{_check_path(path)}')"


class DorisDialect(Dialect):
    name = "doris"
    capabilities = frozenset(
        {
            Capability.UNIQUE_KEY,
            Capability.MATERIALIZED_VIEW,
            Capability.WINDOW_FUNCTION,
            Capability.APPROX_DISTINCT,
            Capability.DELETE,
            Capability.JSON_EXTRACT,
        }
    )

    def placeholder(self, name: str, dtype: str = "string") -> str:
        if not _IDENTIFIER.match(name):
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法参数名: {name!r}")
        return f"%({name})s"

    def time_bucket(self, column: str, unit: str) -> str:
        return f"date_trunc({column}, '{_check_unit(unit)}')"

    def limit_clause(self, limit: int, offset: int = 0) -> str:
        _check_limit(limit, offset)
        if offset:
            return f"LIMIT {offset}, {limit}"
        return f"LIMIT {limit}"

    def json_extract(self, column: str, path: str) -> str:
        return f"get_json_string({column}, '$.{_check_path(path)}')"


class MySQLDialect(Dialect):
    """MySQL / MariaDB：与 Doris 同为 MySQL 协议，但无 OLAP 建表语法。

    时间分桶里 DATE_FORMAT 的 `%` 与 pymysql 的 `%(name)s` 插值符冲突，
    因此模板中的字面量百分号必须写成 `%%`。
    """

    name = "mysql"
    capabilities = frozenset(
        {
            Capability.UNIQUE_KEY,
            Capability.WINDOW_FUNCTION,
            Capability.DELETE,
            Capability.JSON_EXTRACT,
        }
    )

    def placeholder(self, name: str, dtype: str = "string") -> str:
        if not _IDENTIFIER.match(name):
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法参数名: {name!r}")
        return f"%({name})s"

    def time_bucket(self, column: str, unit: str) -> str:
        normalized = _check_unit(unit)
        if normalized == "minute":
            return f"DATE_FORMAT({column}, '%%Y-%%m-%%d %%H:%%i:00')"
        if normalized == "hour":
            return f"DATE_FORMAT({column}, '%%Y-%%m-%%d %%H:00:00')"
        if normalized == "day":
            return f"DATE({column})"
        if normalized == "week":
            return f"DATE_SUB(DATE({column}), INTERVAL WEEKDAY({column}) DAY)"
        return f"DATE_FORMAT({column}, '%%Y-%%m-01')"

    def limit_clause(self, limit: int, offset: int = 0) -> str:
        _check_limit(limit, offset)
        if offset:
            return f"LIMIT {offset}, {limit}"
        return f"LIMIT {limit}"

    def json_extract(self, column: str, path: str) -> str:
        return f"JSON_UNQUOTE(JSON_EXTRACT({column}, '$.{_check_path(path)}'))"


class PostgresDialect(Dialect):
    """PostgreSQL：双引号标识符、date_trunc(unit, col)、`#>>` 取 JSON 文本。"""

    name = "postgresql"
    quote_char = '"'
    capabilities = frozenset(
        {
            Capability.UNIQUE_KEY,
            Capability.MATERIALIZED_VIEW,
            Capability.WINDOW_FUNCTION,
            Capability.APPROX_DISTINCT,
            Capability.DELETE,
            Capability.JSON_EXTRACT,
        }
    )

    def placeholder(self, name: str, dtype: str = "string") -> str:
        if not _IDENTIFIER.match(name):
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法参数名: {name!r}")
        return f"%({name})s"

    def time_bucket(self, column: str, unit: str) -> str:
        return f"date_trunc('{_check_unit(unit)}', {column})"

    def limit_clause(self, limit: int, offset: int = 0) -> str:
        _check_limit(limit, offset)
        if offset:
            return f"LIMIT {limit} OFFSET {offset}"
        return f"LIMIT {limit}"

    def json_extract(self, column: str, path: str) -> str:
        return f"{column} #>> '{{{_check_path(path).replace('.', ',')}}}'"


class GaussDBDialect(PostgresDialect):
    """GaussDB（PostgreSQL 兼容模式）：语法与 PG 一致，仅方言名不同。"""

    name = "gaussdb"


_DIALECTS: dict[str, Dialect] = {
    ClickHouseDialect.name: ClickHouseDialect(),
    DorisDialect.name: DorisDialect(),
    GaussDBDialect.name: GaussDBDialect(),
    MySQLDialect.name: MySQLDialect(),
    PostgresDialect.name: PostgresDialect(),
}


def available_dialects() -> tuple[str, ...]:
    return tuple(sorted(_DIALECTS))


def get_dialect(name: str | Dialect) -> Dialect:
    if isinstance(name, Dialect):
        return name
    key = str(name).strip().lower()
    try:
        return _DIALECTS[key]
    except KeyError as exc:
        raise ObserveError(
            ErrorCode.DIALECT_UNSUPPORTED,
            f"不支持的方言: {name!r}",
            detail={"supported": list(available_dialects())},
        ) from exc


__all__ = [
    "Capability",
    "ClickHouseDialect",
    "Dialect",
    "DorisDialect",
    "GaussDBDialect",
    "MySQLDialect",
    "PostgresDialect",
    "available_dialects",
    "get_dialect",
]
