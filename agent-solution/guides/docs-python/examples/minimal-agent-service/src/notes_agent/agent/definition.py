from __future__ import annotations

from dataclasses import dataclass

from openjiuwen.core.foundation.llm import ModelRequestConfig
from openjiuwen.core.foundation.tool import LocalFunction
from openjiuwen.core.single_agent import AgentCard, ReActAgent, ReActAgentConfig

from .text_stats import create_tool

AGENT_ID = "notes-agent"
SYSTEM_PROMPT = "你是文本分析助手。需要统计时调用 text_stats 工具。"


@dataclass(frozen=True)
class DefinedAgent:
    agent: ReActAgent
    tool: LocalFunction
    card: AgentCard
    agent_id: str


def create(
    api_key: str,
    api_base: str,
    model_name: str,
    *,
    model_provider: str = "openai",
) -> DefinedAgent:
    config = (
        ReActAgentConfig(model_config_obj=ModelRequestConfig(model=model_name))
        .configure_prompt_template([{"role": "system", "content": SYSTEM_PROMPT}])
        .configure_max_iterations(6)
        .configure_model_client(
            provider=model_provider,
            api_key=api_key,
            api_base=api_base,
            model_name=model_name,
        )
    )
    card = AgentCard(id=AGENT_ID, name=AGENT_ID, description="文本分析 Agent")
    agent = ReActAgent(card=card).configure(config)
    tool = create_tool()
    agent.ability_manager.add(tool.card)
    return DefinedAgent(agent=agent, tool=tool, card=card, agent_id=AGENT_ID)
