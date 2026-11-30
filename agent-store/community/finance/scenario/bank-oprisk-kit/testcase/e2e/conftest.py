"""端到端测试共享夹具。

将 `agent/`（oprisk_engine）与 `dryrun/backend/`（Flask app）加入 sys.path，
并提供 session 级别的 Flask test_client。
"""

import os
import sys

import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
AGENT_DIR = os.path.join(ROOT, "agent")
BACKEND_DIR = os.path.join(ROOT, "dryrun", "backend")

for _path in (AGENT_DIR, BACKEND_DIR):
    if _path not in sys.path:
        sys.path.extend([_path])


@pytest.fixture(scope="session")
def client():
    """Flask 测试客户端（整个会话复用，共享 _current_session）。"""
    from app import app as flask_app

    flask_app.config["TESTING"] = True
    with flask_app.test_client() as test_client:
        yield test_client
