from __future__ import annotations

# 本场景独立副本，不依赖其他场景公共包
import re
from pathlib import Path


def skill_title_zh(skill_dir: Path, fallback: str = "") -> str:
    md = skill_dir / "SKILL.md"
    if not md.is_file():
        return fallback or skill_dir.name
    text = md.read_text(encoding="utf-8", errors="ignore")
    m = re.search(r"^title_zh:\s*[\"']?(.+?)[\"']?\s*$", text, re.M)
    if m:
        return m.group(1).strip()
    m = re.search(r"^#\s+(.+)$", text, re.M)
    if m:
        return m.group(1).strip()
    return fallback or skill_dir.name


def catalog_from_dirs(skill_dirs: list[Path]) -> list[dict]:
    out = []
    for d in skill_dirs:
        out.append({"id": d.name, "title_zh": skill_title_zh(d), "path": str(d)})
    return out
