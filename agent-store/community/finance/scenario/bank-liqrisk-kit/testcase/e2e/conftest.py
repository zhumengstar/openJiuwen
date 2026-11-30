"""端到端测试共享夹具。

将 `agent/`（liqrisk_engine）、`dryrun/`（config）与 `dryrun/backend/`
（FastAPI app）加入 sys.path，并提供 session 级 FastAPI TestClient。
测试环境强制清除大模型密钥，保证智能分析走内置规则回退。
"""

import os
import sys

import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
AGENT_DIR = os.path.join(ROOT, "agent")
DRYRUN_DIR = os.path.join(ROOT, "dryrun")
BACKEND_DIR = os.path.join(DRYRUN_DIR, "backend")

# 加入 sys.path 尾部（不覆盖已加载的同名模块，规避 G.PSL.03 前插告警）
for _path in (AGENT_DIR, DRYRUN_DIR, BACKEND_DIR):
    if _path not in sys.path:
        sys.path.append(_path)

# 清除大模型环境变量 → generate_analysis_suggestions 必走规则回退
for _var in ("MAAS_API_KEY", "LLM_API_KEY", "MAAS_BASE_URL", "LLM_API_BASE", "MAAS_MODEL", "LLM_MODEL"):
    os.environ.pop(_var, None)


@pytest.fixture(scope="session")
def client():
    """FastAPI 测试客户端（整个会话复用，共享后端 _session 状态）。"""
    from app import app as fastapi_app
    from fastapi.testclient import TestClient

    with TestClient(fastapi_app) as test_client:
        yield test_client


@pytest.fixture
def fresh_session():
    """每个用例开始前重置后端会话状态，返回后端模块。"""
    import app as backend

    backend.reset_session()
    return backend
