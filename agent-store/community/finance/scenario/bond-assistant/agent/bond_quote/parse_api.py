"""解析门面：供 Agent 工具与 DryRun / CLI 调用。"""

from __future__ import annotations

import json
from typing import Any


def get_input_template(template_format: str = "markdown", variant: str = "empty") -> dict[str, Any]:
    from bond_quote.bond_bccp_templates import render_template_for_api

    fmt = (template_format or "markdown").strip().lower()
    var = (variant or "empty").strip().lower()
    try:
        data = render_template_for_api(fmt, var)
    except Exception as ex:
        return {"code": 400, "message": str(ex), "data": None}
    return {"code": 200, "message": "ok", "data": data}


def list_templates() -> dict[str, Any]:
    from bond_quote.bond_bccp_templates import list_templates_meta

    return {"code": 200, "message": "ok", "data": list_templates_meta()}


def schema() -> dict[str, Any]:
    from bond_quote.bond_bccp import bccp_schema_document

    return {"code": 200, "message": "ok", "data": bccp_schema_document()}


def validate(bccp: dict[str, Any]) -> dict[str, Any]:
    from bond_quote.bond_bccp import validate_and_normalize_bccp

    result = validate_and_normalize_bccp(bccp)
    if not result.ok:
        return {
            "code": 400,
            "message": "validation_failed",
            "data": {"errors": result.errors, "warnings": result.warnings},
        }
    return {
        "code": 200,
        "message": "ok",
        "data": {
            "normalized": result.normalized,
            "warnings": result.warnings,
        },
    }


def batch(bccp: dict[str, Any], *, debug: bool = False) -> dict[str, Any]:
    from bond_quote.bond_bccp import validate_and_normalize_bccp
    from bond_quote.bond_stateless_service import run_stateless_batch

    result = validate_and_normalize_bccp(bccp)
    if not result.ok:
        return {
            "code": 400,
            "message": "validation_failed",
            "data": {"errors": result.errors, "warnings": result.warnings},
        }
    diag = [] if debug else None
    try:
        data = run_stateless_batch(result.normalized, diagnostics=diag)
    except Exception as ex:
        return {"code": 500, "message": str(ex), "data": None}
    if diag is not None and isinstance(data, dict):
        data = dict(data)
        data["diagnostics"] = diag
    return {"code": 200, "message": "ok", "data": data}


def wrap_tool_result(body: dict[str, Any], *, http_status: int | None = None) -> str:
    """工具返回 JSON：{http_status, ok, body}。"""
    code = int(body.get("code") or 500)
    status = http_status if http_status is not None else code
    return json.dumps(
        {
            "http_status": status,
            "ok": 200 <= status < 300,
            "body": body,
        },
        ensure_ascii=False,
    )
