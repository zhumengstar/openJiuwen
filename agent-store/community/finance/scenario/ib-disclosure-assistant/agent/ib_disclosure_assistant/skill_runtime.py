"""ib-disclosure-assistant 场景本地路由（仅本包技能，不混入其他场景规则）。"""

from __future__ import annotations

import importlib.util
import json
import logging
import re
from pathlib import Path
from typing import Any

logger = logging.getLogger(__name__)


def _load_run(run_py: Path):
    spec = importlib.util.spec_from_file_location(run_py.parent.parent.name + "_run", run_py)
    if not spec or not spec.loader:
        raise RuntimeError(f"cannot load module from {run_py}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.run


def route_skill(query: str, skill_ids: list[str]) -> str:
    q = query or ""
    rules = [
        ("disclosure-cross-check", ["口径", "一致性", "营收"]),
        ("prospectus-gap-review", ["招股书", "风险因素"]),
        ("dd-checklist-industry", ["尽调", "checklist", "DD"]),
        ("roadshow-qa-draft", ["路演", "问答"]),
    ]
    for sid, keys in rules:
        if sid in skill_ids and any(k in q for k in keys):
            return sid
    return skill_ids[0] if skill_ids else ""


def extract_payload(query: str, skill_id: str) -> dict[str, Any]:
    m = re.search(r"\{[\s\S]*\}", query)
    if m:
        try:
            return json.loads(m.group(0))
        except Exception as ex:
            logger.debug("json payload parse failed: %s", ex)

    if skill_id == "disclosure-cross-check" and ("营收" in query or "12.3" in query):
        return {
            "company": "示例股份",
            "docs": [
                {"name": "招股书", "claim": "2024年营业收入 12.3 亿元"},
                {"name": "年报", "claim": "2024年营业收入 11.8 亿元"},
            ],
        }
    return {"text": query, "narrative": query, "body": query}


def run_skill(pack_dir: Path, skill_id: str, payload: dict[str, Any]) -> dict[str, Any]:
    run_py = pack_dir / skill_id / "scripts" / "run.py"
    if not run_py.is_file():
        raise FileNotFoundError(str(run_py))
    return _load_run(run_py)(payload)
