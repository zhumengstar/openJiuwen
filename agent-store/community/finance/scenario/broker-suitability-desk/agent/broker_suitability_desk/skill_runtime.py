"""broker-suitability-desk 场景本地路由（仅本包技能，不混入其他场景规则）。"""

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
        ("suitability-match-gate", ["适当性", "风险等级", "匹配"]),
        ("dual-record-checklist", ["双录"]),
        ("margin-risk-script", ["两融", "维保", "追加"]),
        ("account-open-script", ["开户"]),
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

    if skill_id == "suitability-match-gate":
        nums = re.findall(r"\d+", query)
        inv = int(nums[0]) if len(nums) > 0 else 0
        prod = int(nums[1]) if len(nums) > 1 else 0
        return {"investor_risk_level": inv, "product_risk_level": prod, "product_name": "示例产品"}
    if skill_id == "margin-risk-script":
        m2 = re.search(r"(\d+(?:\.\d+)?)", query)
        return {"maintenance_ratio": float(m2.group(1)) if m2 else 0}
    return {"text": query, "body": query}


def run_skill(pack_dir: Path, skill_id: str, payload: dict[str, Any]) -> dict[str, Any]:
    run_py = pack_dir / skill_id / "scripts" / "run.py"
    if not run_py.is_file():
        raise FileNotFoundError(str(run_py))
    return _load_run(run_py)(payload)
