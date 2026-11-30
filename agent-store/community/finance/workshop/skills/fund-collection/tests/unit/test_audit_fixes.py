"""Regression tests for code-audit mitigations."""
from __future__ import annotations

import json

import pytest

from runtime.agent import FundCollectionAgent
from runtime.money_format import money_round
from runtime.pan import mask_pan, sanitize_conversation_id
from runtime.statuses import FailureReason, ResultStatus
from runtime.trace_log import TraceLogger


def test_mask_pan_hides_middle():
    assert mask_pan("00000000****0000000") == "00000000****0000000"


def test_sanitize_rejects_path_traversal():
    with pytest.raises(ValueError):
        sanitize_conversation_id("../etc/passwd")


def test_start_missing_field_returns_reply_only():
    agent = FundCollectionAgent(use_mock=True, versatile_trace=False)
    resp = agent.start_conversation({"userId": "U10001", "amount": 1000})
    assert resp["workflowStatus"] == "REPLY_ONLY"
    assert "productId" in resp["assistantMessage"]


def test_start_amount_out_of_range():
    agent = FundCollectionAgent(use_mock=True, versatile_trace=False)
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 1,
        "productId": "PRODUCT_A",
        "conversationId": "audit-amt-low",
    })
    assert resp["workflowStatus"] == "REPLY_ONLY"


def test_page_cards_omit_full_pan():
    agent = FundCollectionAgent(use_mock=True, versatile_trace=False)
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": "audit-pan-page",
    })
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    blob = json_dump(resp)
    assert "00000000****0000000" not in blob
    assert "00000000****0000000" not in blob


def test_money_round_half_up():
    assert money_round("0.005") == 0.01
    assert money_round("1.005") == 1.01


def test_transfer_failure_stops_collection(monkeypatch):
    agent = FundCollectionAgent(use_mock=True, versatile_trace=False)

    def boom(*_a, **_k):
        return {"success": False, "failCause": "Insufficient card balance", "pageCards": []}

    monkeypatch.setattr(agent.adapter, "transfer_to_wealth", boom)
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": "audit-xfer-fail",
    })
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    assert resp["workflowStatus"] == "COMPLETED"
    assert resp["resultStatus"] == ResultStatus.COLLECTION_FAILED
    assert resp["collectionStatus"]["failureReason"] == FailureReason.TRANSFER_FAILED


def test_get_call_records_public():
    trace = TraceLogger("audit-records", echo=False)
    agent = FundCollectionAgent(use_mock=True, trace=trace, versatile_trace=True)
    agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": "audit-records",
    })
    assert len(agent.get_call_records()) >= 2
    trace.close()


def json_dump(obj) -> str:
    return json.dumps(obj, ensure_ascii=False)
