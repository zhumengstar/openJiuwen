"""Deterministic wrong-route diagnosis contract tests."""

from __future__ import annotations

import json
from pathlib import Path

from data_factory.boundary.agent_message import AgentMessage, AgentMessageValidator
from data_factory.diagnosis.wrong_route import diagnose_wrong_routes


def _write_inputs(root: Path) -> dict[str, Path]:
    catalog = root / "requirements" / "catalog.csv"
    evaluation = root / "evaluations" / "run-1" / "result.jsonl"
    testset = root / "testsets" / "regression.json"
    knowledge = root / "testsets" / "knowledge.jsonl"
    for path in (catalog, evaluation, testset, knowledge):
        path.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text(
        "intent_name,intent_description\nA,A definition\nB,B definition\n",
        encoding="utf-8",
    )
    testset.write_text(
        json.dumps(
            {
                "testset_id": "ts-1",
                "samples": [
                    {"sample_id": "s1", "query": "query one", "expected_intents": ["A"]},
                    {"sample_id": "s2", "query": "query two", "expected_intents": ["A"]},
                    {"sample_id": "s3", "query": "query three", "expected_intents": ["A"]},
                    {"sample_id": "s4", "query": "query four", "expected_intents": ["A"]},
                ],
            }
        ),
        encoding="utf-8",
    )
    evaluation.write_text(
        "\n".join(
            json.dumps(
                {
                    "kind": "sample",
                    "sample_id": sample_id,
                    "matched": False,
                    "expected_intents": ["A"],
                    "predicted_labels": ["B"],
                }
            )
            for sample_id in ("s1", "s2", "s3", "s4")
        )
        + "\n",
        encoding="utf-8",
    )
    knowledge.write_text(
        "\n".join(
            [
                json.dumps({"sample_id": "k1", "intent_name": "A", "content": "query one"}),
                json.dumps({"sample_id": "k2", "intent_name": "B", "content": "query two"}),
                json.dumps({"sample_id": "k3", "intent_name": "A", "content": "query three"}),
                json.dumps({"sample_id": "k4", "intent_name": "B", "content": "query three"}),
            ]
        )
        + "\n",
        encoding="utf-8",
    )
    return {
        "requirements/catalog.csv": catalog,
        "evaluations/run-1/result.jsonl": evaluation,
        "testsets/regression.json": testset,
        "testsets/knowledge.jsonl": knowledge,
    }


def test_diagnosis_correlates_exact_query_evidence_without_query_text(
    tmp_path: Path,
) -> None:
    report = diagnose_wrong_routes(sources=_write_inputs(tmp_path))

    assert report["status"] == "completed"
    assert report["summary"]["wrong_route_count"] == 4
    assert report["summary"]["evidence_classification_counts"] == {
        "knowledge_exact_query_conflict": 1,
        "knowledge_exact_query_missing": 1,
        "knowledge_exact_query_supports_expected": 1,
        "knowledge_exact_query_supports_prediction": 1,
    }
    assert report["confusion_pairs"] == [{"expected_intent": "A", "predicted_intent": "B", "count": 4}]
    assert report["summary"]["evidence_status"] == "mixed_exact_query_evidence"
    assert report["summary"]["automatic_data_mutation_allowed"] is False
    rendered = json.dumps(report, ensure_ascii=False)
    assert "query one" not in rendered
    assert "query two" not in rendered
    assert report["privacy"]["full_query_included"] is False


def test_exact_query_misses_are_inconclusive_and_cannot_authorize_mutation(
    tmp_path: Path,
) -> None:
    sources = _write_inputs(tmp_path)
    sources["testsets/knowledge.jsonl"].write_text(
        json.dumps({"intent_name": "A", "content": "unrelated knowledge"}) + "\n",
        encoding="utf-8",
    )

    report = diagnose_wrong_routes(sources=sources)

    assert report["summary"]["evidence_classification_counts"] == {"knowledge_exact_query_missing": 4}
    assert report["summary"]["evidence_status"] == "inconclusive"
    assert report["summary"]["automatic_data_mutation_allowed"] is False
    assert "do not copy evaluation queries into knowledge as a repair" in report["summary"]["decision_constraints"]


def test_missing_testset_samples_are_inconclusive(tmp_path: Path) -> None:
    sources = _write_inputs(tmp_path)
    sources["testsets/regression.json"].write_text(json.dumps({"samples": []}), encoding="utf-8")

    report = diagnose_wrong_routes(sources=sources)

    assert report["summary"]["evidence_status"] == "inconclusive"
    assert report["summary"]["missing_testset_sample_count"] == 4


def test_diagnosis_returns_unknown_when_required_role_is_missing(tmp_path: Path) -> None:
    sources = _write_inputs(tmp_path)
    sources.pop("testsets/knowledge.jsonl")

    report = diagnose_wrong_routes(sources=sources)

    assert report["status"] == "unknown"
    assert "required_material_missing:knowledge" in report["issues"]
    assert report["cases"] == []


def test_diagnosis_rejects_ambiguous_testsets(tmp_path: Path) -> None:
    sources = _write_inputs(tmp_path)
    duplicate = tmp_path / "testsets" / "other.json"
    duplicate.write_text(sources["testsets/regression.json"].read_text(), encoding="utf-8")
    sources["testsets/other.json"] = duplicate

    report = diagnose_wrong_routes(sources=sources)

    assert report["status"] == "unknown"
    assert "required_material_ambiguous:testset" in report["issues"]


def test_diagnosis_and_lineage_operations_are_mutually_exclusive() -> None:
    result = AgentMessageValidator().validate(
        AgentMessage(
            data_part={
                "diagnosis_operation": "diagnose_wrong_routes",
                "lineage_operation": "inspect_lineage",
            }
        )
    )

    assert result.ok is False
    assert result.code == "FORBIDDEN_DATA_PART"
