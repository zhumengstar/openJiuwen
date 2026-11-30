"""UT import 路径：优先 agent/bond_quote 包。"""

from __future__ import annotations

import sys
from pathlib import Path

_UT_DIR = Path(__file__).resolve().parent
_BOND_ROOT = _UT_DIR.parents[1]
_AGENT_DIR = _BOND_ROOT / "agent"
_LIB_DIR = _BOND_ROOT / "lib"

for entry in (_AGENT_DIR, _LIB_DIR):
    entry_str = str(entry)
    if entry_str not in sys.path:
        sys.path.append(entry_str)
