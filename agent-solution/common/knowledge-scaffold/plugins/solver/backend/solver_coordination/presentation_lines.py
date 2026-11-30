# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Text lines for the solver sections of the model-facing root context."""

from __future__ import annotations

from typing import Any, Optional


def format_solver_catalog(catalog: Any) -> Optional[list[str]]:
    """Return catalog lines, or ``None`` to let the host render a non-list value."""

    if not catalog:
        return ["- none"]
    if not isinstance(catalog, list):
        return None

    lines: list[str] = []
    for entry in catalog:
        if not isinstance(entry, dict):
            continue
        operation_key = _compact_inline_text(entry.get("operation_key"))
        if not operation_key:
            continue
        model_id = _compact_inline_text(entry.get("decision_model_id"))
        problem_family = _compact_inline_text(entry.get("problem_family"))
        detail_parts = []
        if model_id:
            detail_parts.append("decision_model: {}".format(model_id))
        if problem_family:
            detail_parts.append("problem_family: {}".format(problem_family))
        details = "; ".join(detail_parts)
        lines.append("- {}{}".format(operation_key, " ({})".format(details) if details else ""))
    return lines or ["- none"]


def format_solver_summary(catalog: Any) -> Optional[list[str]]:
    """Render progressive solver discovery metadata without schema bodies."""

    if not catalog:
        return ["- none"]
    if not isinstance(catalog, list):
        return None

    lines: list[str] = []
    for entry in catalog:
        if not isinstance(entry, dict):
            continue
        operation_key = _compact_inline_text(entry.get("operation_key"))
        if not operation_key:
            continue
        details: list[str] = []
        model_id = _compact_inline_text(entry.get("decision_model_id"))
        family = _compact_inline_text(entry.get("problem_family"))
        policy = _compact_inline_text(entry.get("load_policy"))
        next_action = entry.get("next_action")
        if model_id:
            details.append("decision_model: {}".format(model_id))
        if family:
            details.append("problem_family: {}".format(family))
        if policy:
            details.append("load_policy: {}".format(policy))
        if isinstance(next_action, dict):
            resource = _compact_inline_text(next_action.get("resource"))
            key = _compact_inline_text(next_action.get("key"))
            if resource and key:
                details.append(
                    "next_action: ontology_context(resource={}, key={})".format(
                        resource,
                        key,
                    )
                )
        lines.append(
            "- {}{}".format(
                operation_key,
                " ({})".format("; ".join(details)) if details else "",
            )
        )
    return lines or ["- none"]


def _compact_inline_text(value: Any) -> str:
    return " ".join(str(value or "").split())
