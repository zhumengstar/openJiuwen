"""加载 quant-factor-mining Skill：优先引用 finance/workshop；本场景不加载 MCP。"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING

from quant_factor_mining.config import quant_factor_root
from quant_factor_mining.workshop_paths import workshop_skill_dir

if TYPE_CHECKING:
    from openjiuwen.core.single_agent import ReActAgent

    from quant_factor_mining.config import QuantFactorAgentSettings

logger = logging.getLogger(__name__)

_loaded: LoadedWorkshop | None = None
_DEFAULT_ASSET = "quant-factor-mining"


@dataclass
class LoadedWorkshop:
    skills: list[str] = field(default_factory=list)
    skill_sources: list[str] = field(default_factory=list)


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
    return [(p, "materialized") for p in _materialized_skill_dirs(root)]


async def load_workshop(agent: ReActAgent, settings: QuantFactorAgentSettings) -> LoadedWorkshop:
    """register_skill；本场景不加载 MCP。"""
    global _loaded
    del settings

    root = quant_factor_root()
    skill_dirs = _resolve_skill_dirs(root)
    if not skill_dirs:
        raise FileNotFoundError(
            "未找到 quant-factor-mining Skill。"
            "请确认存在 community/finance/workshop/skills/quant-factor-mining/SKILL.md"
        )

    skill_names: list[str] = []
    skill_sources: list[str] = []
    for skill_dir, source in skill_dirs:
        await agent.register_skill(str(skill_dir))
        skill_names.append(skill_dir.name)
        skill_sources.append(f"{source}:{skill_dir}")
        logger.info("[quant-factor-mining] registered skill (%s): %s", source, skill_dir)

    _loaded = LoadedWorkshop(skills=skill_names, skill_sources=skill_sources)
    return _loaded
