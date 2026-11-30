"""Deterministic runner for aml-case-structurer."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    narrative = str(payload.get("narrative") or payload.get("text") or "")
    tags = []
    for k, lab in [
        ("分散", "多账户/分散转入"),
        ("购汇", "购汇/跨境"),
        ("立即", "快进快出"),
        ("接近", "临近大额阈值"),
        ("现金", "大额现金"),
    ]:
        if k in narrative:
            tags.append(lab)
    return {
        "narrative": narrative,
        "risk_tags": tags or ["待进一步识别"],
        "entities": {"customer": payload.get("customer") or "未命名客户"},
        "timeline_hint": "请补充交易时间序列、对手方与资金用途说明",
        "structuring_complete": bool(narrative),
        "disclaimer": DISCLAIMER,
    }
