"""定位 community/finance/workshop（固定布局，不逐层回退）。"""

from __future__ import annotations

from pathlib import Path

# 本文件：finance/scenario/<场景>/agent/<包>/workshop_paths.py
# workshop：finance/workshop
_FINANCE_ROOT = Path(__file__).resolve().parents[4]
_WORKSHOP_ROOT = _FINANCE_ROOT / "workshop"


def finance_workshop_root(_assistant_root: Path | None = None) -> Path | None:
    """返回 community/finance/workshop。按固定相对位置取值。"""
    if _WORKSHOP_ROOT.is_dir() and (_WORKSHOP_ROOT / "skills").is_dir():
        return _WORKSHOP_ROOT
    return None


def workshop_skill_dirs(assistant_root: Path, pack_name: str) -> list[Path]:
    ws = finance_workshop_root(assistant_root)
    if ws is None:
        return []
    pack = ws / "skills" / pack_name
    if not pack.is_dir():
        return []
    return [c for c in sorted(pack.iterdir()) if c.is_dir() and (c / "SKILL.md").is_file()]
