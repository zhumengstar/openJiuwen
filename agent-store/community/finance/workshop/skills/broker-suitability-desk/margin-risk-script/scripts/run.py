"""Deterministic runner for margin-risk-script."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    ratio = float(payload.get("maintenance_ratio") or payload.get("ratio") or 0)
    # accept 1.5 or 150
    if ratio > 10:
        ratio = ratio / 100.0
    level = "safe"
    if ratio and ratio < 1.3:
        level = "danger"
    elif ratio and ratio < 1.5:
        level = "warn"
    scripts = {
        "safe": "当前维持担保比例处于相对安全区间，请继续关注标的波动与集中度。",
        "warn": "维持担保比例已接近警戒，请提示客户关注追加保证金或减仓安排，并说明时限。",
        "danger": "维持担保比例偏低，应立即提示追加保证金/处置风险，并按流程升级。",
    }
    return {
        "maintenance_ratio": ratio,
        "level": level,
        "script": scripts.get(level) or scripts.get("safe", ""),
        "actions": ["核实最新担保品市值", "告知追加金额与时限", "系统留痕并复核"],
        "disclaimer": DISCLAIMER,
    }
