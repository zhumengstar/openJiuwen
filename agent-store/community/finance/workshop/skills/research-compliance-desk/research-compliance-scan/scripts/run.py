"""Deterministic runner for research-compliance-scan."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    import re

    text = str(payload.get("text") or payload.get("body") or "")
    title = payload.get("title") or ""
    flags = []
    rules = [
        (r"保证|不低于|稳赚|绝对收益|保本保收益", "绝对收益/收益承诺类表述"),
        (r"强烈推荐买入|建议.*?买入|必涨", "未授权荐股/诱导性表述"),
        (r"内幕|未公开信息", "敏感信息不当表述"),
    ]
    for pat, label in rules:
        if re.search(pat, text):
            flags.append(label)
    findings = [{"rule": f, "severity": "high" if "收益" in f or "荐股" in f else "medium"} for f in flags]
    summary = f"检出 {len(findings)} 项合规风险提示" if findings else "未检出常见禁语（仍须人工复核）"
    return {
        "title": title,
        "finding_count": len(findings),
        "findings": findings,
        "forbidden_hits": bool(findings),
        "summary": summary,
        "recommendations": ["修订或删除风险表述", "补充风险揭示与评级依据", "合规岗复核后发布"],
        "disclaimer": DISCLAIMER,
    }
