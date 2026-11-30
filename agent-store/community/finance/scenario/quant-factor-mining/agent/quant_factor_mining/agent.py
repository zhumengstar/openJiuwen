"""
quant-factor-mining OpenJiuwen Agent 入口（Skill + 大模型本地编排，无 MCP）。

公开接口：
  initialize_quant_factor_agent()  — 启动时调用一次
  agent_stream()                   — 对话流式入口（orchestrator）
"""

from __future__ import annotations

import logging
from collections.abc import AsyncGenerator
from pathlib import Path
from typing import Any

from quant_factor_mining.agent_rule import AgentRuleConfig, load_agent_rule
from quant_factor_mining.config import get_settings, quant_factor_root
from quant_factor_mining.workshop_loader import get_loaded_workshop, load_workshop

logger = logging.getLogger(__name__)

_agent = None
_agent_rule: AgentRuleConfig | None = None
_AGENT_RULE_PATH = Path(__file__).resolve().parent / "AgentRule.md"


async def initialize_quant_factor_agent() -> None:
    """应用启动时调用一次：Runner + ReActAgent + workshop Skill（无 MCP）。"""
    global _agent, _agent_rule
    if _agent is not None:
        return

    settings = get_settings()
    root = quant_factor_root()
    if not settings.llm_api_base or not settings.llm_model_name:
        logger.warning("[quant-factor-mining] LLM 未配置；可设 FACTOR_DEMO_MODE=1 走本地演示因子")

    from openjiuwen.core.runner import Runner
    from openjiuwen.core.single_agent import AgentCard, ReActAgent, ReActAgentConfig
    from openjiuwen.core.sys_operation import (
        LocalWorkConfig,
        OperationMode,
        SysOperationCard,
    )

    try:
        _agent_rule = load_agent_rule(_AGENT_RULE_PATH)
        system_prompt = _agent_rule.markdown_body
    except FileNotFoundError:
        _agent_rule = AgentRuleConfig(
            markdown_body=(
                "你是量化因子挖掘助手。按 workshop skill 约束，用大模型生成 OHLCV 因子，"
                "并在本地校验与回测。禁止编造指标；输出不构成投资建议。"
            )
        )
        system_prompt = _agent_rule.markdown_body

    await Runner.start()

    sysop_card = SysOperationCard(
        mode=OperationMode.LOCAL,
        work_config=LocalWorkConfig(work_dir=str(root)),
    )
    Runner.resource_mgr.add_sys_operation(sysop_card)

    card = AgentCard(id=settings.agent_id, name=settings.agent_name)
    agent = ReActAgent(card=card)
    config = ReActAgentConfig()
    if settings.llm_api_base and settings.llm_model_name:
        config = (
            config.configure_model_client(
                provider=settings.llm_provider,
                api_key=settings.llm_api_key,
                api_base=settings.llm_api_base,
                model_name=settings.llm_model_name,
                verify_ssl=settings.llm_verify_ssl,
            )
            .configure_prompt_template([{"role": "system", "content": system_prompt}])
            .configure_max_iterations(settings.max_iterations)
        )
        if hasattr(config, "model_client_config") and config.model_client_config is not None:
            config.model_client_config.timeout = settings.llm_timeout
    else:
        config = config.configure_prompt_template([{"role": "system", "content": system_prompt}])
        config = config.configure_max_iterations(settings.max_iterations)

    config.sys_operation_id = sysop_card.id
    agent.configure(config)

    loaded = await load_workshop(agent, settings)

    _agent = agent
    logger.info(
        "[quant-factor-mining] Agent 初始化完成：skills=%s",
        loaded.skills,
    )


def _get_agent():
    if _agent is None:
        raise RuntimeError("quant-factor-mining Agent 未初始化，请先 await initialize_quant_factor_agent()")
    return _agent


async def agent_stream(
    query: str,
    conv_id: str,
    context: dict | None = None,
) -> AsyncGenerator[dict[str, Any], None]:
    """对话流式入口：Skill 提示 + LLM 生成 + 本地回测编排。"""
    _get_agent()
    loaded = get_loaded_workshop()
    if not loaded.skills:
        yield {
            "type": "error",
            "content": "workshop skill 未加载，请检查 deploy 与 workshop/skills/quant-factor-mining",
        }
        return

    from quant_factor_mining.orchestrator import run_pipeline

    async for evt in run_pipeline(query, conv_id, context=context):
        yield evt
