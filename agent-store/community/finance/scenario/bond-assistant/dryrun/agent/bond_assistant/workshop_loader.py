"""dryrun Agent：加载 workshop Skill + 解析工具。"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING

from bond_assistant.config import bond_assistant_root
from bond_assistant.tool.local_parse_tools import build_local_parse_tools

if TYPE_CHECKING:
    from openjiuwen.core.single_agent import ReActAgent

    from bond_assistant.config import BondAgentSettings

logger = logging.getLogger(__name__)

_loaded: LoadedWorkshop | None = None


@dataclass
class LoadedWorkshop:
    skills: list[str] = field(default_factory=list)
    mcps: list[str] = field(default_factory=list)
    local_tools: list[str] = field(default_factory=list)


def get_loaded_workshop() -> LoadedWorkshop:
    if _loaded is None:
        return LoadedWorkshop()
    return _loaded


def _workshop_skill_dir() -> Path | None:
    root = bond_assistant_root().resolve()
    p = root
    for _ in range(8):
        if p.name == "finance" and (p / "workshop" / "skills").is_dir():
            cand = p / "workshop" / "skills" / "bond-quote-parse"
            if (cand / "SKILL.md").is_file():
                return cand
        if p.parent == p:
            break
        p = p.parent
    return None


async def load_workshop(agent: ReActAgent, settings: BondAgentSettings) -> LoadedWorkshop:
    global _loaded

    from openjiuwen.core.runner import Runner

    skill_dir = _workshop_skill_dir()
    if skill_dir is None:
        raise FileNotFoundError("未找到 workshop/skills/bond-quote-parse；请确认 monorepo 中存在该 Skill")

    await agent.register_skill(str(skill_dir))
    logger.info("[bond-assistant] registered skill: %s", skill_dir)

    tools = build_local_parse_tools()
    tool_names: list[str] = []
    for tool in tools:
        Runner.resource_mgr.add_tool(tool, tag=settings.agent_id)
        agent.ability_manager.add(tool.card)
        tool_names.append(tool.card.name)
        logger.info("[bond-assistant] registered local tool: %s", tool.card.name)

    _loaded = LoadedWorkshop(skills=[skill_dir.name], mcps=[], local_tools=tool_names)
    return _loaded
