# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""EvidenceReceipt/v1 schema, canonical fixtures and the production sanitizer agree."""

from __future__ import annotations

import json
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator

from agent.core.shared.evidence_receipts import (
    MAX_RECEIPT_BYTES,
    MAX_RECEIPTS_PER_CALL,
    RECEIPT_CONTRACT,
    WRAPPER_CONTRACT,
    attach_receipts_to_projection,
    build_runtime_receipt,
    legacy_business_receipt,
    sanitize_receipts,
)
from agent.tools.events import build_tool_finished_payload

CONTRACTS = Path(__file__).parents[1] / "ontology" / "contracts"
BACKEND_FIXTURE = CONTRACTS / "fixtures" / "evidence_receipt.v1.json"
FRONTEND_DIR = Path(__file__).parents[2] / "frontend"
FRONTEND_FIXTURE = FRONTEND_DIR / "src" / "features" / "chat" / "lib" / "__fixtures__" / "evidence_receipt.v1.json"


def _schema() -> dict:
    return json.loads((CONTRACTS / "evidence_receipt.v1.schema.json").read_text(encoding="utf-8"))


def _receipt_validator() -> Draft202012Validator:
    return Draft202012Validator(_schema())


def _wrapper_validator() -> Draft202012Validator:
    schema = _schema()
    schema["$ref"] = "#/$defs/toolEvidenceProjection"
    return Draft202012Validator(schema)


def _fixtures() -> dict:
    return json.loads(BACKEND_FIXTURE.read_text(encoding="utf-8"))


def _receipt(name: str) -> dict:
    return _fixtures()["receipts"][name]


def test_schema_is_valid_draft_2020_12():
    Draft202012Validator.check_schema(_schema())


@pytest.mark.parametrize("name", ["success", "failed", "pending", "persist_failed", "ontology"])
def test_fixture_receipts_validate_and_survive_sanitizing(name):
    receipt = _receipt(name)
    _receipt_validator().validate(receipt)
    assert receipt["contract"] == RECEIPT_CONTRACT
    assert sanitize_receipts([receipt]) == (receipt,)


def test_fixture_wrapper_validates_and_matches_production_contract():
    wrapper = _fixtures()["wrapper"]
    _wrapper_validator().validate(wrapper)
    assert wrapper["contract"] == WRAPPER_CONTRACT
    assert list(sanitize_receipts(wrapper["evidence_receipts"])) == wrapper["evidence_receipts"]


def test_frontend_fixture_copy_is_byte_identical():
    if not FRONTEND_DIR.is_dir():
        pytest.skip("frontend sources are not part of this checkout")
    assert FRONTEND_FIXTURE.read_bytes() == BACKEND_FIXTURE.read_bytes()


def test_producer_receipts_validate_after_sanitizing():
    runtime = build_runtime_receipt(
        kind="provider_query",
        tool_name="business_data_search",
        outcome={
            "status": "failed",
            "outcome_code": "GRAPH_AGENT_ERROR",
            "persistence_status": "persisted",
            "evidence_id": "ev_" + "2" * 32,
        },
        subject={"ontology_id": "demo-shop", "resource": "object", "key": "Widget"},
        grounding={"grounding_status": "grounded", "grounding_warnings": [], "derived_from": ["ont_ev_" + "a" * 40]},
    )
    legacy = legacy_business_receipt(
        {
            "evidence_capability": "pending",
            "error_code": "RUNTIME_FACT_PERSISTENCE_UNKNOWN",
            "runtime_evidence": {
                "evidence_id": None,
                "persistence_status": "pending",
                "grounding_status": "unverified",
                "grounding_warnings": ["DETAIL_NOT_LOADED"],
                "derived_from": [],
            },
        },
        status="success",
    )
    sanitized = sanitize_receipts([runtime, legacy])
    assert len(sanitized) == 2
    for receipt in sanitized:
        _receipt_validator().validate(receipt)
    assert sanitized[1]["outcome_code"] == "RUNTIME_FACT_PERSISTENCE_UNKNOWN"


@pytest.mark.parametrize("evidence_receipts", [None, (_receipt("failed"),)])
def test_tool_finished_receipts_validate(evidence_receipts):
    failed = _receipt("failed")
    body = json.dumps(
        {
            "success": False,
            "error_code": "GRAPH_AGENT_ERROR",
            "evidence_capability": "enabled",
            "runtime_evidence": {
                "evidence_id": failed["evidence_id"],
                "persistence_status": "persisted",
                "grounding_status": "grounded",
                "grounding_warnings": [],
                "derived_from": failed["derived_from"],
            },
        }
    )
    payload = build_tool_finished_payload(
        tool_name="business_data_search",
        tool_call_id="call-contract",
        status="error",
        raw_output=body,
        error=body,
        elapsed_ms=1,
        evidence_receipts=evidence_receipts,
    )
    receipts = payload["output_projection"]["evidence_receipts"]
    assert len(receipts) == 1
    _receipt_validator().validate(receipts[0])
    assert receipts[0]["status"] == "failed"
    assert receipts[0]["outcome_code"] == "GRAPH_AGENT_ERROR"


