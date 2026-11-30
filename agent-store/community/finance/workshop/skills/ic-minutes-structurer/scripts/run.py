"""Deterministic runner for ic-minutes-structurer."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    text = str(payload.get("text") or "")
    decisions = []
    followups = []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        if any(x in line for x in ("同意", "通过", "否决", "暂缓")):
            decisions.append(line)
        if any(x in line for x in ("跟进", "补充", "下次", "负责")):
            followups.append(line)
    return {
        "decision_items": decisions or ["未解析到明确决议句，请提供条目化纪要"],
        "followups": followups,
        "disclaimer": DISCLAIMER,
    }
