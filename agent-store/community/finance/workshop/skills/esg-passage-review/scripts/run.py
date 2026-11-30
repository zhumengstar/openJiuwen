"""Deterministic runner for esg-passage-review."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    text = str(payload.get("text") or "")
    themes = ["碳排放", "减排", "员工", "治理", "董事会", "供应链", "生物多样性"]
    present = [t for t in themes if t in text]
    gaps = [t for t in themes if t not in text]
    return {
        "present_themes": present,
        "gap_themes": gaps[:4],
        "summary": f"覆盖{len(present)}个ESG主题词，建议补强：{'、'.join(gaps[:3]) or '无'}",
        "disclaimer": DISCLAIMER,
    }
