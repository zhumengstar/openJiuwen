"""FastAPI 依赖：配置、连接池、连接与请求上下文。"""

from __future__ import annotations

from collections.abc import Iterator

from fastapi import Depends, Request

from ..common.config import Settings
from ..common.context import RequestContext, try_current
from ..common.errors import ErrorCode, ObserveError
from ..storage.connection import Connection, ConnectionPool


def get_settings(request: Request) -> Settings:
    """进程内共享的配置对象（启动阶段写入 app.state）。"""

    settings = getattr(request.app.state, "settings", None)
    if settings is None:
        raise ObserveError(ErrorCode.CONFIG_NOT_FOUND, "应用配置尚未初始化")
    return settings


def get_pool(request: Request) -> ConnectionPool:
    """进程内共享的连接池（lifespan 创建、关闭）。"""

    pool = getattr(request.app.state, "pool", None)
    if pool is None:
        raise ObserveError(
            ErrorCode.UNSUPPORTED_OPERATION, "存储连接池未就绪"
        )
    return pool


def get_connection(
    pool: ConnectionPool = Depends(get_pool),
) -> Iterator[Connection]:
    """从池中借出一条连接，请求结束后归还。"""

    with pool.acquire() as conn:
        yield conn


def get_context() -> RequestContext:
    """当前请求的租户上下文（由 RequestContextMiddleware 绑定）。"""

    ctx = try_current()
    if ctx is None:
        raise ObserveError(
            ErrorCode.UNAUTHORIZED, "缺少 X-Project-Id 请求头"
        )
    return ctx


__all__ = ["get_connection", "get_context", "get_pool", "get_settings"]
