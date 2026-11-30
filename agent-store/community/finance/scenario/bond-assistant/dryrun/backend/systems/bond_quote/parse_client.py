"""房间 / API 解析入口：调用 Agent 侧 bond_quote 编排。"""

from __future__ import annotations

import os

from systems.bond_quote.bond_stateless_service import run_stateless_batch


def parse_batch(payload: dict) -> dict:
    return run_stateless_batch(payload)


def parse_service_ready() -> bool:
    return bool(
        (os.environ.get("BOND_QUOTE_API_URL") or "").strip()
        and (os.environ.get("BOND_QUOTE_API_KEY") or "").strip()
        and (os.environ.get("BOND_QUOTE_MODEL_ID") or "").strip()
    )


# 兼容旧 import 名
remote_parse_batch = parse_batch
remote_health = parse_service_ready


def parse_upstream_url() -> str:
    return "bond-quote-parse"
