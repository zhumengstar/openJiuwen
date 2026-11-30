"""Inspection configuration (FEAT-003)."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

DEFAULT_COMPLETENESS_DESCRIPTION = (
    "表达完整指：用户当前轮 query 是一句可独立理解的请求或陈述，"
    "不因明显截断、占位残缺或仅有语气词而无法判断其业务意图。"
    "若 query 以未完成的半截话结束、仅含省略号/占位符、"
    "或缺少理解意图所必需的关键对象且无法从字面补全，则判为不完整。"
)


@dataclass
class ResolvedInspectionConfig:
    completeness_description: str = DEFAULT_COMPLETENESS_DESCRIPTION
    prompt: str | None = None
    checker_kind: str = "llm"  # llm | mock


def resolve_inspection_config(raw: dict[str, Any] | None) -> ResolvedInspectionConfig:
    raw = raw or {}
    desc = raw.get("completeness_description") or raw.get("explanatory_description")
    if desc is None or str(desc).strip() == "":
        desc = DEFAULT_COMPLETENESS_DESCRIPTION
    else:
        desc = str(desc)
    kind = str(raw.get("checker", raw.get("generator", "llm"))).lower()
    if kind not in {"llm", "mock"}:
        kind = "llm"
    prompt = raw.get("prompt")
    if prompt is not None:
        prompt = str(prompt)
    return ResolvedInspectionConfig(
        completeness_description=desc,
        prompt=prompt,
        checker_kind=kind,
    )
