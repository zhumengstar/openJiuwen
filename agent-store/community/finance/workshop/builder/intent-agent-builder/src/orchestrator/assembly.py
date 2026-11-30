"""Orchestrator 装配：AgentApp 与 A2A 服务端共享同一业务实例。

接线形状均已按 site-packages 源码核验（``openjiuwen==0.1.16``、
``openjiuwen-runtime-service==0.1.0``、``a2a-sdk==1.0.0``）：

- ``AgentApp``：``@app.init``/``@app.query`` 钩子、``app.agent`` 持有实例，
  ``/reset_conversation`` 调用 ``agent.clear_session(conversation_id)``；
  ``/query`` 端点在客户端断连时 set 传入钩子的 ``cancel_event``——断连取消
  经此传播到编排执行过程，无需改造业务消息信封；
- ``A2AServer``：``agent_card`` + ``invoke_handler``/``stream_handler``，
  仅供契约一致性验证（L1 已登记差异：对外入口为 AgentApp ``/query``），
  使用协议默认 executor，不接入 A2A 侧取消。

受信通道（决策 2）：两个服务端的 FastAPI 实例均挂 ``TrustedChannelMiddleware``
（挂点源码核验：``AgentApp.app`` 与 ``A2AServer.build_app()`` 返回的 FastAPI
在服务启动前 ``add_middleware`` 生效）；provisioning token 在装配时经环境变量
注入，未配置时 fail-closed（受信入口 503、/health 非 200）。绑定地址的
loopback 强制在配置校验期完成（非 loopback 拒绝启动）。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any
from urllib.parse import urlparse

from orchestrator.agent import OrchestratorAgent
from orchestrator.config import (
    OrchestratorDeploymentConfig,
    inject_credentials,
)
from orchestrator.health import ReadinessProbe, install_health_route
from orchestrator.session.checkpointer import (
    SessionStateStore,
    create_checkpointer,
)
from orchestrator.session.lifecycle import SessionLifecycle
from orchestrator.trusted_channel import (
    TrustedChannelMiddleware,
    resolve_provisioning_token,
)


@dataclass
class OrchestratorAssembly:
    """一次装配的全部产物；AgentApp 与 A2A 服务端共享 ``instance``。"""

    config: OrchestratorDeploymentConfig
    instance: OrchestratorAgent
    agent_app: Any
    a2a_server: Any
    state_store: SessionStateStore
    checkpointer: Any
    lifecycle: SessionLifecycle


def create_agent_app(instance: OrchestratorAgent, token: str | None = None) -> Any:
    """创建 AgentApp 并装配业务实例、受信通道鉴权与就绪语义。"""
    from openjiuwen_runtime.service import AgentApp

    app = AgentApp(
        instance.config.agent.name,
        app_description="Orchestrator（对外入口为 /query，面向 WebUI 后端）",
        version=instance.config.agent.version,
    )

    @app.init
    async def _init() -> None:
        app.agent = instance

    @app.query
    async def _query(msgs: Any, request: Any, cancel_event: asyncio.Event | None = None):
        conversation_id = getattr(request, "conversation_id", None) or "agent-app-default"
        # 受信工作区经 QueryRequest.space_id 提供（0.1.0 源码核验：模型唯一的工作
        # 空间语义字段，原样透传至 query 钩子）；缺省值 "default" 视为未提供。
        space_id = getattr(request, "space_id", None)
        workspace_root = space_id if space_id and space_id != "default" else None
        async for msg, last in instance.handle_query(
            msgs, conversation_id, cancel_event, workspace_root=workspace_root
        ):
            yield msg, last

    # 受信通道鉴权（决策 2）：/query、/reset_conversation 等受信入口必须携带
    # 有效 Bearer token；/health 豁免（只返回聚合状态）；token 未配置 fail-closed。
    app.app.add_middleware(TrustedChannelMiddleware, token=token)
    probe = ReadinessProbe(
        agent_loaded=lambda: app.agent is not None,
        persistence_ping=instance.state_store.ping,
        token_provisioned=lambda: token is not None,
    )
    install_health_route(app, probe)
    return app


def create_a2a_server(instance: OrchestratorAgent, token: str | None = None) -> Any:
    """创建 A2A 服务端（共享同一业务实例；仅供契约一致性验证）。"""
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    from openjiuwen.extensions.a2a.a2a_server import A2AServer

    config = instance.config
    card = AgentCard(
        id=config.agent.id,
        name=config.agent.name,
        description=("Orchestrator — 构建编排；0.1.1 对外入口为 AgentApp /query，A2A 服务端仅供契约一致性验证。"),
        interface_url=config.a2a.interface_url,
        input_params={
            "type": "object",
            "properties": {"query": {"type": "string"}},
        },
        output_params={"type": "object"},
    )
    server = A2AServer(
        agent_card=card,
        adapter_id=f"{config.agent.id}-a2a",
        invoke_handler=instance.a2a_invoke,
        stream_handler=instance.a2a_stream,
        interface_url=config.a2a.interface_url,
    )
    # 受信通道鉴权（决策 2）：build_app() 返回的 FastAPI 被 start() 复用（0.1.16
    # 源码核验 self.app 缓存），启动前挂载中间件；AgentCard 发现路由豁免。
    server.build_app().add_middleware(TrustedChannelMiddleware, token=token)
    return server


async def assemble(
    config: OrchestratorDeploymentConfig,
    *,
    instance_overrides: dict[str, Any] | None = None,
) -> OrchestratorAssembly:
    """按统一部署配置装配 Orchestrator。

    顺序：凭据注入 → provisioning token 解析（环境变量，fail-closed）→
    独立存储目录的持久化 Checkpointer/Session State → 生命周期 → 业务实例 →
    AgentApp 与 A2A 服务端并列装配（共享实例，均接受信通道中间件）。
    """
    credentials = inject_credentials(config.credentials)
    token = resolve_provisioning_token(config)
    state_store = SessionStateStore.for_config(config)
    checkpointer = await create_checkpointer(config)
    sessions: dict[str, dict[str, Any]] = {}
    lifecycle = SessionLifecycle(
        state_store=state_store,
        sessions=sessions,
    )
    instance = OrchestratorAgent(
        config=config,
        credentials=credentials,
        state_store=state_store,
        lifecycle=lifecycle,
        sessions=sessions,
        **(instance_overrides or {}),
    )
    agent_app = create_agent_app(instance, token)
    a2a_server = create_a2a_server(instance, token)
    return OrchestratorAssembly(
        config=config,
        instance=instance,
        agent_app=agent_app,
        a2a_server=a2a_server,
        state_store=state_store,
        checkpointer=checkpointer,
        lifecycle=lifecycle,
    )


def parse_a2a_listen(interface_url: str) -> tuple[str, int]:
    parsed = urlparse(interface_url)
    return parsed.hostname or "127.0.0.1", int(parsed.port or 8095)
