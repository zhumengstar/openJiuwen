# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Model configuration shared by ReAct conversations and connection tests."""

from __future__ import annotations

import importlib
from typing import Any

from llm.provider_adapters import get_provider_adapter
from utils.logging import get_logger

from ..model_connection_policy import resolve_model_connection_policy
from .common import JiuwenBackendUnavailable, format_jiuwen_import_error
from .patches import patch_jiuwen_openai_reasoning_alias

logger = get_logger("agent.jiuwen.model")


def map_jiuwen_provider(provider: Any) -> str:
    normalized = str(provider or "").strip().lower()
    if normalized in {"", "openai", "openai_compatible", "glm"}:
        return "OpenAI"
    if normalized in {"dashscope", "qwen"}:
        return "DashScope"
    if normalized == "deepseek":
        return "DeepSeek"
    if normalized == "openrouter":
        return "OpenRouter"
    if normalized == "siliconflow":
        return "SiliconFlow"
    return str(provider or "OpenAI")


def resolve_sampling_penalties(agent_config: Any = None) -> dict[str, float]:
    """Return the configured sampling penalties, omitting the neutral value.

    ``ModelRequestConfig`` allows extra fields and forwards them to the client,
    so these reach the provider without a schema change. They stay omitted when
    zero so the request body is unchanged for deployments that leave them off.
    """
    limits = getattr(agent_config, "limits", None)
    if limits is None:
        try:
            from config.settings import LimitsConfig

            limits = LimitsConfig.from_env()
        except Exception as exc:  # pragma: no cover - penalties are optional
            logger.warning("Unable to resolve sampling penalties: %s", exc, exc_info=True)
            return {}
    penalties: dict[str, float] = {}
    for request_field, limit_field in (
        ("frequency_penalty", "model_frequency_penalty"),
        ("presence_penalty", "model_presence_penalty"),
    ):
        try:
            value = float(getattr(limits, limit_field, 0.0) or 0.0)
        except (TypeError, ValueError):
            continue
        if value:
            penalties[request_field] = value
    return penalties


def build_jiuwen_model_configs(
    llm_config: Any,
    *,
    enable_reasoning: bool = False,
    stream_enabled: bool = True,
    tool_choice: str | None = None,
    agent_config: Any = None,
) -> tuple[Any, Any]:
    """Use identical client, provider parameters and parsing patches in both paths."""
    try:
        config_module = importlib.import_module(
            "openjiuwen.core.foundation.llm.schema.config"
        )
    except ImportError as exc:
        raise JiuwenBackendUnavailable(format_jiuwen_import_error(exc)) from exc
    try:
        openai_module = importlib.import_module(
            "openjiuwen.core.foundation.llm.model_clients.openai_model_client"
        )
    except ImportError:
        openai_module = None
    patch_jiuwen_openai_reasoning_alias(openai_module)

    connection_policy = resolve_model_connection_policy(
        configured_timeout=getattr(llm_config, "timeout", None)
    )
    client_config = config_module.ModelClientConfig(
        client_provider=map_jiuwen_provider(getattr(llm_config, "provider", None)),
        api_key=str(getattr(llm_config, "api_key", "") or ""),
        api_base=str(getattr(llm_config, "base_url", "") or ""),
        timeout=connection_policy.timeout,
        max_retries=connection_policy.max_retries,
        verify_ssl=False,
    )
    adapter = get_provider_adapter(getattr(llm_config, "provider", None))
    request_kwargs = {
        "model": str(getattr(llm_config, "model", "") or ""),
        "temperature": float(getattr(llm_config, "temperature", 0.95)),
        "max_tokens": getattr(llm_config, "max_tokens", None),
    }
    request_kwargs.update(resolve_sampling_penalties(agent_config))
    extra_body = adapter.extra_body(enable_reasoning=bool(enable_reasoning))
    if extra_body:
        request_kwargs["extra_body"] = extra_body
    if tool_choice is not None:
        if tool_choice != "required":
            raise ValueError("tool_choice must be required or None")
        request_kwargs["tool_choice"] = tool_choice
    request_kwargs.update(adapter.top_level_params(stream=bool(stream_enabled)))
    return client_config, config_module.ModelRequestConfig(**request_kwargs)


def create_jiuwen_model(llm_config: Any, *, stream_enabled: bool = True) -> Any:
    """Construct the same Jiuwen Model used internally by ReActAgent."""
    client_config, request_config = build_jiuwen_model_configs(
        llm_config,
        stream_enabled=stream_enabled,
    )
    try:
        model_module = importlib.import_module("openjiuwen.core.foundation.llm.model")
    except ImportError as exc:
        raise JiuwenBackendUnavailable(format_jiuwen_import_error(exc)) from exc
    return model_module.Model(
        model_client_config=client_config, model_config=request_config
    )
