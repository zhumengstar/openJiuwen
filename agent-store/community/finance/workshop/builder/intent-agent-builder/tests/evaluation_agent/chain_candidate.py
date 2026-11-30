"""FEAT-004 全链路验收的最小候选实例进程入口（确定性判定，无 LLM/无网络/无凭据）。

运行控制以 ``python -m tests.evaluation_agent.chain_candidate --config <yaml>``
拉起（RunConfig.entry_module，配置为 Runtime 派生的服务化模板形状）。并列提供：

- AgentApp 健康端点 ``GET /health``（运行控制健康探活的聚合就绪语义）；
- A2A 服务端（AgentCard + JSONRPC）：意图识别为确定性规则——Query 文本包含
  既定标记即返回对应标签的预测 Data Part（载荷契约 ``encode_prediction``）；
  ``MARK-SLOW`` 标记慢响应（提供取消窗口）；其余返回未配置标签。

候选不读取任何凭据与文件，不产生日志以外的输出。
"""

from __future__ import annotations

import argparse
import asyncio
from collections.abc import AsyncIterator
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import uvicorn
import yaml

#: 确定性意图识别规则（标记子串 → 预测标签）；顺序固定，先命中先生效。
_RULES: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("MARK-SLOW", ("转账",)),
    ("查账单", ("账单查询",)),
    ("转账", ("转账",)),
    ("余额", ("余额查询",)),
)

#: 慢响应时长（秒）：为取消路径提供在途窗口。
_SLOW_SECONDS = 30.0


def _predict(text: str) -> tuple[str, ...]:
    for marker, labels in _RULES:
        if marker in text:
            return labels
    return ("未配置意图",)


async def _handle_invoke(payload: dict[str, Any]):
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import (
        AgentResult,
        Artifact,
        Part,
    )

    from evaluation_agent.contracts import encode_prediction

    text = str(payload.get("query") or "")
    if "MARK-SLOW" in text:
        await asyncio.sleep(_SLOW_SECONDS)
    return AgentResult(
        task_id=str(payload.get("task_id") or ""),
        sessionId=str(payload.get("sessionId") or ""),
        status=TaskStatus.COMPLETED,
        artifacts=[
            Artifact(
                artifactId="prediction",
                name="prediction",
                parts=[Part(data=encode_prediction(list(_predict(text))))],
            )
        ],
    )


async def _handle_stream(payload: dict[str, Any]) -> AsyncIterator[Any]:
    yield await _handle_invoke(payload)


def _health_app():
    from starlette.applications import Starlette
    from starlette.responses import JSONResponse
    from starlette.routing import Route

    async def health(request: Any) -> JSONResponse:
        return JSONResponse({"status": "healthy", "app": "chain-candidate"})

    return Starlette(routes=[Route("/health", health)])


async def _serve_all(config_path: str) -> None:
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    from openjiuwen.extensions.a2a.a2a_server import A2AServer

    config = yaml.safe_load(Path(config_path).read_text(encoding="utf-8"))
    listen = config["listen"]
    interface_url = config["a2a"]["interface_url"]
    parsed = urlparse(interface_url)
    a2a_host, a2a_port = parsed.hostname or "127.0.0.1", int(parsed.port)
    card = AgentCard(
        id="chain-candidate",
        name="chain-candidate",
        description="FEAT-004 全链路验收的最小候选实例（确定性判定）",
        interface_url=interface_url,
        input_params={"type": "object"},
        output_params={"type": "object"},
    )
    a2a_server = A2AServer(
        agent_card=card,
        adapter_id="chain-candidate-a2a",
        invoke_handler=_handle_invoke,
        stream_handler=_handle_stream,
        interface_url=interface_url,
    )
    app_server = uvicorn.Server(
        uvicorn.Config(
            _health_app(),
            host=listen["host"],
            port=int(listen["port"]),
            log_level="warning",
        )
    )
    await asyncio.gather(
        app_server.serve(),
        a2a_server.start(host=a2a_host, port=a2a_port, log_level="warning"),
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="FEAT-004 验收链路的确定性候选实例")
    parser.add_argument("--config", required=True, help="运行控制派生的服务化配置 YAML")
    args = parser.parse_args()
    asyncio.run(_serve_all(args.config))


if __name__ == "__main__":
    main()
