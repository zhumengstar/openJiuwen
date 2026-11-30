from __future__ import annotations

import logging
from collections.abc import AsyncGenerator
from pathlib import Path
from typing import Any

from broker_suitability_desk.agent_rule import load_agent_rule
from broker_suitability_desk.config import assistant_root, get_settings
from broker_suitability_desk.workshop_loader import get_loaded_workshop, load_workshop

logger = logging.getLogger(__name__)
_agent = None
_RULE = Path(__file__).resolve().parent / "AgentRule.md"


async def boot_desk_agent() -> None:
    global _agent
    if _agent is not None:
        return
    settings = get_settings()
    if settings.demo_mode or not (settings.llm_api_base and settings.llm_model_name):
        await load_workshop(None, settings)
        _agent = "demo"
        logger.info("[%s] demo mode skills=%s", settings.agent_id, get_loaded_workshop().skills)
        return

    from openjiuwen.core.runner import Runner
    from openjiuwen.core.single_agent import AgentCard, ReActAgent, ReActAgentConfig
    from openjiuwen.core.sys_operation import LocalWorkConfig, OperationMode, SysOperationCard

    rule = load_agent_rule(_RULE)
    await Runner.start()
    sysop = SysOperationCard(mode=OperationMode.LOCAL, work_config=LocalWorkConfig(work_dir=str(assistant_root())))
    Runner.resource_mgr.add_sys_operation(sysop)
    agent = ReActAgent(card=AgentCard(id=settings.agent_id, name=settings.agent_name))
    config = (
        ReActAgentConfig()
        .configure_model_client(
            provider=settings.llm_provider,
            api_key=settings.llm_api_key,
            api_base=settings.llm_api_base,
            model_name=settings.llm_model_name,
            verify_ssl=settings.llm_verify_ssl,
        )
        .configure_prompt_template([{"role": "system", "content": rule.markdown_body}])
        .configure_max_iterations(settings.max_iterations)
    )
    config.sys_operation_id = sysop.id
    agent.configure(config)
    await load_workshop(agent, settings)
    _agent = agent
    logger.info("[%s] react ready", settings.agent_id)


async def desk_chat_stream(
    query: str,
    conv_id: str,
    context: dict | None = None,
) -> AsyncGenerator[dict[str, Any], None]:
    settings = get_settings()
    if not get_loaded_workshop().skills:
        yield {"type": "error", "content": "skills not loaded"}
        return
    if settings.demo_mode or _agent == "demo" or not (settings.llm_api_base and settings.llm_model_name):
        from broker_suitability_desk.orchestrator import run_pipeline

        async for evt in run_pipeline(query, conv_id):
            yield evt
        return
    from broker_suitability_desk.sse_chunks import iter_react_chunks

    async for evt in iter_react_chunks(_agent, query=query, conv_id=conv_id, context=context):
        yield evt


initialize_agent = boot_desk_agent
agent_stream = desk_chat_stream
