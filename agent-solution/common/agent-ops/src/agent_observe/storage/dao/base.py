"""DAO 基类：模板化 SQL 拼装 + 强制项目隔离。

约束：
- 所有查询强制追加 project_id 过滤，无法被调用方绕过；
- 列名/排序字段走白名单正则，值一律参数化；
- 表名 = table_prefix + 模型 table。
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from enum import Enum
from typing import Any, ClassVar, Mapping

from ...common.context import RequestContext, try_current
from ...common.errors import ErrorCode, ObserveError
from ..connection import Connection
from ..dialect import Dialect, get_dialect
from ..models import RowModel

_COLUMN = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_ORDER = re.compile(r"^([A-Za-z_][A-Za-z0-9_]*)(?:\s+(ASC|DESC))?$", re.IGNORECASE)
_NULL_OPS = frozenset({"IS NULL", "IS NOT NULL"})
_MULTI_OPS = frozenset({"IN", "NOT IN"})
OPERATORS = frozenset(
    {"=", "!=", ">", ">=", "<", "<=", "LIKE", "IN", "NOT IN", "IS NULL", "IS NOT NULL"}
)


def _dtype_of(value: Any) -> str:
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, int):
        return "int"
    if isinstance(value, float):
        return "float"
    if isinstance(value, datetime):
        return "datetime"
    return "string"


@dataclass(frozen=True)
class Condition:
    """单个过滤条件。"""

    column: str
    op: str = "="
    value: Any = None

    def __post_init__(self) -> None:
        op = " ".join(self.op.strip().upper().split())
        if op not in OPERATORS:
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                f"不支持的运算符: {self.op!r}",
                detail={"supported": sorted(OPERATORS)},
            )
        object.__setattr__(self, "op", op)

        if not _COLUMN.match(self.column):
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法列名: {self.column!r}")

        if op in _NULL_OPS:
            if self.value is not None:
                raise ObserveError(
                    ErrorCode.INVALID_ARGUMENT, f"{op} 不接受 value"
                )
            return

        if op in _MULTI_OPS:
            if isinstance(self.value, (str, bytes)) or not isinstance(self.value, Sequence):
                raise ObserveError(
                    ErrorCode.INVALID_ARGUMENT, f"{op} 需要非空序列"
                )
            if not self.value:
                raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"{op} 序列不能为空")
            return

        if self.value is None:
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT, f"运算符 {op} 需要 value"
            )


class BaseDAO:
    """单表 DAO 基类。"""

    table: ClassVar[str] = ""

    def __init__(
        self,
        connection: Connection,
        dialect: str | Dialect,
        *,
        table_prefix: str = "",
        context: RequestContext | None = None,
    ) -> None:
        if not self.table and not getattr(self, "table_override", ""):
            raise ObserveError(
                ErrorCode.MODEL_INVALID,
                f"{type(self).__name__} 未声明 table",
            )
        self._conn = connection
        self._dialect = get_dialect(dialect)
        self._prefix = table_prefix
        self._context = context

    # ---- 上下文与标识 ----
    @property
    def context(self) -> RequestContext:
        if self._context is not None:
            return self._context
        ctx = try_current()
        if ctx is None:
            raise ObserveError(
                ErrorCode.CONTEXT_MISSING,
                "DAO 未绑定请求上下文，无法确定 project_id",
            )
        return ctx

    @property
    def dialect(self) -> Dialect:
        return self._dialect

    @property
    def table_name(self) -> str:
        return f"{self._prefix}{self.table}"

    # ---- SQL 拼装 ----
    def _quoted_table(self) -> str:
        return self._dialect.quote(self.table_name)

    def _columns_sql(self, columns: Sequence[str] | None) -> str:
        if not columns:
            return "*"
        for column in columns:
            if not _COLUMN.match(column):
                raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法列名: {column!r}")
        return ", ".join(self._dialect.quote(column) for column in columns)

    def _render_conditions(
        self, conditions: Sequence[Condition]
    ) -> tuple[str, dict[str, Any]]:
        clauses: list[str] = []
        params: dict[str, Any] = {}
        for index, condition in enumerate(conditions):
            column = self._dialect.quote(condition.column)
            key = f"w{index}"
            if condition.op in _NULL_OPS:
                clauses.append(f"{column} {condition.op}")
                continue
            if condition.op in _MULTI_OPS:
                keys = []
                for position, item in enumerate(condition.value):
                    item_key = f"{key}_{position}"
                    params[item_key] = item
                    keys.append(
                        self._dialect.placeholder(item_key, _dtype_of(item))
                    )
                clauses.append(f"{column} {condition.op} ({', '.join(keys)})")
                continue
            params[key] = condition.value
            clauses.append(
                f"{column} {condition.op} "
                f"{self._dialect.placeholder(key, _dtype_of(condition.value))}"
            )
        return " AND ".join(clauses), params

    def _where_sql(
        self, conditions: Sequence[Condition] | None
    ) -> tuple[str, dict[str, Any]]:
        merged = list(conditions or [])
        merged.insert(0, Condition("project_id", "=", self.context.project_id))
        return self._render_conditions(merged)

    def _render_order(self, order_by: str | Sequence[str] | None) -> str:
        if not order_by:
            return ""
        items = [order_by] if isinstance(order_by, str) else list(order_by)
        rendered = []
        for item in items:
            match = _ORDER.match(item.strip())
            if not match:
                raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"非法排序项: {item!r}")
            column, direction = match.group(1), (match.group(2) or "ASC").upper()
            rendered.append(f"{self._dialect.quote(column)} {direction}")
        return ", ".join(rendered)

    def _select_sql(
        self,
        conditions: Sequence[Condition] | None,
        *,
        columns: Sequence[str] | None = None,
        order_by: str | Sequence[str] | None = None,
        limit: int | None = 100,
        offset: int = 0,
    ) -> tuple[str, dict[str, Any]]:
        sql = f"SELECT {self._columns_sql(columns)} FROM {self._quoted_table()}"
        where_sql, params = self._where_sql(conditions)
        if where_sql:
            sql += f" WHERE {where_sql}"
        order_sql = self._render_order(order_by)
        if order_sql:
            sql += f" ORDER BY {order_sql}"
        if limit is not None:
            sql += f" {self._dialect.limit_clause(limit, offset)}"
        return sql, params

    # ---- 写 ----
    def insert_batch(self, rows: Sequence[RowModel]) -> int:
        if not rows:
            return 0
        columns = rows[0].columns()
        for row in rows:
            if row.columns() != columns:
                raise ObserveError(
                    ErrorCode.INVALID_ARGUMENT, "批量写入的列不一致"
                )

        placeholders: list[str] = []
        params: dict[str, Any] = {}
        for row_index, row in enumerate(rows):
            values = row.to_row()
            for column in columns:
                key = f"p{row_index}_{column}"
                params[key] = values[column]
                placeholders.append(
                    self._dialect.placeholder(key, _dtype_of(values[column]))
                )

        columns_sql = ", ".join(self._dialect.quote(column) for column in columns)
        sql = (
            f"INSERT INTO {self._quoted_table()} ({columns_sql}) "
            f"VALUES ({', '.join(placeholders)})"
        )
        self._conn.command(sql, params)
        return len(rows)

    # ---- 读 ----
    def fetch(
        self,
        conditions: Sequence[Condition] | None = None,
        *,
        columns: Sequence[str] | None = None,
        order_by: str | Sequence[str] | None = None,
        limit: int | None = 100,
        offset: int = 0,
    ) -> list[dict[str, Any]]:
        sql, params = self._select_sql(
            conditions,
            columns=columns,
            order_by=order_by,
            limit=limit,
            offset=offset,
        )
        return self._conn.query(sql, params)

    def fetch_one(
        self,
        conditions: Sequence[Condition] | None = None,
        *,
        columns: Sequence[str] | None = None,
    ) -> dict[str, Any] | None:
        rows = self.fetch(conditions, columns=columns, limit=1)
        return rows[0] if rows else None

    def count(
        self,
        conditions: Sequence[Condition] | None = None,
    ) -> int:
        where_sql, params = self._where_sql(conditions)
        sql = (
            f"SELECT {self._dialect.count_expr()} AS cnt "
            f"FROM {self._quoted_table()}"
        )
        if where_sql:
            sql += f" WHERE {where_sql}"
        rows = self._conn.query(sql, params)
        if not rows:
            return 0
        row: Mapping[str, Any] = rows[0]
        value = row.get("cnt")
        return int(value or 0)

    def exists(
        self,
        conditions: Sequence[Condition] | None = None,
    ) -> bool:
        return self.count(conditions) > 0


__all__ = ["BaseDAO", "Condition", "OPERATORS"]
