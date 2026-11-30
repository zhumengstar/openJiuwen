"""Deterministic runner for announcement-element-check."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    import re

    text = str(payload.get("text") or "")
    atype = payload.get("announcement_type") or "通用"
    required_map = {
        "对外投资": ["投资标的", "投资金额", "资金来源", "决策程序"],
        "通用": ["披露主体", "事项概述", "决策程序"],
    }
    keys = required_map.get(atype, required_map["通用"])
    missing = []
    for k in keys:
        if k == "投资金额" and not re.search(r"\d+(?:\.\d+)?\s*(?:亿|万)?元", text):
            missing.append(k)
        elif k != "投资金额" and k not in text:
            # soft: keyword presence
            aliases = {
                "投资标的": ["子公司", "标的", "项目"],
                "资金来源": ["自有资金", "募集", "贷款"],
                "决策程序": ["董事会", "股东会", "审议"],
                "披露主体": ["公司", "本司"],
                "事项概述": ["拟", "将", "关于"],
            }
            al = aliases.get(k, [k])
            if not any(a in text for a in al):
                missing.append(k)
    return {
        "announcement_type": atype,
        "required_fields": keys,
        "missing_fields": missing,
        "completeness": "complete" if not missing else "incomplete",
        "summary": "要素齐全" if not missing else f"缺漏：{'、'.join(missing)}",
        "disclaimer": DISCLAIMER,
    }
