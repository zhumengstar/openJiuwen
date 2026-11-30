"""统一错误合同。

401 认证 / 403 权限 / 404 不泄露 / 409 冲突(含 retry_safe) / 422 严格 schema / 503 依赖未就绪。
业务拒绝不能被监控当 5xx；异常不能统一返回 200+空列表。
"""

from __future__ import annotations

from typing import Any

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse


class AppError(Exception):
    """业务错误基类：携带稳定 code 与 HTTP 状态。"""

    status_code = 400
    code = "error"

    def __init__(self, message: str = "", *, detail: dict[str, Any] | None = None) -> None:
        super().__init__(message or self.code)
        self.message = message or self.code
        self.detail = detail or {}


class AuthError(AppError):
    status_code = 401
    code = "unauthorized"


class ForbiddenError(AppError):
    status_code = 403
    code = "forbidden"


class NotFoundError(AppError):
    status_code = 404
    code = "not_found"

    def __init__(self, message: str = "resource not found") -> None:
        # 不泄露对象是否存在：统一文案
        super().__init__(message)


class ConflictError(AppError):
    status_code = 409
    code = "conflict"

    def __init__(self, message: str = "", *, retry_safe: bool = False, **detail: Any) -> None:
        payload = {"retry_safe": retry_safe, **detail}
        super().__init__(message, detail=payload)


class UnprocessableEntityError(AppError):
    status_code = 422
    code = "unprocessable"


class DependencyError(AppError):
    status_code = 503
    code = "dependency_unavailable"


def _record_error_metric(status_code: int) -> None:
    """错误分层埋点（401/403/422/5xx）接真实出口。

    独立短事务写计数：埋点失败不影响错误响应本身（静默，不掩盖原始错误）。
    """
    try:
        from datetime import UTC, datetime

        from app.db.base import session_scope
        from app.services.metrics import M_5XX, M_401, M_403, M_422, incr

        name = {401: M_401, 403: M_403, 422: M_422}.get(status_code) or (M_5XX if status_code >= 500 else None)
        if name is None:
            return
        with session_scope() as session:
            incr(session, name, now=datetime.now(UTC))
    except Exception:  # noqa: BLE001 - 埋点不掩盖业务错误
        pass


def install_error_handlers(app: FastAPI) -> None:
    @app.exception_handler(AppError)
    async def _app_error(_: Request, exc: AppError) -> JSONResponse:
        _record_error_metric(exc.status_code)
        return JSONResponse(
            status_code=exc.status_code,
            content={"error": exc.code, "message": exc.message, **({} if not exc.detail else {"detail": exc.detail})},
        )

    @app.exception_handler(HTTPException)
    async def _http_error(_: Request, exc: HTTPException) -> JSONResponse:
        _record_error_metric(exc.status_code)
        return JSONResponse(
            status_code=exc.status_code,
            content={"error": "http_error", "message": str(exc.detail)},
        )
