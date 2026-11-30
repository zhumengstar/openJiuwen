# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Executor side channel: ToolOutcome.evidence receipts reach tool.finished only for built-in cards."""

from __future__ import annotations

import inspect
import json
from pathlib import Path

import pytest

import agent.tools.executor as executor_module
import agent.tools.registry as registry
from agent.tools.base import ToolContext, ToolOutcome
from config import AgentConfig
from internal_access import internal
from tool_execution_test_adapter import execute_single_task

FIXTURES = Path(__file__).parents[1] / "ontology" / "contracts" / "fixtures" / "evidence_receipt.v1.json"


def _fixture_receipt(name: str) -> dict:
    return json.loads(FIXTURES.read_text(encoding="utf-8"))["receipts"][name]


def _body_with_model_receipt(receipt: dict) -> str:
    """A business body that would also allow compatibility synthesis if the executor fell back to it."""
    return json.dumps(
        {
            "success": True,
            "provider": "neo4j",
            "entity": "Widget",
            "result_count": 1,
            "evidence_capability": "enabled",
            "runtime_evidence": {
                "evidence_id": receipt["evidence_id"],
                "persistence_status": receipt["persistence_status"],
                "grounding_status": receipt["grounding_status"],
                "grounding_warnings": receipt["grounding_warnings"],
                "derived_from": receipt["derived_from"],
            },
        },
        ensure_ascii=False,
    )


class _ReceiptCard:
    """Business-shaped card that hands receipts over through ToolOutcome.evidence."""

    name = "business_data_search"
    schema = {
        "type": "function",
        "function": {
            "name": "business_data_search",
            "parameters": {"type": "object", "properties": {}, "required": []},
        },
    }
    allowed_callers = {"main", "subagent"}
    concurrency_safe = True
    max_parallelism = None
    category = "business_data_search"

    def __init__(self, evidence: tuple) -> None:
        self.evidence = evidence
        self.content = _body_with_model_receipt(_fixture_receipt("success"))

    async def aexecute(self, *, args, context, tool_call_id=None, event_emitter=None):
        del args, context, tool_call_id, event_emitter
        return ToolOutcome(content=self.content, evidence=self.evidence)


def _finished_payload(card) -> dict:
    finished = []

    def observe(event_type, payload):
        if event_type == "tool.finished":
            finished.append(payload)

    context = ToolContext(
        memory_manager=None,
        messages=[],
        run_id="run-evidence",
        session_id="session-evidence",
        turn_id=1,
        agent_config=AgentConfig.from_env(),
        caller="main",
        agent_iteration=1,
        protocol_event_observer=observe,
    )
    output = execute_single_task(
        {
            "index": 0,
            "name": card.name,
            "args": {},
            "tool_call_id": "call-evidence",
            "spec": card,
            "subagent_event_emitter": None,
        },
        context,
        None,
    )
    assert output["outcome"].content == card.content
    assert len(finished) == 1
    return finished[0]


def test_builtin_card_receipts_reach_projection_as_last_key(monkeypatch):
    receipt = _fixture_receipt("success")
    card = _ReceiptCard(("not a receipt", receipt))
    monkeypatch.setitem(registry.TOOL_SPECS, card.name, card)

    projection = _finished_payload(card)["output_projection"]

    assert list(projection)[-1] == "evidence_receipts"
    assert projection["evidence_receipts"] == [receipt]
    assert projection["runtime_evidence"]["status"] == "success"


def test_non_builtin_card_receipts_are_dropped_without_body_synthesis():
    card = _ReceiptCard((_fixture_receipt("success"),))
    assert registry.TOOL_SPECS.get(card.name) is not card

    projection = _finished_payload(card)["output_projection"]

    assert projection["contract"] == "BusinessDataEvidenceProjection/v1"
    assert "evidence_receipts" not in projection


def test_builtin_receipts_still_report_the_failed_call(monkeypatch):
    card = _ReceiptCard((_fixture_receipt("success"),))
    card.content = json.dumps({"success": False, "error_code": "GRAPH_AGENT_ERROR"})
    monkeypatch.setitem(registry.TOOL_SPECS, card.name, card)

    payload = _finished_payload(card)

    assert payload["status"] == "error"
    assert [item["status"] for item in payload["output_projection"]["evidence_receipts"]] == ["failed"]


@pytest.mark.parametrize("name", ["ontology_context", "execute_script", "rerun_script", "business_data_search"])
def test_registered_cards_are_builtin(name):
    assert registry.is_builtin_tool_spec(registry.TOOL_SPECS.get(name)) is True


def test_unregistered_cards_are_not_builtin():
    assert registry.is_builtin_tool_spec(None) is False
    assert registry.is_builtin_tool_spec(_ReceiptCard(())) is False


def test_receipt_collection_is_synchronous_and_skips_empty_evidence():
    trusted = internal(executor_module).trusted_evidence_receipts
    assert not inspect.iscoroutinefunction(trusted)
    assert trusted(None, ToolOutcome(content="ok")) == ()
