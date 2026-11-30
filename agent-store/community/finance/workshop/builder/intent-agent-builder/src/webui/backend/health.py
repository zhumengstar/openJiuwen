"""/health 就绪语义：进程与本地依赖可访问判定（L2 §4）。

就绪判定覆盖：进程装配完成、状态目录可访问、共享工作区根目录可访问；
不探测 Orchestrator 连通性（不可用时由编排调用返回可重试错误，L1 §3.7）。

返回体公共安全：不含凭据与服务端绝对路径（FEAT-001 VER-002）。
"""

from __future__ import annotations

import os

from fastapi import FastAPI
from fastapi.responses import JSONResponse

STATUS_HEALTHY = "healthy"
STATUS_NOT_READY = "not_ready"


def _dir_accessible(path: str) -> bool:
    """目录存在且可读写（不创建、不回显路径）。"""
    try:
        return os.path.isdir(path) and os.access(path, os.R_OK | os.W_OK)
    except OSError:
        return False


class ReadinessProbe:
    """聚合进程与本地目录依赖的就绪探针（同步检查，无外部调用）。"""

    def __init__(self, *, state_root: str, workspace_root: str) -> None:
        self._state_root = state_root
        self._workspace_root = workspace_root

    def check(self) -> tuple[bool, dict[str, str]]:
        checks: dict[str, str] = {
            "process": "ok",
            "state_root": "ok" if _dir_accessible(self._state_root) else "unavailable",
            "workspace_root": ("ok" if _dir_accessible(self._workspace_root) else "unavailable"),
        }
        ready = all(value == "ok" for value in checks.values())
        return ready, checks


def install_health_route(app: FastAPI, probe: ReadinessProbe) -> None:
    """将就绪语义装配到 /health；任一项不就绪返回 503。"""

    @app.get("/health")
    async def health() -> JSONResponse:
        ready, checks = probe.check()
        body = {
            "status": STATUS_HEALTHY if ready else STATUS_NOT_READY,
            "checks": checks,
        }
        return JSONResponse(content=body, status_code=200 if ready else 503)
