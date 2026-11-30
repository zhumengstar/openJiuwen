# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Check the conversation client with one streaming tool-call request."""

from __future__ import annotations

import asyncio
import json
from contextlib import aclosing
from typing import Any

from .common import JiuwenBackendUnavailable
from .model import create_jiuwen_model

MODEL_PROBE_TIMEOUT_SECONDS = 60


class ModelProbeError(ValueError):
    """A safe diagnostic for an invalid model test response."""


async def check_jiuwen_model_connection(llm_config: Any) -> dict[str, Any]:
    """Run on the application's event loop, where conversation clients are cached."""
    try:
        return await asyncio.wait_for(
            _check_streaming_request(llm_config),
            timeout=MODEL_PROBE_TIMEOUT_SECONDS,
        )
    except TimeoutError:
        return {"success": False, "message": "模型对话测试超时，请检查模型服务后重试"}


async def _check_streaming_request(llm_config: Any) -> dict[str, Any]:
    from ..jiuwen_engine import _configure_jiuwen_log_path

    _configure_jiuwen_log_path()
    try:
        model = create_jiuwen_model(llm_config, stream_enabled=True)
        await _check_tool_call(model)
    except Exception as exc:
        return {
            "success": False,
            "message": f"模型流式调用测试失败：{_safe_failure_message(exc)}",
        }
    return {"success": True, "message": "模型连接测试通过，流式工具调用正常"}


async def _stream_reply(model: Any, messages: list[Any], tools: list[Any]) -> Any:
    accumulated = None
    async with aclosing(model.stream(messages=messages, tools=tools)) as chunks:
        async for chunk in chunks:
            accumulated = chunk if accumulated is None else accumulated + chunk
    if accumulated is None:
        raise ModelProbeError("未收到有效的流式响应")
    return accumulated


async def _check_tool_call(model: Any) -> None:
    from openjiuwen.core.foundation.llm.schema.message import (
        SystemMessage,
        UserMessage,
    )
    from openjiuwen.core.foundation.tool import ToolInfo

    # The synthetic tool is declared for the request but never executed.
    tools = [
        ToolInfo(
            name="echo_demo",
            description="Echo a synthetic test value. No external access or side effects.",
            parameters={
                "type": "object",
                "properties": {"value": {"type": "string"}},
                "required": ["value"],
                "additionalProperties": False,
            },
        )
    ]
    messages = [
        SystemMessage(
            content=(
                "This is a synthetic connection test. "
                "Call echo_demo exactly once with value OK."
            )
        ),
        UserMessage(content="Run the synthetic echo test."),
    ]
    reply = await _stream_reply(model, messages, tools)
    _check_finish_reason(reply)
    calls = reply.tool_calls or []
    if len(calls) != 1 or calls[0].name != "echo_demo" or not calls[0].id:
        raise ModelProbeError("模型未返回预期的合成工具调用")
    call = calls[0]
    try:
        arguments = json.loads(call.arguments)
    except (TypeError, ValueError) as exc:
        raise ModelProbeError("模型返回的工具参数不是有效 JSON") from exc
    if arguments != {"value": "OK"}:
        raise ModelProbeError("模型返回的合成工具参数不符合要求")


def _check_finish_reason(reply: Any) -> None:
    if reply.finish_reason == "length":
        raise ModelProbeError("模型输出被截断，请检查输出长度配置")
    if reply.finish_reason not in {"stop", "tool_calls"}:
        raise ModelProbeError("模型未正常完成回复")


def _safe_failure_message(exc: Exception) -> str:
    if isinstance(exc, ModelProbeError):
        return str(exc)
    if isinstance(exc, JiuwenBackendUnavailable):
        return "模型客户端依赖不可用，请检查后端依赖安装"
    seen = set()
    current: BaseException | None = exc
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        status = getattr(current, "status_code", None)
        if status in {401, 403}:
            return "模型服务鉴权失败，请检查密钥和访问权限"
        if status == 429:
            return "模型服务限流，请稍后重试"
        if status in {400, 422}:
            return "模型服务拒绝对话请求参数，请检查工具调用协议兼容性"
        if isinstance(current, TimeoutError) or "Timeout" in type(current).__name__:
            return "模型请求超时，请稍后重试"
        if "Connection" in type(current).__name__:
            return "无法连接模型服务，请检查地址和网络"
        current = current.__cause__ or current.__context__
    # SDK exception strings can contain credentials, endpoints or response bodies.
    return "模型客户端调用失败，请检查接入配置与服务状态"
