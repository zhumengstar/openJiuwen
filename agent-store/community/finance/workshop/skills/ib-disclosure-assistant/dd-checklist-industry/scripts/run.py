"""Deterministic runner for dd-checklist-industry."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    industry = payload.get("industry") or "通用制造"
    deal_type = payload.get("deal_type") or "IPO"
    items = [
        {"category": "业务", "item": f"{industry}核心产品、产能与产销匹配"},
        {"category": "业务", "item": "主要客户/供应商稳定性与集中度"},
        {"category": "财务", "item": "收入确认政策与截止性"},
        {"category": "财务", "item": "关联交易、资金占用与或有事项"},
        {"category": "法律", "item": "诉讼仲裁、处罚与合规资质"},
        {"category": "法律", "item": "土地房产、知识产权权属"},
        {"category": "治理", "item": f"{deal_type}相关三会运作与内控缺陷整改"},
        {"category": "行业", "item": f"{industry}监管政策与准入门槛变化"},
    ]
    return {
        "industry": industry,
        "deal_type": deal_type,
        "item_count": len(items),
        "items": items,
        "usage": "可作为现场尽调任务拆解底稿，完成后勾选并归档证据编号",
        "disclaimer": DISCLAIMER,
    }
