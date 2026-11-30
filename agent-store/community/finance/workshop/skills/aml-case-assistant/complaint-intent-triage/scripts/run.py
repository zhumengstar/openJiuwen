"""Deterministic runner for complaint-intent-triage."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    text = str(payload.get("text") or "")
    cat = "其他"
    for key, label in [
        ("佣金", "费用争议"),
        ("强平", "两融/强平"),
        ("诱导", "销售适当性"),
        ("系统", "系统故障"),
        ("泄露", "信息安全"),
    ]:
        if key in text:
            cat = label
            break
    urgency = "high" if any(x in text for x in ("律师", "投诉证监会", "媒体")) else "normal"
    return {
        "category": cat,
        "urgency": urgency,
        "next_step": "登记工单并在时限内首响；高紧急须升级合规/客诉主管",
        "disclaimer": DISCLAIMER,
    }
