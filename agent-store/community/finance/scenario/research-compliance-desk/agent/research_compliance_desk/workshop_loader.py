from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import TYPE_CHECKING

from research_compliance_desk.config import assistant_root
from research_compliance_desk.workshop_paths import workshop_skill_dirs

if TYPE_CHECKING:
    from openjiuwen.core.single_agent import ReActAgent

    from research_compliance_desk.config import AgentSettings

logger = logging.getLogger(__name__)
_loaded = None


@dataclass
class LoadedWorkshop:
    skills: list[str] = field(default_factory=list)
    skill_sources: list[str] = field(default_factory=list)
    skill_dirs: list = field(default_factory=list)


def get_loaded_workshop() -> LoadedWorkshop:
    return _loaded or LoadedWorkshop()


async def load_workshop(agent: ReActAgent | None, settings: AgentSettings) -> LoadedWorkshop:
    global _loaded
    root = assistant_root()
    # dryrun root: prefer scenario parent workshop via parents
    dirs = workshop_skill_dirs(root, settings.skill_pack)
    if not dirs:
        # try scenario-relative from agent dir
        from pathlib import Path

        alt = Path(__file__).resolve().parents[2]  # scenario id
        # file at scenario/id/agent/pkg -> parents[2]=scenario? parents[1]=agent, parents[2]=id, parents[3]=scenario
        scen = Path(__file__).resolve().parents[2]
        ws = scen.parent.parent / "workshop" / "skills" / settings.skill_pack
        # Path: .../scenario/<id>/agent/<pkg>/workshop_loader.py
        # parents[0]=pkg, [1]=agent, [2]=<id>, [3]=scenario, [4]=finance
        scen_id = Path(__file__).resolve().parents[2]
        finance = Path(__file__).resolve().parents[4]
        ws = finance / "workshop" / "skills" / settings.skill_pack
        if ws.is_dir():
            dirs = [c for c in sorted(ws.iterdir()) if c.is_dir() and (c / "SKILL.md").is_file()]
    if not dirs:
        raise FileNotFoundError(f"未找到 workshop/skills/{settings.skill_pack}")
    names = []
    sources = []
    if agent is not None:
        for d in dirs:
            await agent.register_skill(str(d))
            names.append(d.name)
            sources.append(f"workshop:{d}")
            logger.info("[%s] skill %s", settings.agent_id, d)
    else:
        names = [d.name for d in dirs]
        sources = [f"workshop:{d}" for d in dirs]
    _loaded = LoadedWorkshop(skills=names, skill_sources=sources, skill_dirs=dirs)
    return _loaded
