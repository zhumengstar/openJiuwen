"""存储公共层：方言、模型、连接池、DDL 与迁移。"""

from .adapters import register_builtin_adapters
from .connection import (
    Connection,
    ConnectionPool,
    DriverAdapter,
    available_adapters,
    get_adapter,
    register_adapter,
)
from .dialect import (
    Capability,
    ClickHouseDialect,
    Dialect,
    DorisDialect,
    GaussDBDialect,
    MySQLDialect,
    PostgresDialect,
    available_dialects,
    get_dialect,
)
from .models import (
    EvalSample,
    EventRecord,
    MetricPoint,
    RowModel,
    ScoreRecord,
    SpanRecord,
    TraceRecord,
)

register_builtin_adapters()

__all__ = [
    "Capability",
    "Connection",
    "ConnectionPool",
    "Dialect",
    "DriverAdapter",
    "EvalSample",
    "EventRecord",
    "GaussDBDialect",
    "MetricPoint",
    "MySQLDialect",
    "PostgresDialect",
    "RowModel",
    "ScoreRecord",
    "SpanRecord",
    "TraceRecord",
    "available_adapters",
    "available_dialects",
    "get_adapter",
    "get_dialect",
    "register_adapter",
    "register_builtin_adapters",
]
