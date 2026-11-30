"""Deterministic runner for convertible-terms-digest."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    text = str(payload.get("text") or "")
    fields = {
        "conversion_price": "转股价" in text or "转股价格" in text,
        "call": "赎回" in text,
        "put": "回售" in text,
        "reset": "下修" in text or "向下修正" in text,
    }
    present = [k for k, v in fields.items() if v]
    return {
        "detected_clauses": present,
        "digest": "已识别：" + ("、".join(present) if present else "未识别关键条款关键词，请粘贴募集说明书条款段"),
        "focus": ["转股溢价", "强赎触发", "下修条件与次数"],
        "disclaimer": DISCLAIMER,
    }
