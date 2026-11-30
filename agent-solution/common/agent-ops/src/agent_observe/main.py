"""FastAPI 进程启动入口：创建 app、中间件、lifespan、挂载 api/ 路由。"""

from __future__ import annotations

from contextlib import asynccontextmanager
from typing import AsyncIterator

from fastapi import FastAPI

from . import __version__
from .api import RequestContextMiddleware, api_router, install_error_handlers
from .common.config import Settings, load_settings
from .common.log import configure_logging, get_logger
from .storage.connection import ConnectionPool, DriverAdapter, get_adapter

logger = get_logger(__name__)


@asynccontextmanager
async def _lifespan(application: FastAPI) -> AsyncIterator[None]:
    """启动时建立连接池，关闭时释放；存储不可用不阻塞进程启动。"""

    settings: Settings = application.state.settings
    datasource = settings.storage.datasource()
    adapter = application.state.adapter or get_adapter(datasource.dialect)
    pool = ConnectionPool(datasource, adapter=adapter)
    application.state.pool = pool
    logger.info(
        "服务启动",
        extra={
            "env": settings.env,
            "dialect": datasource.dialect,
            "api_prefix": settings.server.api_prefix,
        },
    )
    logger.debug("生效配置", extra={"config": settings.snapshot()})
    try:
        yield
    finally:
        pool.close()
        application.state.pool = None
        logger.info("服务已停止")


def create_app(
    settings: Settings | None = None,
    *,
    adapter: DriverAdapter | None = None,
) -> FastAPI:
    """构造应用；settings 为空时从配置文件加载，adapter 仅用于替换驱动。"""

    resolved = settings or load_settings()
    configure_logging(
        resolved.logging.level,
        json_output=resolved.logging.format == "json",
    )
    application = FastAPI(
        title="Agent Observe API",
        version=__version__,
        lifespan=_lifespan,
        openapi_tags=[
            {"name": "system", "description": "健康与就绪探针"},
            {"name": "traces", "description": "轨迹查询"},
        ],
    )
    application.state.settings = resolved
    application.state.adapter = adapter
    application.state.pool = None

    application.add_middleware(RequestContextMiddleware)
    install_error_handlers(application)
    application.include_router(api_router, prefix=resolved.server.api_prefix)
    return application


def __getattr__(name: str) -> object:
    """惰性构造 app：导入模块不加载配置，uvicorn agent_observe.main:app 仍可用。"""

    if name != "app":
        raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
    application = create_app()
    globals()["app"] = application
    return application


__all__ = ["app", "create_app"]
