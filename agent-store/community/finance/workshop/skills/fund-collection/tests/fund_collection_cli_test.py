#!/usr/bin/env python3
"""资金归集 Skill CLI 测试入口（完整包解压后可直接运行）。"""
from __future__ import annotations

import runpy
import sys
from pathlib import Path

_ROOT = Path(__file__).resolve().parents[1]
_SCRIPTS = _ROOT / "scripts"
for p in (_ROOT, _SCRIPTS):
    if str(p) not in sys.path:
        sys.path.append(str(p))

if __name__ == "__main__":
    runpy.run_path(
        str(_ROOT / "tests" / "e2e" / "interactive" / "cli_chat_loop.py"),
        run_name="__main__",
    )
