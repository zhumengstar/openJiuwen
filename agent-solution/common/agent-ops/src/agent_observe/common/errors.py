"""错误码与统一异常。

错误码分段（6 位）：
- 1000xx 公共错误
- 1060xx ClickHouse
- 1061xx Doris
- 1062xx 指标
- 1063xx 评估
- 1064xx 存储基础设施（驱动/连接池/迁移/DDL）
- 1065xx 平台模型
- 1066xx 请求上下文与鉴权
- 1067xx MySQL
- 1068xx PostgreSQL
- 1069xx GaussDB
"""

from __future__ import annotations

from enum import IntEnum
from typing import Any


class ErrorCode(IntEnum):
    # ---- 公共 ----
    UNKNOWN = 100000
    INVALID_ARGUMENT = 100001
    NOT_FOUND = 100002
    CONFLICT = 100003
    CONFIG_INVALID = 100010
    CONFIG_NOT_FOUND = 100011
    UNSUPPORTED_OPERATION = 100012
    HTTP_REQUEST_FAILED = 100013

    # ---- ClickHouse ----
    CLICKHOUSE_CONNECT_FAILED = 106000
    CLICKHOUSE_QUERY_FAILED = 106001

    # ---- Doris ----
    DORIS_CONNECT_FAILED = 106100
    DORIS_QUERY_FAILED = 106101

    # ---- 指标 ----
    METRIC_DEFINITION_INVALID = 106200

    # ---- 评估 ----
    EVALUATOR_FAILED = 106300

    # ---- 存储基础设施 ----
    STORAGE_DRIVER_MISSING = 106400
    STORAGE_POOL_EXHAUSTED = 106401
    MIGRATION_CHECKSUM_MISMATCH = 106402
    MIGRATION_FAILED = 106403
    DDL_NOT_FOUND = 106404
    DIALECT_UNSUPPORTED = 106405

    # ---- 平台模型 ----
    MODEL_INVALID = 106500

    # ---- 请求上下文 ----
    CONTEXT_MISSING = 106600
    UNAUTHORIZED = 106601
    FORBIDDEN = 106602

    # ---- MySQL ----
    MYSQL_CONNECT_FAILED = 106700
    MYSQL_QUERY_FAILED = 106701

    # ---- PostgreSQL ----
    POSTGRESQL_CONNECT_FAILED = 106800
    POSTGRESQL_QUERY_FAILED = 106801

    # ---- GaussDB ----
    GAUSSDB_CONNECT_FAILED = 106900
    GAUSSDB_QUERY_FAILED = 106901


_HTTP_STATUS: dict[ErrorCode, int] = {
    ErrorCode.UNKNOWN: 500,
    ErrorCode.INVALID_ARGUMENT: 400,
    ErrorCode.NOT_FOUND: 404,
    ErrorCode.CONFLICT: 409,
    ErrorCode.CONFIG_INVALID: 500,
    ErrorCode.CONFIG_NOT_FOUND: 500,
    ErrorCode.UNSUPPORTED_OPERATION: 400,
    ErrorCode.HTTP_REQUEST_FAILED: 502,
    ErrorCode.CLICKHOUSE_CONNECT_FAILED: 503,
    ErrorCode.CLICKHOUSE_QUERY_FAILED: 500,
    ErrorCode.DORIS_CONNECT_FAILED: 503,
    ErrorCode.DORIS_QUERY_FAILED: 500,
    ErrorCode.METRIC_DEFINITION_INVALID: 400,
    ErrorCode.EVALUATOR_FAILED: 500,
    ErrorCode.STORAGE_DRIVER_MISSING: 500,
    ErrorCode.STORAGE_POOL_EXHAUSTED: 503,
    ErrorCode.MIGRATION_CHECKSUM_MISMATCH: 500,
    ErrorCode.MIGRATION_FAILED: 500,
    ErrorCode.DDL_NOT_FOUND: 500,
    ErrorCode.DIALECT_UNSUPPORTED: 400,
    ErrorCode.MODEL_INVALID: 400,
    ErrorCode.CONTEXT_MISSING: 400,
    ErrorCode.UNAUTHORIZED: 401,
    ErrorCode.FORBIDDEN: 403,
    ErrorCode.MYSQL_CONNECT_FAILED: 503,
    ErrorCode.MYSQL_QUERY_FAILED: 500,
    ErrorCode.POSTGRESQL_CONNECT_FAILED: 503,
    ErrorCode.POSTGRESQL_QUERY_FAILED: 500,
    ErrorCode.GAUSSDB_CONNECT_FAILED: 503,
    ErrorCode.GAUSSDB_QUERY_FAILED: 500,
}


class ObserveError(Exception):
    """平台统一异常：携带业务错误码与可序列化载荷。"""

    def __init__(
        self,
        code: ErrorCode,
        message: str,
        *,
        detail: dict[str, Any] | None = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.detail = detail or {}

    @property
    def name(self) -> str:
        return self.code.name

    @property
    def http_status(self) -> int:
        return _HTTP_STATUS.get(self.code, 500)

    def to_payload(self, trace_id: str | None = None) -> dict[str, Any]:
        return {
            "error": {
                "code": int(self.code),
                "name": self.code.name,
                "message": self.message,
                "detail": self.detail,
                "trace_id": trace_id,
            }
        }

    def __str__(self) -> str:
        return f"[{int(self.code)} {self.code.name}] {self.message}"


__all__ = ["ErrorCode", "ObserveError"]
