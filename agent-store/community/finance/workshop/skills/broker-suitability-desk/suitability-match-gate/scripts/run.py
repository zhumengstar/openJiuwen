"""Deterministic runner for suitability-match-gate."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    inv = int(payload.get("investor_risk_level") or 0)
    prod = int(payload.get("product_risk_level") or 0)
    name = payload.get("product_name") or "目标产品"
    match = inv >= prod and inv > 0 and prod > 0
    action = "allow_with_disclosure" if match else "block_or_escalate"
    return {
        "product_name": name,
        "investor_risk_level": inv,
        "product_risk_level": prod,
        "match": match,
        "action": action,
        "text": (
            f"投资者风险等级R{inv} vs 产品风险等级R{prod}："
            + ("匹配，须完成风险揭示与确认。" if match else "不匹配，应拦截或升级人工双录确认。")
        ),
        "hitl_required": not match,
        "disclaimer": DISCLAIMER,
    }
