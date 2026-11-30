"""Deterministic runner for lc-document-checklist."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    required = payload.get("required_docs") or ["发票", "提单", "保单"]
    submitted = payload.get("submitted_docs") or []
    if not submitted and payload.get("text"):
        # naive parse
        submitted = [d for d in required if d in str(payload.get("text"))]
    missing = [d for d in required if d not in submitted]
    return {
        "required_docs": required,
        "submitted_docs": submitted,
        "missing_docs": missing,
        "complete": not missing,
        "summary": "单据齐全" if not missing else f"缺：{'、'.join(missing)}",
        "disclaimer": DISCLAIMER,
    }
