"""E2E：直连 FACTOR_MINING_UPSTREAM HTTP。"""

from __future__ import annotations

import json
import os
from pathlib import Path

import pytest
import requests

_E2E_ROOT = Path(__file__).resolve().parent
_DRYRUN_ROOT = _E2E_ROOT.parents[1]
_env = _DRYRUN_ROOT / ".env"
if _env.is_file():
    try:
        from dotenv import load_dotenv

        load_dotenv(_env, override=False)
    except ImportError:
        pass


def upstream_base() -> str:
    url = (os.environ.get("FACTOR_MINING_UPSTREAM") or "").strip().rstrip("/")
    if not url:
        pytest.skip("未设置 FACTOR_MINING_UPSTREAM")
    return url


@pytest.fixture(scope="session")
def factor_upstream():
    base = upstream_base()
    ok = False
    for path in ("/api/health", "/api/factor-mining/health"):
        try:
            resp = requests.get(base + path, timeout=15)
            if resp.ok:
                ok = True
                break
        except requests.RequestException:
            continue
    if not ok:
        pytest.skip("上游不可达: %s" % base)
    return base


def post_json(upstream: str, path: str, body: dict, timeout: int = 120):
    return requests.post(
        upstream.rstrip("/") + path,
        json=body,
        headers={"Content-Type": "application/json", "Accept": "application/json"},
        timeout=timeout,
    )


def load_case_files(case_dir: Path):
    inp = json.loads((case_dir / "input.json").read_text(encoding="utf-8"))
    exp = json.loads((case_dir / "expected.json").read_text(encoding="utf-8"))
    return inp, exp
