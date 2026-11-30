"""Queries work on hosts without an operating-system IANA timezone database."""

import os
from pathlib import Path
import subprocess
import sys


def test_news_time_uses_packaged_timezone_data_when_system_has_none() -> None:
    root = Path(__file__).resolve().parents[2]
    environment = os.environ.copy()
    environment["PYTHONTZPATH"] = ""
    environment["PYTHONPATH"] = os.pathsep.join((
        str(root / "src"), str(root.parent / "base" / "src"),
        environment.get("PYTHONPATH", ""),
    ))
    code = """
from task_discovery_builder.query.models import QueryRequest
from task_discovery_builder.query.news_time import resolve_news_time
r = QueryRequest(query_id='query-1', idempotency_key='key-1', question='近期资讯',
    tenant_id='tenant', principal_id='user', purpose='task-discovery',
    scopes=('workcase:read',), timezone='Asia/Shanghai',
    created_at='2026-09-21T09:30:00+08:00')
window = resolve_news_time(r)
print(window.published_from, window.published_before)
"""
    completed = subprocess.run(
        [sys.executable, "-c", code], env=environment, capture_output=True, text=True, check=True,
    )
    assert completed.stdout.strip() == "2026-09-15T00:00:00+08:00 2026-09-22T00:00:00+08:00"
