"""Deterministic runner for aml-investigation-outline."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    narrative = str(payload.get("narrative") or payload.get("text") or "")
    outline = [
        "身份与受益所有人核实（CDD/EDD）",
        "资金来源与用途证明材料清单",
        "近90天交易对手与路径还原",
        "与客户职业/经营情况是否匹配",
        "是否涉及制裁/高风险地区要素",
        "内部上报阈值与时限（如达到）",
    ]
    return {
        "outline": outline,
        "based_on": narrative[:200],
        "priority": "high" if any(x in narrative for x in ("跨境", "购汇", "分散")) else "medium",
        "disclaimer": DISCLAIMER,
    }
