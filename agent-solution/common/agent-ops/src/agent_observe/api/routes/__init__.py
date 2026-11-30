"""路由聚合：统一挂载到 API 前缀下。"""

from __future__ import annotations

from fastapi import APIRouter

from .health import router as health_router
from .traces import router as traces_router

api_router = APIRouter()
api_router.include_router(health_router)
api_router.include_router(traces_router)

__all__ = ["api_router"]
