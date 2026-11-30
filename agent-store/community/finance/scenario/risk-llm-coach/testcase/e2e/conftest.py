"""端到端测试共享夹具：注入 agent 与 dryrun/backend 路径。"""

import os
import sys

import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
AGENT_DIR = os.path.join(ROOT, "agent")
DRYRUN_DIR = os.path.join(ROOT, "dryrun")
BACKEND_DIR = os.path.join(DRYRUN_DIR, "backend")

for _p in (AGENT_DIR, DRYRUN_DIR, BACKEND_DIR):
    if _p not in sys.path:
        sys.path.append(_p)

# 端到端固定不使用大模型（保证确定性走规则与回退模板）
os.environ["LLM_ENABLED"] = "false"


@pytest.fixture(scope="session")
def client():
    """FastAPI 测试客户端。"""
    from app import app
    from fastapi.testclient import TestClient

    with TestClient(app) as c:
        yield c
