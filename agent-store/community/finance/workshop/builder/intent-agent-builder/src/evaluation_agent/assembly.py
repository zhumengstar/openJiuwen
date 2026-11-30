"""Evaluation Agent 装配：AgentApp 与 A2A 服务端共享同一业务实例。

接线形状均已按 site-packages 源码核验（``openjiuwen==0.1.16``、
``openjiuwen-runtime-service==0.1.0``、``a2a-sdk==1.0.0``）：

- ``AgentApp``：``@app.init``/``@app.query`` 钩子、``app.agent`` 持有实例，
  ``/reset_conversation`` 调用 ``agent.clear_session(conversation_id)``；
- ``A2AServer``：``agent_card`` + ``invoke_handler``/``stream_handler``，
  内部构造 ``A2AAgentExecutor`` 与 ``DefaultRequestHandler``；为把协议原生
  Task 取消传播到执行过程，装配时以 ``CancellationAwareExecutor`` 替换内部
  executor（同一 task_store 与 agent card），不改造业务消息信封。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

from evaluation_agent.agent import EvaluationAgent
from evaluation_agent.config import (
    EvaluationDeploymentConfig,
    inject_credentials,
)
from evaluation_agent.health import ReadinessProbe, install_health_route
from evaluation_agent.session.checkpointer import (
    SessionStateStore,
    create_checkpointer,
)
from evaluation_agent.session.lifecycle import CancellationRegistry, SessionLifecycle


def _build_cancellation_aware_executor_class():
    from openjiuwen.extensions.a2a.a2a_agent_executor import A2AAgentExecutor

    class _Executor(A2AAgentExecutor):
        def __init__(self, *, cancel_registry: CancellationRegistry, **kwargs: Any) -> None:
            super().__init__(**kwargs)
            self._cancel_registry = cancel_registry

        async def execute(self, context: Any, event_queue: Any) -> None:
            task_id = getattr(context, "task_id", None)
            if task_id:
                await self._cancel_registry.register(task_id)
            try:
                await super().execute(context, event_queue)
            finally:
                if task_id:
                    await self._cancel_registry.unregister(task_id)

        async def cancel(self, context: Any, event_queue: Any) -> None:
            task_id = getattr(context, "task_id", None)
            if task_id:
                await self._cancel_registry.cancel(task_id)
            await super().cancel(context, event_queue)

    return _Executor


@dataclass
class EvaluationAssembly:
    """一次装配的全部产物；AgentApp 与 A2A 服务端共享 ``instance``。"""

    config: EvaluationDeploymentConfig
    instance: EvaluationAgent
    agent_app: Any
    a2a_server: Any
    state_store: SessionStateStore
    checkpointer: Any
    cancel_registry: CancellationRegistry
    lifecycle: SessionLifecycle


def create_agent_app(instance: EvaluationAgent) -> Any:
    """创建 AgentApp 并装配业务实例与就绪语义。"""
    from openjiuwen_runtime.service import AgentApp

    app = AgentApp(
        instance.config.agent.name,
        app_description="Evaluation Agent（仅接受 Orchestrator 经 A2A 调用）",
        version=instance.config.agent.version,
    )

    @app.init
    async def _init() -> None:
        app.agent = instance

    @app.query
    async def _query(msgs: Any, request: Any, cancel_event: asyncio.Event | None = None):
        conversation_id = getattr(request, "conversation_id", None) or "agent-app-default"
        async for msg, last in instance.handle_query(msgs, conversation_id, cancel_event):
            yield msg, last

    probe = ReadinessProbe(
        agent_loaded=lambda: app.agent is not None,
        persistence_ping=instance.state_store.ping,
    )
    install_health_route(app, probe)
    return app


def create_a2a_server(instance: EvaluationAgent) -> Any:
    """创建 A2A 服务端（共享同一业务实例，接入取消传播 executor）。"""
    from a2a.server.request_handlers import DefaultRequestHandler
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    from openjiuwen.extensions.a2a.a2a_server import A2AServer

    config = instance.config
    card = AgentCard(
        id=config.agent.id,
        name=config.agent.name,
        description=("Evaluation Agent — 固定测试快照评测循环；0.1.1 仅接受 Orchestrator 经 A2A 调用。"),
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
    executor_class = _build_cancellation_aware_executor_class()
    executor = executor_class(
        invoke_handler=instance.a2a_invoke,
        stream_handler=instance.a2a_stream,
        cancel_registry=instance.cancel_registry,
    )
    server.executor = executor
    server.request_handler = DefaultRequestHandler(
        agent_executor=executor,
        task_store=server.task_store,
        agent_card=server.a2a_agent_card,
    )
    return server


async def assemble(
    config: EvaluationDeploymentConfig,
    *,
    instance_overrides: dict[str, Any] | None = None,
) -> EvaluationAssembly:
    """按统一部署配置装配 Evaluation Agent。

    顺序：凭据注入 → 独立存储目录的持久化 Checkpointer/Session State →
    生命周期与取消登记 → 业务实例 → AgentApp 与 A2A 服务端并列装配（共享实例）。
    """
    credentials = inject_credentials(config.credentials)
    state_store = SessionStateStore.for_config(config)
    checkpointer = await create_checkpointer(config)
    cancel_registry = CancellationRegistry()
    sessions: dict[str, dict[str, Any]] = {}
    lifecycle = SessionLifecycle(
        state_store=state_store,
        sessions=sessions,
        workspace_root=Path(config.workspace_root),
    )
    instance = EvaluationAgent(
        config=config,
        credentials=credentials,
        state_store=state_store,
        lifecycle=lifecycle,
        cancel_registry=cancel_registry,
        sessions=sessions,
        **(instance_overrides or {}),
    )
    agent_app = create_agent_app(instance)
    a2a_server = create_a2a_server(instance)
    return EvaluationAssembly(
        config=config,
        instance=instance,
        agent_app=agent_app,
        a2a_server=a2a_server,
        state_store=state_store,
        checkpointer=checkpointer,
        cancel_registry=cancel_registry,
        lifecycle=lifecycle,
    )


def parse_a2a_listen(interface_url: str) -> tuple[str, int]:
    parsed = urlparse(interface_url)
    return parsed.hostname or "127.0.0.1", int(parsed.port or 8092)
