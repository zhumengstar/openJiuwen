"""Deterministic runner for trade-doc-discrepancy."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    issues = []
    text = str(payload.get("text") or "")
    invoice = payload.get("invoice_amount")
    bl_note = payload.get("bl_note") or ""
    if invoice and bl_note and str(invoice) not in bl_note:
        issues.append({"type": "金额/描述不一致", "detail": "发票金额未在提单或其他单据中得到一致体现"})
    if "件数" in text and "不一致" in text:
        issues.append({"type": "件数不符", "detail": "装箱单与提单件数不一致"})
    if "缺" in text:
        issues.append({"type": "缺单", "detail": "存在单据缺失描述"})
    if not issues and text:
        issues.append({"type": "待人工核验", "detail": "已接收描述，请对照信用证条款逐条勾稽"})
    return {
        "discrepancy_count": len(issues),
        "discrepancies": issues,
        "recommendation": "不符点须书面提示并决定接受/拒付/改单",
        "disclaimer": DISCLAIMER,
    }
