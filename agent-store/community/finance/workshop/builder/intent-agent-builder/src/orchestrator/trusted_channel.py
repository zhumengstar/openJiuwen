"""受信通道鉴权（决策 2）：loopback + 部署级共享 provisioning token。

- Runtime 拉起 Agent 进程时经环境变量注入 provisioning token；装配时经
  ``resolve_provisioning_token`` 读取（值绝不进入 YAML、日志、消息或事件）；
- ``TrustedChannelMiddleware`` 是纯 ASGI 中间件，挂在 AgentApp 与 A2A 服务端的
  FastAPI 实例上（挂点已按 ``openjiuwen-runtime-service==0.1.0`` 与
  ``openjiuwen==0.1.16`` 源码核验：``AgentApp.app``/``A2AServer.build_app()``
  均为标准 FastAPI，``add_middleware`` 在服务启动前生效）；
- 受信入口（/query、A2A JSON-RPC、/reset_conversation 等）必须携带
  ``Authorization: Bearer <token>``；缺失或错误一律 401；token 未配置时
  fail-closed——视为未就绪，受信入口一律 503；
- 豁免路径仅 ``/health``（聚合就绪状态）与 A2A AgentCard（协议发现）；
- token 比较使用 ``hmac.compare_digest``；token 值绝不写入响应、日志或异常；
  鉴权通过后立即从 ASGI scope 剥离 ``Authorization`` 头——下游框架（a2a-sdk
  DEBUG 日志会回显请求头）与业务代码永远看不到 token。
"""

from __future__ import annotations

import hmac
import json
import os
from typing import Any

from orchestrator.config import OrchestratorDeploymentConfig

#: 无鉴权豁免路径：/health 只返回聚合状态；AgentCard 是 a2a-sdk 协议发现入口。
EXEMPT_HEALTH = "/health"
EXEMPT_AGENT_CARD = "/.well-known/agent-card.json"


def resolve_provisioning_token(
    config: OrchestratorDeploymentConfig,
    *,
    environ: dict[str, str] | None = None,
) -> str | None:
    """从配置声明的环境变量读取 provisioning token；未配置返回 None（fail-closed）。"""
    env = os.environ if environ is None else environ
    value = env.get(config.trusted_channel.token_env)
    if value is None or not value.strip():
        return None
    return value


class TrustedChannelMiddleware:
    """受信通道 ASGI 校验中间件（纯 ASGI 协议，不依赖 FastAPI 请求对象）。

    - 豁免路径（/health、AgentCard）直接放行；
    - token 未配置：受信入口一律 503（fail-closed，视为未就绪）；
    - token 已配置：缺失或错误的 Bearer token 一律 401；
    - 任何分支都不回显 token 值或环境变量名。
    """

    def __init__(
        self,
        app: Any,
        *,
        token: str | None,
        exempt_paths: frozenset[str] = frozenset({EXEMPT_HEALTH, EXEMPT_AGENT_CARD}),
    ) -> None:
        self._app = app
        self._token = token
        self._exempt_paths = exempt_paths

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await self._app(scope, receive, send)
            return
        path = scope.get("path", "")
        if path in self._exempt_paths:
            await self._app(scope, receive, send)
            return
        if self._token is None:
            await self._reject(send, 503, "trusted channel is not provisioned")
            return
        if not self._authorized(scope):
            await self._reject(send, 401, "missing or invalid provisioning token")
            return
        await self._app(self._strip_authorization(scope), receive, send)

    @staticmethod
    def _strip_authorization(scope: dict[str, Any]) -> dict[str, Any]:
        """鉴权通过后剥离 Authorization 头：token 不进入下游框架日志与业务代码。"""
        headers = [(key, value) for key, value in scope.get("headers") or [] if key.lower() != b"authorization"]
        return {**scope, "headers": headers}

    def _authorized(self, scope: dict[str, Any]) -> bool:
        headers = {key.decode("latin-1").lower(): value.decode("latin-1") for key, value in scope.get("headers") or []}
        authorization = headers.get("authorization", "")
        scheme, _, presented = authorization.partition(" ")
        if scheme.lower() != "bearer" or not presented:
            return False
        return hmac.compare_digest(presented.strip(), self._token or "")

    @staticmethod
    async def _reject(send: Any, status: int, detail: str) -> None:
        body = json.dumps({"detail": detail}).encode("utf-8")
        await send(
            {
                "type": "http.response.start",
                "status": status,
                "headers": [
                    (b"content-type", b"application/json"),
                    (b"content-length", str(len(body)).encode("ascii")),
                ],
            }
        )
        await send({"type": "http.response.body", "body": body})
