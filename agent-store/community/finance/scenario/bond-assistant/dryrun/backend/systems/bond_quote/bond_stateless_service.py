"""无状态语料解析：复用 scenario agent/bond_quote。"""

from __future__ import annotations

import sys
from pathlib import Path


def _agent_dir() -> Path:
    # .../dryrun/backend/systems/bond_quote -> parents[4]=bond-assistant
    return Path(__file__).resolve().parents[4] / "agent"


def run_stateless_batch(normalized_bccp, diagnostics=None):
    agent_dir = _agent_dir()
    if not agent_dir.is_dir():
        raise FileNotFoundError("未找到 Agent 目录: %s" % agent_dir)
    if str(agent_dir) not in sys.path:
        sys.path.extend([str(agent_dir)])
    from bond_quote.parse_api import batch  # type: ignore

    debug = diagnostics is not None
    out = batch(normalized_bccp, debug=debug)
    if out.get("code") != 200:
        raise ValueError(out.get("message") or "解析失败")
    data = out.get("data") or {}
    if diagnostics is not None and isinstance(data, dict) and data.get("diagnostics"):
        diagnostics.extend(data.get("diagnostics") or [])
    return data
