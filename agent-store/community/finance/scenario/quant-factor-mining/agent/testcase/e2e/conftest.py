"""E2E：本地 Skill + factor_core 流水线（无 MCP / 无远端上游）。"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

_E2E_ROOT = Path(__file__).resolve().parent
_AGENT_ROOT = _E2E_ROOT.parents[1]


@pytest.fixture(scope="session", autouse=True)
def _ensure_pkg_path():
    import sys

    if str(_AGENT_ROOT) not in sys.path:
        sys.path.append(str(_AGENT_ROOT))


def load_case_files(case_dir: Path):
    inp = json.loads((case_dir / "input.json").read_text(encoding="utf-8"))
    exp = json.loads((case_dir / "expected.json").read_text(encoding="utf-8"))
    return inp, exp
