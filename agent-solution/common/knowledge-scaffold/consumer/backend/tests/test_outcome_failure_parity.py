# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""One failure rule for tool results: executor status, Runtime Fact status and projection."""

from __future__ import annotations

import json

import pytest

import agent.core.shared.runtime_fact_projector as runtime_fact_projector
import agent.tools.business_data_search as business_data_search
import agent.tools.executor as executor_module
from agent.core.shared.tool_outcome_status import content_indicates_failure, parsed_indicates_failure
from agent.tools.base import ToolOutcome
from agent.tools.events import build_tool_finished_payload
from internal_access import internal

SHAPES = {
    "error_prefix": "Error: backend unavailable",
    "error_prefix_mixed_case": "  ERROR: backend unavailable",
    "tool_failure_prefix": "工具执行失败 business_data_search: boom",
    "ok_false": json.dumps({"ok": False}),
    "private_success_false": json.dumps({"_success": False}),
    "success_false": json.dumps({"success": False, "message": "failed"}),
    "status_failed": json.dumps({"status": "failed", "errors": [{"code": "FAILED"}]}),
    "status_error": json.dumps({"status": " Error "}),
    "error_truthy": json.dumps({"error": "backend unavailable"}),
    "private_error_truthy": json.dumps({"_error": True}),
    "error_null": json.dumps({"error": None, "records": []}),
    "empty": "",
    "success_json": json.dumps({"success": True, "records": [{"id": "A"}]}),
    "implicit_success_json": json.dumps({"provider": "neo4j", "records": []}),
    "plain_text": "查询结果文本",
    "json_list": json.dumps([{"error": "inside a list"}]),
}
FAILED_SHAPES = {
    "error_prefix",
    "error_prefix_mixed_case",
    "tool_failure_prefix",
    "ok_false",
    "private_success_false",
    "success_false",
    "status_failed",
    "status_error",
    "error_truthy",
    "private_error_truthy",
}
EVIDENCE_METADATA = {
    "evidence_capability": "enabled",
    "runtime_evidence": {
        "evidence_id": "ev_" + "0" * 32,
        "persistence_status": "persisted",
        "grounding_status": "grounded",
        "grounding_warnings": [],
        "derived_from": ["ont_ev_" + "a" * 40],
    },
}


def _status_before_change(outcome: ToolOutcome) -> str:
    """Frozen copy of executor._resolve_outcome_status before it delegated."""
    if outcome.content is None:
        return "completed"
    parsed = None
    if outcome.content:
        try:
            value = json.loads(outcome.content)
        except json.JSONDecodeError:
            value = None
        parsed = value if isinstance(value, dict) else None
    if isinstance(parsed, dict):
        if parsed.get("ok") is False or parsed.get("_success") is False or parsed.get("success") is False:
            return "error"
        if str(parsed.get("status") or "").strip().lower() in {"error", "failed"}:
            return "error"
        if parsed.get("error") or parsed.get("_error"):
            return "error"
    text = outcome.content.strip().lower()
    if text.startswith("error:") or text.startswith("工具执行失败"):
        return "error"
    return "completed"


def _parsed_object(content: str):
    """What callers that already decoded the body hand over: the JSON object or None."""
    try:
        value = json.loads(content)
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def _business_projection_success(content: str, status: str):
    with_evidence = internal(business_data_search).attach_evidence_metadata(content, EVIDENCE_METADATA)
    payload = build_tool_finished_payload(
        tool_name="business_data_search",
        tool_call_id="call-parity",
        status=status,
        raw_output=with_evidence,
        error=None,
        elapsed_ms=1,
    )
    return payload["output_projection"]["success"]


@pytest.mark.parametrize("shape", sorted(SHAPES))
def test_failure_rule_is_shared_by_executor_fact_and_projection(shape):
    content = SHAPES.get(shape)
    failed = shape in FAILED_SHAPES
    outcome = ToolOutcome(content=content)
    executor_status = internal(executor_module).resolve_outcome_status(outcome)

    assert executor_status == _status_before_change(outcome)
    assert executor_status == ("error" if failed else "completed")
    assert content_indicates_failure(content) is failed
    assert parsed_indicates_failure(_parsed_object(content), content) is failed
    assert internal(runtime_fact_projector).parse_result(content)["status"] == ("failed" if failed else "success")
    assert _business_projection_success(content, executor_status) is (not failed)
    # A direct caller that mislabels the call still cannot publish a failed body as success.
    assert _business_projection_success(content, "completed") is (not failed)


def test_none_content_is_completed_like_before():
    outcome = ToolOutcome(content=None)
    assert internal(executor_module).resolve_outcome_status(outcome) == _status_before_change(outcome)
    assert content_indicates_failure(None) is False


def test_business_query_succeeded_differs_only_on_empty_and_tool_failure_prefix():
    query_succeeded = internal(business_data_search).business_query_succeeded
    differing = {
        shape
        for shape, content in SHAPES.items()
        if query_succeeded(content) is content_indicates_failure(content)
    }
    assert differing == {"empty", "tool_failure_prefix"}
