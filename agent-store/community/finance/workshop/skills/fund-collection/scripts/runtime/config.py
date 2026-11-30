"""Skill configuration — Versatile URL aligned with openJiuwen examples."""
from __future__ import annotations

import os

# Mock / local defaults for pytest & CLI (override via env for real Versatile)
VERSATILE_BASE_URL = os.environ.get(
    "VERSATILE_URL",
    "https://__YOUR_VERSATILE_HOST__:__YOUR_PORT__/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}",
)
VERSATILE_PROJECT_ID = os.environ.get("VERSATILE_PROJECT_ID", "mock_project_id")
VERSATILE_AGENT_ID = os.environ.get("VERSATILE_AGENT_ID", "mock-agent-id")
VERSATILE_QUERY_TYPE = os.environ.get("VERSATILE_QUERY_TYPE", "controller")
VERSATILE_WORKSPACE_ID = os.environ.get("VERSATILE_WORKSPACE_ID", "10")

AMOUNT_MIN = 100.0
AMOUNT_MAX = 100_000.0
MAX_AMOUNT_MODIFICATIONS = 2
MAX_PLANS = 3
MONEY_EPS = 1e-6

# 完整包 CLI/pytest 默认落盘；生产请设置 FUND_COLLECTION_LOG_DIR
LOG_DIR = os.environ.get("FUND_COLLECTION_LOG_DIR", "tests/logs")

COMMAND_GET_MYCARD_NO = "GET_MYCARD_NO"
COMMAND_GET_MYCARD_INFO = "GET_MYCARD_INFO"
COMMAND_GET_MYALLCARD_INFO = "GET_MYALLCARD_INFO"
COMMAND_GET_ACCOUNT_BALANCE = "GET_ACCOUNT_BALANCE"
COMMAND_QUICK_TRANSFER = "QUICK_TRANSFER"

INTENT_QUERY_ACCOUNT = "Query_Account"
INTENT_QUICK_TRANSFER = "Quick_Transfer"

# call_versatile query_intent 中文值（对齐 Versatile 查询意图约定）
CALL_VERSATILE_INTENT_QUERY = "查询账户余额"
CALL_VERSATILE_INTENT_TRANSFER = "快速转账"

NORMALIZE_SCRIPT = "python scripts/normalize_result.py --cmd {command}"
