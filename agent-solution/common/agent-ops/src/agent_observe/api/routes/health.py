"""系统探针：健康检查与就绪检查。"""

from __future__ import annotations

from fastapi import APIRouter, Depends, Request

from ... import __version__
from ...common.config import Settings
from ...common.errors import ErrorCode, ObserveError
from ...storage.connection import ConnectionPool
from ..deps import get_pool, get_settings
from ..schemas import HealthOut, ReadyOut

router = APIRouter(tags=["system"])


@router.get("/health", response_model=HealthOut, summary="存活探针")
def health(
    request: Request,
    settings: Settings = Depends(get_settings),
) -> HealthOut:
    """只反映进程与配置状态：连接池未就绪也不影响存活判定。"""

    pool: ConnectionPool | None = getattr(request.app.state, "pool", None)
    return HealthOut(
        status="ok",
        version=__version__,
        env=settings.env,
        dialect=pool.dialect if pool is not None else settings.storage.default_source,
        pool_size=pool.size if pool is not None else 0,
        idle=pool.idle if pool is not None else 0,
    )


@router.get("/readyz", response_model=ReadyOut, summary="就绪探针")
def readyz(pool: ConnectionPool = Depends(get_pool)) -> ReadyOut:
    with pool.acquire() as conn:
        if not conn.ping():
            raise ObserveError(
                ErrorCode.UNKNOWN,
                f"存储不可用: {pool.dialect}",
            )
    return ReadyOut(status="ready", dialect=pool.dialect)


__all__ = ["router"]
