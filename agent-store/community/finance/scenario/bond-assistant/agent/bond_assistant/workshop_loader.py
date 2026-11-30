"""加载 bond-quote-parse Skill + 解析工具。"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING

from bond_assistant.config import bond_assistant_root
from bond_assistant.workshop_paths import workshop_skill_dir

if TYPE_CHECKING:
    from openjiuwen.core.single_agent import ReActAgent

    from bond_assistant.config import BondAgentSettings

logger = logging.getLogger(__name__)

_loaded: LoadedWorkshop | None = None
_DEFAULT_ASSET = "bond-quote-parse"


@dataclass
class LoadedWorkshop:
    skills: list[str] = field(default_factory=list)
    mcps: list[str] = field(default_factory=list)
    skill_sources: list[str] = field(default_factory=list)
    mcp_sources: list[str] = field(default_factory=list)
    local_tools: list[str] = field(default_factory=list)


def get_loaded_workshop() -> LoadedWorkshop:
    if _loaded is None:
        return LoadedWorkshop()
    return _loaded


def _materialized_skill_dirs(root: Path) -> list[Path]:
    found: list[Path] = []
    for skill_root_name in ("skill", "skills"):
        skill_root = root / skill_root_name
        if not skill_root.is_dir():
            continue
        for child in sorted(skill_root.iterdir()):
            if child.is_dir() and (child / "SKILL.md").is_file():
                found.append(child)
    return found


def _resolve_skill_dirs(root: Path) -> list[tuple[Path, str]]:
    ws = workshop_skill_dir(root, _DEFAULT_ASSET)
    if ws is not None:
        return [(ws, "workshop")]
    mats = _materialized_skill_dirs(root)
    return [(p, "materialized") for p in mats]


def _require_skill(root: Path) -> list[tuple[Path, str]]:
    skills = _resolve_skill_dirs(root)
    if not skills:
        raise FileNotFoundError(
            "未找到 bond-quote-parse Skill。请确认存在 community/finance/workshop/skills/bond-quote-parse"
        )
    return skills


async def load_workshop(agent: ReActAgent, settings: BondAgentSettings) -> LoadedWorkshop:
    """register_skill + LocalFunction 解析工具。"""
    global _loaded

    from openjiuwen.core.runner import Runner

    from bond_assistant.tool.local_parse_tools import build_local_parse_tools

    root = bond_assistant_root()
    skill_dirs = _require_skill(root)

    skill_names: list[str] = []
    skill_sources: list[str] = []
    for skill_dir, source in skill_dirs:
        await agent.register_skill(str(skill_dir))
        skill_names.append(skill_dir.name)
        skill_sources.append(f"{source}:{skill_dir}")
        logger.info("[bond-assistant] registered skill (%s): %s", source, skill_dir)

    tools = build_local_parse_tools()
    tool_names: list[str] = []
    for tool in tools:
        Runner.resource_mgr.add_tool(tool, tag=settings.agent_id)
        agent.ability_manager.add(tool.card)
        tool_names.append(tool.card.name)
        logger.info("[bond-assistant] registered local tool: %s", tool.card.name)

    _loaded = LoadedWorkshop(
        skills=skill_names,
        mcps=[],
        skill_sources=skill_sources,
        mcp_sources=[],
        local_tools=tool_names,
    )
    return _loaded
