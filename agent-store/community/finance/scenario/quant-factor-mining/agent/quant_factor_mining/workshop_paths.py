"""定位 community/finance/workshop 精品 Skill（scenario 布局）。"""

from __future__ import annotations

from pathlib import Path


def finance_workshop_root(quant_factor_root: Path) -> Path | None:
    """
    返回 community/finance/workshop。

    固定布局：.../finance/scenario/quant-factor-mining/agent → .../finance/workshop
    （agent 根目录的 parents[2] 即 finance）
    """
    root = quant_factor_root.resolve()
    candidate = root.parents[2] / "workshop"
    if candidate.is_dir() and (candidate / "skills").is_dir():
        return candidate.resolve()
    return None


def workshop_skill_dir(quant_factor_root: Path, name: str = "quant-factor-mining") -> Path | None:
    ws = finance_workshop_root(quant_factor_root)
    if ws is None:
        return None
    path = ws / "skills" / name
    return path if (path / "SKILL.md").is_file() else None
