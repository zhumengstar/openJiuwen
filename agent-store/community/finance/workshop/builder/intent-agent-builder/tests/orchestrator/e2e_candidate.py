"""Orchestrator FEAT-005 E2E 验收的候选实例进程入口（确定性判定，无 LLM/网络/凭据）。

运行控制以 ``python -m tests.orchestrator.e2e_candidate --config <yaml>`` 拉起
（RunConfig.entry_module，配置为 Runtime 派生的服务化模板形状）。并列提供：

- AgentApp 健康端点 ``GET /health``（运行控制健康探活的聚合就绪语义）；
- A2A 服务端（AgentCard + JSONRPC）：意图识别为确定性规则——Query 文本包含
  既定标记即返回对应标签的预测 Data Part（载荷契约 ``encode_prediction``）。

候选行为档位（``E2E_CANDIDATE_BEHAVIOR`` 环境变量，白名单注入）：

- ``pass``：按规则正常判定；
- ``fail``：全部返回未配置标签——E2E 桥在每次拉起时读取本轮产物内容
  （标准 Intent JSONL 是否含修正标记）派生该档位，模拟"产物质量决定评测
  结果"（修正后的产物判定改善）；评测执行/指标/报告全为真实 Evaluation。
"""

from __future__ import annotations

import argparse
import asyncio
import os
from collections.abc import AsyncIterator
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import uvicorn
import yaml

#: 行为档位环境变量（运行配置 env_whitelist 注入；缺省 fail——不如实判定即失败）。
BEHAVIOR_ENV = "E2E_CANDIDATE_BEHAVIOR"

#: 确定性意图识别规则（标记子串 → 预测标签）；顺序固定，先命中先生效。
_RULES: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("查账单", ("账单查询",)),
    ("转账", ("转账",)),
    ("余额", ("余额查询",)),
)


def _predict(text: str) -> tuple[str, ...]:
    if os.environ.get(BEHAVIOR_ENV) != "pass":
        return ("未配置意图",)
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
        return JSONResponse({"status": "healthy", "app": "e2e-candidate"})

    async def query(request: Any) -> JSONResponse:
        from evaluation_agent.contracts import encode_prediction

        payload = await request.json()
        messages = payload.get("messages") if isinstance(payload, dict) else None
        last = messages[-1] if isinstance(messages, list) and messages else {}
        text = str(last.get("content") or "") if isinstance(last, dict) else ""
        return JSONResponse({"prediction": encode_prediction(list(_predict(text)))})

    return Starlette(routes=[Route("/health", health), Route("/query", query, methods=["POST"])])


async def _serve_all(config_path: str) -> None:
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    from openjiuwen.extensions.a2a.a2a_server import A2AServer

    config = yaml.safe_load(Path(config_path).read_text(encoding="utf-8"))
    listen = config["listen"]
    interface_url = config["a2a"]["interface_url"]
    parsed = urlparse(interface_url)
    a2a_host, a2a_port = parsed.hostname or "127.0.0.1", int(parsed.port)
    card = AgentCard(
        id="e2e-candidate",
        name="e2e-candidate",
        description="Orchestrator FEAT-005 E2E 验收的候选实例（确定性判定）",
        interface_url=interface_url,
        input_params={"type": "object"},
        output_params={"type": "object"},
    )
    a2a_server = A2AServer(
        agent_card=card,
        adapter_id="e2e-candidate-a2a",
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
    parser = argparse.ArgumentParser(description="FEAT-005 E2E 验收链路的候选实例")
    parser.add_argument("--config", required=True, help="运行控制派生的服务化配置 YAML")
    args = parser.parse_args()
    asyncio.run(_serve_all(args.config))


if __name__ == "__main__":
    main()
