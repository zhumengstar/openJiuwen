"""E2E 脚本/工具的统一 import 路径引导（集中 sys.path，避免多处散落）。"""

from __future__ import annotations

import sys
from pathlib import Path

_E2E_DIR = Path(__file__).resolve().parent
_BOND_ROOT = _E2E_DIR.parents[1]
_AGENT_DIR = _BOND_ROOT / "agent"
_SCRIPTS_DIR = _BOND_ROOT / "scripts"

for _entry in (_E2E_DIR, _AGENT_DIR, _SCRIPTS_DIR):
    _entry_str = str(_entry)
    if _entry_str not in sys.path:
        sys.path.extend([_entry_str])
