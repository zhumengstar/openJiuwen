"""Deterministic runner for reg-rule-brief."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    title = payload.get("title") or "监管规则摘录"
    excerpt = str(payload.get("rule_excerpt") or payload.get("text") or "")
    question = payload.get("question") or "请解读要点"
    bullets = []
    if excerpt:
        for part in excerpt.replace("。", "。\n").split("\n"):
            part = part.strip()
            if part:
                bullets.append(part)
    bullets = bullets[:5] or ["摘录为空，请粘贴规则原文后再解读"]
    return {
        "title": title,
        "question": question,
        "key_points": bullets,
        "obligations": ["对照内部制度修订", "组织相关岗位培训", "保留解读与落地留痕"],
        "citation": excerpt[:500],
        "disclaimer": DISCLAIMER,
    }
