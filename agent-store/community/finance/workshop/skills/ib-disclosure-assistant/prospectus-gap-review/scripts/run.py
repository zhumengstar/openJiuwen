"""Deterministic runner for prospectus-gap-review."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    section = payload.get("section") or "风险因素"
    text = str(payload.get("text") or "")
    catalog = {
        "风险因素": ["市场竞争", "原材料", "客户集中", "诉讼仲裁", "汇率", "技术迭代"],
        "业务与技术": ["主营构成", "核心技术", "研发投入", "产能"],
    }
    themes = catalog.get(section, catalog["风险因素"])
    present = [t for t in themes if t in text]
    missing = [t for t in themes if t not in text]
    return {
        "section": section,
        "present_themes": present,
        "missing_themes": missing,
        "completeness": "complete" if not missing else "incomplete",
        "review_notes": f"覆盖{len(present)}/{len(themes)}项主题",
        "suggestions": [f"补充「{m}」相关披露与数据口径" for m in missing[:4]],
        "disclaimer": DISCLAIMER,
    }
