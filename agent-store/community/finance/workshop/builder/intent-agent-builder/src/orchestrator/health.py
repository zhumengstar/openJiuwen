"""/health 就绪语义：聚合进程与持久化依赖的就绪判定。

就绪判定覆盖：
- 进程：业务实例已装配到 AgentApp；
- 持久化依赖：Session State 存储可读写（持久化 Checkpointer 同一存储）；
- 受信通道（可选，决策 2）：provisioning token 已注入；未配置时 fail-closed，
  /health 非 200。

任一项不就绪返回非 200（503），不得把未就绪服务报告为可用。
返回体遵守公共安全约束：不含凭据、token 值与服务端绝对路径。
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable
from typing import Any

from fastapi.responses import JSONResponse
from finance_builder_base.contracts import sanitize_public_text

STATUS_HEALTHY = "healthy"
STATUS_NOT_READY = "not_ready"


class ReadinessProbe:
    """聚合进程、持久化依赖与受信通道（决策 2）的就绪探针。"""

    def __init__(
        self,
        *,
        agent_loaded: Callable[[], bool],
        persistence_ping: Callable[[], Awaitable[None]],
        token_provisioned: Callable[[], bool] | None = None,
    ) -> None:
        self._agent_loaded = agent_loaded
        self._persistence_ping = persistence_ping
        self._token_provisioned = token_provisioned

    async def check(self) -> tuple[bool, dict[str, Any]]:
        checks: dict[str, str] = {}
        checks["process"] = "ok" if self._agent_loaded() else "agent_not_loaded"
        try:
            await self._persistence_ping()
            checks["persistence"] = "ok"
        except Exception as exc:
            checks["persistence"] = sanitize_public_text(f"unavailable: {type(exc).__name__}")
        if self._token_provisioned is not None:
            # 受信通道 fail-closed：provisioning token 未配置即未就绪。
            checks["trusted_channel"] = "ok" if self._token_provisioned() else "token_not_configured"
        ready = all(value == "ok" for value in checks.values())
        return ready, checks


def install_health_route(agent_app: Any, probe: ReadinessProbe) -> None:
    """将就绪语义装配到 AgentApp 的 /health（覆盖 openjiuwen 默认恒 200 实现）。

    已按 ``openjiuwen-runtime-service==0.1.0`` 源码核验：BaseApp 与 AgentApp
    各自注册的 /health 均返回 200，移除后挂载聚合就绪判定。
    """
    routes = agent_app.app.routes
    for route in list(routes):
        if getattr(route, "path", None) == "/health":
            routes.remove(route)

    @agent_app.app.get("/health")
    async def health() -> JSONResponse:
        ready, checks = await probe.check()
        body = {
            "status": STATUS_HEALTHY if ready else STATUS_NOT_READY,
            "app": agent_app.app_name,
            "version": agent_app.version,
            "checks": checks,
        }
        return JSONResponse(content=body, status_code=200 if ready else 503)
