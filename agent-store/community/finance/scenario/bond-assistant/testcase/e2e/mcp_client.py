"""E2E：调用场景 Agent 解析编排。"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any


def _agent_dir() -> Path:
    here = Path(__file__).resolve()
    for p in here.parents:
        cand = p / "scenario" / "bond-assistant" / "agent"
        if (cand / "bond_quote" / "parse_api.py").is_file():
            return cand
        cand2 = p / "agent"
        if (cand2 / "bond_quote" / "parse_api.py").is_file() and (p / "dryrun").is_dir():
            return cand2
    raise FileNotFoundError("未找到 scenario/bond-assistant/agent")


def parse_bccp(bccp: dict) -> dict[str, Any]:
    agent = _agent_dir()
    if str(agent) not in sys.path:
        sys.path.extend([str(agent)])
    from bond_quote.parse_api import batch

    out = batch(bccp)
    if out.get("code") != 200:
        raise AssertionError("解析失败: %s" % (out.get("message") or out))
    return out.get("data") or {}


# 兼容旧测试名
parse_bccp_via_mcp = parse_bccp


def parse_upstream_url() -> str:
    return "bond-quote-parse"
