# coding: utf-8
"""宿主组合根：把 runtime 的 REST 工厂装成一个可运行进程（最小真实宿主）。

对应 `examples/rest/src/rest_agent/service/rest.py` 与 deploy/host_app.py 的形态。只做装配，
不重复实现 runtime 已提供的东西。

**显式传 `MobileBankChannel()`**：这里明确选择 runtime 内建的手机银行协议通道；
自定义业务协议应替换为自己的 `RestChannel` 实现。省略 `channel` 时 runtime 会回落到
`MobileBankChannel()`，但不会自动适配其他请求体或响应信封。
"""
from __future__ import annotations

from fastapi import FastAPI
from fastapi.responses import JSONResponse

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.bootstrap.rest_app import create_rest_app

from . import configuration as config
from .handler import FixtureHandler
from .state.session_store import MemorySessionStore


def create_app() -> FastAPI:
    """装配 REST 应用：真实 runtime 工厂 + 显式通道 + 会话存储 + fixture 处理器。"""
    handler = FixtureHandler(delay_s=config.fixture_delay_s())

    application: FastAPI = create_rest_app(
        handler,
        channel=MobileBankChannel(),
        session_store=MemorySessionStore(),
    )

    # 健康检查属宿主装配层（host_app.py 的差异表第 1 行：/health 由宿主提供）。
    @application.get("/health")
    async def _health() -> JSONResponse:
        return JSONResponse(
            {"status": "healthy", "service": "A2A Service", "agent": config.agent_id()}
        )

    return application


app = create_app()
