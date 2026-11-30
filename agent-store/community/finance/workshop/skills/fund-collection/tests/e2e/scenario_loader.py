"""Load acceptance scenarios from tests/e2e/testcases/testcase-NN/case.json."""
from __future__ import annotations

import json
from pathlib import Path

TESTCASES_DIR = Path(__file__).resolve().parent / "testcases"


def load_case_files() -> list[dict]:
    cases: list[dict] = []
    if not TESTCASES_DIR.is_dir():
        return cases
    for path in sorted(TESTCASES_DIR.glob("testcase-*/case.json")):
        with path.open(encoding="utf-8") as f:
            cases.append(json.load(f))
    return cases


def load_scenarios() -> dict[str, dict]:
    """Index by testcase-NN id and legacy alias (T1…T10)."""
    by_key: dict[str, dict] = {}
    for case in load_case_files():
        normalized = {
            "id": case["id"],
            "alias": case.get("alias", ""),
            "category": case.get("category", ""),
            "description": case.get("title") or case.get("description", ""),
            "title": case.get("title", ""),
            "userId": case["userId"],
            "amount": case["amount"],
            "productId": case["productId"],
            "confirmations": list(case.get("confirmations") or []),
            "expect": dict(case.get("expect") or {}),
        }
        by_key[case["id"]] = normalized
        alias = case.get("alias")
        if alias:
            by_key[alias] = normalized
    return by_key
