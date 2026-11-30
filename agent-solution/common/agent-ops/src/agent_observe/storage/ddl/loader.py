"""DDL 模板加载：把 schema.sql 渲染为可执行语句列表。"""

from __future__ import annotations

import re
from pathlib import Path
from string import Template
from typing import Any, Mapping

from ...common.errors import ErrorCode, ObserveError

DDL_ROOT = Path(__file__).resolve().parent

_IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")


def render_sql(sql: str, variables: Mapping[str, Any]) -> str:
    """替换 ${var} 占位符；缺变量时报配置错误而非 KeyError。"""

    payload = {key: str(value) for key, value in variables.items()}
    try:
        return Template(sql).substitute(payload)
    except KeyError as exc:
        raise ObserveError(
            ErrorCode.CONFIG_INVALID,
            f"DDL 模板缺少变量: {exc}",
            detail={"available": sorted(payload)},
        ) from exc


def split_statements(sql: str) -> list[str]:
    """按分号切分语句，并剔除整行注释与空行。"""

    lines = [
        line
        for line in sql.splitlines()
        if line.strip() and not line.lstrip().startswith("--")
    ]
    joined = "\n".join(lines)
    return [item.strip() for item in joined.split(";") if item.strip()]


def load_sql_file(path: Path, variables: Mapping[str, Any]) -> list[str]:
    if not path.is_file():
        raise ObserveError(
            ErrorCode.DDL_NOT_FOUND,
            f"SQL 文件不存在: {path}",
            detail={"path": str(path)},
        )
    return split_statements(render_sql(path.read_text(encoding="utf-8"), variables))


def schema_path(dialect: str) -> Path:
    return DDL_ROOT / dialect / "schema.sql"


def load_schema(dialect: str, *, table_prefix: str, ttl_days: int) -> list[str]:
    """加载指定方言的基线 schema（幂等建表）。"""

    if table_prefix and not _IDENTIFIER.match(table_prefix):
        raise ObserveError(ErrorCode.CONFIG_INVALID, f"非法表前缀: {table_prefix!r}")
    return load_sql_file(
        schema_path(dialect),
        {"prefix": table_prefix, "ttl_days": int(ttl_days)},
    )


__all__ = [
    "DDL_ROOT",
    "load_schema",
    "load_sql_file",
    "render_sql",
    "schema_path",
    "split_statements",
]
