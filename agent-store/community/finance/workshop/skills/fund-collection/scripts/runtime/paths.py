"""Skill 根目录路径（scripts/runtime → skill root）。"""
from __future__ import annotations

from pathlib import Path

# scripts/runtime/paths.py → parents[0]=runtime, [1]=scripts, [2]=skill root
SKILL_ROOT = Path(__file__).resolve().parents[2]
