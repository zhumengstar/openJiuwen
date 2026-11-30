"""trade-finance-doc-check 场景本地路由（仅本包技能，不混入其他场景规则）。"""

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
        ("lc-document-checklist", ["信用证", "单据清单", "保单"]),
        ("trade-doc-discrepancy", ["不符点", "件数不一致"]),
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

    if skill_id == "lc-document-checklist":
        docs = [d for d in ["发票", "提单", "保单"] if d in query]
        return {
            "required_docs": ["发票", "提单", "保单"],
            "submitted_docs": docs,
            "text": query,
        }
    return {"text": query, "body": query}


def run_skill(pack_dir: Path, skill_id: str, payload: dict[str, Any]) -> dict[str, Any]:
    run_py = pack_dir / skill_id / "scripts" / "run.py"
    if not run_py.is_file():
        raise FileNotFoundError(str(run_py))
    return _load_run(run_py)(payload)
