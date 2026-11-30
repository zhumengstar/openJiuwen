"""Deterministic runner for dual-record-checklist."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    product = payload.get("product_name") or "金融产品"
    items = [
        "核验客户身份与风险承受能力评估结果在有效期内",
        f"完整朗读/展示「{product}」风险等级与不适当匹配后果",
        "提示投资风险、流动性限制与费用结构",
        "确认客户已知晓并自愿承担风险（可追问确认句）",
        "保留双录起止时间、工号、会话编号等留痕字段",
    ]
    return {
        "product_name": product,
        "checklist": items,
        "item_count": len(items),
        "pass_rule": "任一项未完成不得进入下单确认环节",
        "disclaimer": DISCLAIMER,
    }
