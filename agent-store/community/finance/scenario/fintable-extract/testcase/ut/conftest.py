"""UT conftest — 将 backend 目录加入 sys.path"""

import sys
from pathlib import Path

_UT_DIR = Path(__file__).resolve().parent
_BACKEND_DIR = _UT_DIR.parents[1] / "dryrun" / "backend"

if str(_BACKEND_DIR) not in sys.path:
    sys.path.append(str(_BACKEND_DIR))
