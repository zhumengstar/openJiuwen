"""Deterministic runner for account-open-script."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    account_type = payload.get("account_type") or "普通A股账户"
    steps = [
        f"确认拟开立账户类型：{account_type}",
        "核验身份证件、影像与联网核查结果",
        "完成风险测评与投资者分类告知",
        "讲解账户权限、费用与禁止事项",
        "签署协议并完成双录（如适用）",
        "回访与激活确认",
    ]
    return {
        "account_type": account_type,
        "steps": steps,
        "materials": ["身份证", "银行卡", "已签署业务协议"],
        "disclaimer": DISCLAIMER,
    }
