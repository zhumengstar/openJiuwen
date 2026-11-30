"""Deterministic runner for peer-comps-narrative."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    peers = payload.get("peers") or []
    subject = payload.get("subject") or "标的公司"
    if not peers:
        peers = [{"name": "同业A", "note": "规模相近"}, {"name": "同业B", "note": "产品结构相似"}]
    lines = [f"- {p.get('name')}: {p.get('note') or '待补充对比维度'}" for p in peers]
    return {
        "subject": subject,
        "peer_count": len(peers),
        "narrative": f"围绕{subject}的可比对照：\n" + "\n".join(lines),
        "dimensions": ["业务结构", "成长性", "盈利能力", "估值锚点（定性）"],
        "disclaimer": DISCLAIMER,
    }
