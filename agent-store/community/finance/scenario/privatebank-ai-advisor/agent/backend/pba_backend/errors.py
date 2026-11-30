# -*- coding: utf-8 -*-
"""统一错误合同（REQ-0069）：code/message/request_id/retryable/details_safe。"""
from __future__ import annotations

import uuid
from typing import Any

from fastapi import Request
from fastapi.responses import JSONResponse


class PBAError(Exception):
    status_code = 500
    code = "internal_error"

    def __init__(self, message: str, *, retryable: bool = False, details: dict[str, Any] | None = None):
        super().__init__(message)
        self.message = message
        self.retryable = retryable
        self.details = details or {}


class UnauthorizedError(PBAError):
    status_code = 401
    code = "unauthorized"


class ForbiddenError(PBAError):
    status_code = 403
    code = "forbidden"


class NotFoundError(PBAError):
    status_code = 404
    code = "not_found"


class ConflictError(PBAError):
    status_code = 409
    code = "state_conflict"


class ValidationError(PBAError):
    status_code = 422
    code = "schema_validation_error"


class NonFiniteNumberError(ValidationError):
    """R38/W3：请求携带 NaN/±Inf 等非有限数（HTTP JSON 解析层收口）。"""

    code = "nonfinite_input"


class DependencyUnavailableError(PBAError):
    status_code = 503
    code = "dependency_unavailable"

    def __init__(self, message: str, dependency: str):
        super().__init__(message, retryable=True, details={"dependency": dependency})


def error_body(err: PBAError, request_id: str) -> dict[str, Any]:
    return {
        "code": err.code,
        "message": err.message,
        "request_id": request_id,
        "retryable": err.retryable,
        "details_safe": err.details,
    }


async def pba_error_handler(request: Request, exc: PBAError) -> JSONResponse:
    request_id = str(request.headers.get("x-request-id") or uuid.uuid4())
    return JSONResponse(status_code=exc.status_code, content=error_body(exc, request_id))
