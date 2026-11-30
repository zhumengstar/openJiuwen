# coding: utf-8
"""组合根：用真实 runtime 的 REST 工厂装配最小可运行宿主。

按 `api/agent-runtime-python.md` 与 `examples/rest/src/rest_agent/service/rest.py` 装配：
    create_rest_app(handler, channel=MobileBankChannel(), session_store=...)

这里显式传入 `MobileBankChannel()` 是为了选择内建的手机银行协议；自定义业务协议
应传入自己的 `RestChannel` 实现。省略时 runtime 会回落到默认通道。

依赖边界（`compatibility.md` 运行前置）：
  - 契约档使用确定性 FixtureHandler，不依赖模型 / Redis / openjiuwen；
  - REST 入口虽不直接暴露 A2A 协议，但导入链会经过 `a2a.types.a2a_pb2`，
    因此必须从 runtime 根目录安装与 a2a-sdk 匹配的协议依赖（见 pyproject.toml）。
"""
from __future__ import annotations

from fastapi import FastAPI

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.bootstrap.rest_app import create_rest_app

from .handler import FixtureHandler
from .configuration import HostConfig
from .state.session_store import MemorySessionStore


def build_app(config: HostConfig | None = None) -> FastAPI:
    """装配 REST 应用（真实 runtime 工厂 + 确定性 FixtureHandler）。"""
    config = config or HostConfig.load()
    if config.backend != "fixture":
        raise ValueError(
            f"本验收宿主仅支持确定性 fixture 后端，收到 backend={config.backend!r}。"
            "真实 workflow 需 openjiuwen 执行后端并按宿主配置注册 workflow。"
        )
    return create_rest_app(
        FixtureHandler(),
        channel=MobileBankChannel(),
        session_store=MemorySessionStore(),
    )


#: 供 `uvicorn deepseek_agent.service.application:app` 直接加载。
app: FastAPI = build_app()
