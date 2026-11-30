"""Deterministic runner for disclosure-cross-check."""

from __future__ import annotations

from typing import Any

DISCLAIMER = "本输出仅供业务辅助与演示，不构成投资建议、法律意见或监管结论。关键决策须人工复核。"


def run(payload: dict[str, Any]) -> dict[str, Any]:
    docs = payload.get("docs") or []
    # allow text mode
    if not docs and payload.get("text"):
        docs = [{"name": "文档A", "claim": str(payload.get("text"))}]
    conflicts = []
    claims = [(d.get("name") or f"doc{i}", str(d.get("claim") or "")) for i, d in enumerate(docs)]
    for i, (n1, c1) in enumerate(claims):
        for n2, c2 in claims[i + 1:]:
            for metric in ("营业收入", "净利润", "总资产"):
                if metric in c1 and metric in c2 and c1 != c2:
                    conflicts.append(
                        {
                            "metric": metric,
                            "left": {"doc": n1, "claim": c1},
                            "right": {"doc": n2, "claim": c2},
                            "note": "口径或数值不一致，请核对原始报表与附注",
                        }
                    )
    return {
        "company": payload.get("company") or "",
        "conflict_count": len(conflicts),
        "conflicts": conflicts,
        "summary": f"发现{len(conflicts)}处潜在不一致" if conflicts else "未发现明显冲突（非审计结论）",
        "disclaimer": DISCLAIMER,
    }
