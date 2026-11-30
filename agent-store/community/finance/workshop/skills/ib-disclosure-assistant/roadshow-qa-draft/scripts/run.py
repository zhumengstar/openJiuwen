"""Deterministic runner for roadshow-qa-draft."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    topic = payload.get("topic") or payload.get("company") or "发行人"
    context = str(payload.get("context") or payload.get("text") or "")
    seeds = [
        ("成长性", "请说明未来三年收入增长的主要驱动与可验证指标。"),
        ("竞争", "相对同业的核心差异化与可维持性是什么？"),
        ("风险", "最主要的经营风险及缓释措施？"),
        ("用途", "募集资金投向与产能消化匹配关系？"),
    ]
    qa = []
    for theme, q in seeds:
        a = f"请结合材料中关于「{theme}」的表述作答。"
        if context:
            a = f"建议引用材料要点作答（已提供{len(context)}字上下文）。"
        qa.append({"theme": theme, "question": q, "answer_outline": a})
    return {
        "topic": topic,
        "qa_count": len(qa),
        "qa_bank": qa,
        "disclaimer": DISCLAIMER,
    }
