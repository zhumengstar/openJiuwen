"""bond-quote-parse CLI 统一 import 路径引导。"""

from __future__ import annotations

import sys
from pathlib import Path

_SCRIPTS = Path(__file__).resolve().parent
_SKILL = _SCRIPTS.parent
# skills -> workshop -> finance
_FINANCE = _SKILL.parents[2]
_AGENT = _FINANCE / "scenario" / "bond-assistant" / "agent"

for _entry in (_SCRIPTS, _AGENT):
    _path = str(_entry)
    if _path not in sys.path:
        sys.path.extend([_path])
