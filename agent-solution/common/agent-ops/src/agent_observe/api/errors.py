"""统一异常处理：把平台异常与参数校验异常翻译为固定错误载荷。"""

from __future__ import annotations

import logging

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from ..common.context import try_current
from ..common.errors import ErrorCode, ObserveError

logger = logging.getLogger(__name__)

_HTTP_ERROR_CODES: dict[int, ErrorCode] = {
    400: ErrorCode.INVALID_ARGUMENT,
    401: ErrorCode.UNAUTHORIZED,
    403: ErrorCode.FORBIDDEN,
    404: ErrorCode.NOT_FOUND,
    405: ErrorCode.UNSUPPORTED_OPERATION,
    409: ErrorCode.CONFLICT,
}


def _trace_id(request: Request) -> str | None:
    ctx = try_current()
    if ctx is not None:
        return ctx.trace_id
    return getattr(request.state, "trace_id", None)


def _json(exc: ObserveError, request: Request) -> JSONResponse:
    return JSONResponse(
        status_code=exc.http_status,
        content=exc.to_payload(trace_id=_trace_id(request)),
    )


def install_error_handlers(app: FastAPI) -> None:
    """注册异常处理器；所有错误响应共享 {"error": {...}} 结构。"""

    @app.exception_handler(ObserveError)
    async def _handle_observe(request: Request, exc: ObserveError) -> JSONResponse:
        return _json(exc, request)

    @app.exception_handler(StarletteHTTPException)
    async def _handle_http_error(
        request: Request, exc: StarletteHTTPException
    ) -> JSONResponse:
        code = _HTTP_ERROR_CODES.get(exc.status_code, ErrorCode.UNKNOWN)
        payload = ObserveError(code, str(exc.detail)).to_payload(
            trace_id=_trace_id(request)
        )
        return JSONResponse(status_code=exc.status_code, content=payload)

    @app.exception_handler(RequestValidationError)
    async def _handle_validation(
        request: Request, exc: RequestValidationError
    ) -> JSONResponse:
        errors = [
            {
                "loc": ".".join(str(item) for item in err.get("loc", ())),
                "type": err.get("type", ""),
                "msg": err.get("msg", ""),
            }
            for err in exc.errors()
        ]
        return _json(
            ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                "请求参数校验失败",
                detail={"errors": errors},
            ),
            request,
        )

    @app.exception_handler(Exception)
    async def _handle_unexpected(request: Request, exc: Exception) -> JSONResponse:
        logger.error("未处理异常: %s", exc, exc_info=exc)
        return _json(ObserveError(ErrorCode.UNKNOWN, "服务内部错误"), request)


__all__ = ["install_error_handlers"]
