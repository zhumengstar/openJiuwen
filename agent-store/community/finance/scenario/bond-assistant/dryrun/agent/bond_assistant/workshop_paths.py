"""定位 community/finance/workshop 精品 Skill。"""

from __future__ import annotations

from pathlib import Path

# dryrun/agent/bond_assistant/workshop_paths.py -> finance = parents[5]
# parents: bond_assistant, agent, dryrun, bond-assistant, scenario, finance
_FINANCE_ROOT = Path(__file__).resolve().parents[5]
_WORKSHOP_ROOT = _FINANCE_ROOT / "workshop"


def finance_workshop_root(_scene_or_agent_root: Path | None = None) -> Path | None:
    if _WORKSHOP_ROOT.is_dir() and (_WORKSHOP_ROOT / "skills").is_dir():
        return _WORKSHOP_ROOT
    return None


def workshop_skill_dir(bond_assistant_root: Path, name: str = "bond-quote-parse") -> Path | None:
    ws = finance_workshop_root(bond_assistant_root)
    if ws is None:
        return None
    path = ws / "skills" / name
    return path if (path / "SKILL.md").is_file() else None