def test_legacy_receipt_requires_server_written_capability():
    metadata = {"runtime_evidence": _receipt("success")}
    assert legacy_business_receipt(metadata, status="success") is None
    assert legacy_business_receipt(dict(metadata, evidence_capability="persist_failed"), status="success") is None
    assert legacy_business_receipt({"evidence_capability": "enabled"}, status="success") is None


@pytest.mark.parametrize(
    "mutation",
    [
        {"contract": "EvidenceReceipt/v2"},
        {"evidence_class": "plugin"},
        {"kind": "Provider-Query"},
        {"status": "completed"},
        {"persistence_status": "static"},
        {"evidence_id": "ev_short"},
        {"evidence_id": None},
        {"grounding_status": "maybe"},
        {"subject": {"ontology_id": "demo-shop", "resource": "table", "key": "Widget"}},
        {"subject": "Widget"},
        {"evidence_class": ["runtime"]},
    ],
)
def test_invalid_runtime_receipts_are_dropped(mutation):
    assert sanitize_receipts([dict(_receipt("success"), **mutation)]) == ()


@pytest.mark.parametrize(
    "mutation",
    [
        {"status": "failed"},
        {"persistence_status": "persisted"},
        {"evidence_ids": ["ev_" + "1" * 32]},
        {"evidence_ids": []},
        {"source": dict(_receipt("ontology")["source"], source_path="/abs/operations/place_order.md")},
        {"source": dict(_receipt("ontology")["source"], source_path="operations/../secret.md")},
        {"source": dict(_receipt("ontology")["source"], source_path="C:/package/operations/place_order.md")},
        {"source": dict(_receipt("ontology")["source"], source_content_sha256="abc")},
    ],
)
def test_invalid_ontology_receipts_are_dropped(mutation):
    assert sanitize_receipts([dict(_receipt("ontology"), **mutation)]) == ()


def test_sanitize_bounds_lists_text_and_count():
    receipt = dict(
        _receipt("success"),
        kind_label="业务查询" * 20,
        outcome_code="not a code!",
        grounding_warnings=["SOURCE_EVIDENCE_UNAVAILABLE", "lower_case", 7] + ["W_{}".format(i) for i in range(20)],
        derived_from=["ont_ev_" + "b" * 40, "ev_" + "3" * 32, "https://example.com/x", "ont_ev_" + "b" * 40],
        extra_field="dropped",
    )
    sanitized = sanitize_receipts([receipt] * (MAX_RECEIPTS_PER_CALL + 3) + ["not a mapping"])
    assert len(sanitized) == MAX_RECEIPTS_PER_CALL
    first = sanitized[0]
    _receipt_validator().validate(first)
    assert len(first["kind_label"]) == 24
    assert first["outcome_code"] is None
    assert len(first["grounding_warnings"]) == 8
    assert first["derived_from"] == ["ont_ev_" + "b" * 40, "ev_" + "3" * 32]
    assert "extra_field" not in first


def test_oversized_receipt_is_dropped():
    receipt = dict(
        _receipt("ontology"),
        evidence_ids=["ont_ev_" + str(index).zfill(120) for index in range(20)],
        derived_from=["ont_ev_" + str(index).rjust(120, "x") for index in range(20)],
    )
    serialized = json.dumps(receipt, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    assert len(serialized) > MAX_RECEIPT_BYTES
    assert sanitize_receipts([receipt]) == ()


def test_runtime_status_is_never_better_than_the_tool_and_unpersisted_ids_are_cleared():
    persisted = sanitize_receipts([_receipt("success")], tool_status="error")
    assert persisted[0]["status"] == "failed"
    assert sanitize_receipts([_receipt("ontology")], tool_status="error")[0]["status"] == "success"
    pending = sanitize_receipts([dict(_receipt("pending"), evidence_id="ev_" + "4" * 32)])
    assert pending[0]["evidence_id"] is None


def test_attach_appends_receipts_last_and_replaces_forged_key():
    projection = {"evidence_receipts": ["forged"], "success": True}
    attached = attach_receipts_to_projection(projection, sanitize_receipts([_receipt("success")]))
    assert list(attached) == ["success", "evidence_receipts"]
    assert attached["evidence_receipts"] == [_receipt("success")]
    assert projection == {"evidence_receipts": ["forged"], "success": True}
