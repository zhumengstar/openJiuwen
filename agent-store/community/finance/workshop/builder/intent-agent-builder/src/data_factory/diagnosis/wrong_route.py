"""Deterministic diagnosis of Evaluation wrong-route evidence.

This module is deliberately read-only.  It correlates Evaluation records with
the regression test set and exact-query knowledge evidence, but never mutates
the catalog, data assets, lineage manifest, or generated Agent.
"""

from __future__ import annotations

import csv
import hashlib
import json
import unicodedata
from collections import Counter, defaultdict
from collections.abc import Mapping
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from data_factory.lineage import sha256_file
from data_factory.synthesis.catalog import load_intent_catalog

WRONG_ROUTE_REPORT_NAME = "wrong_route_diagnosis.json"
WRONG_ROUTE_SCHEMA_VERSION = "1.0"
_MAX_INPUT_BYTES = 64 * 1024 * 1024
_MAX_CASE_DETAILS = 200


def _normalized_query(value: Any) -> str:
    return " ".join(unicodedata.normalize("NFKC", str(value or "")).split()).casefold()


def _labels(value: Any) -> tuple[str, ...]:
    if isinstance(value, list):
        return tuple(str(item).strip() for item in value if str(item).strip())
    if isinstance(value, str) and value.strip():
        return (value.strip(),)
    return ()


def _read_json(path: Path) -> Any:
    if path.stat().st_size > _MAX_INPUT_BYTES:
        raise ValueError("input_too_large")
    return json.loads(path.read_text(encoding="utf-8"))


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    if path.stat().st_size > _MAX_INPUT_BYTES:
        raise ValueError("input_too_large")
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as stream:
        for line_number, line in enumerate(stream, start=1):
            if not line.strip():
                continue
            value = json.loads(line)
            if not isinstance(value, dict):
                raise ValueError(f"jsonl_row_not_object:{line_number}")
            rows.append(value)
    return rows


def _safe_sha256(path: Path) -> str:
    try:
        if not path.is_file() or path.stat().st_size > _MAX_INPUT_BYTES:
            return ""
        return sha256_file(path)
    except OSError:
        return ""


def _classify_file(path: Path) -> str | None:
    suffix = path.suffix.casefold()
    if suffix == ".csv":
        with path.open("r", encoding="utf-8-sig", newline="") as stream:
            headers = set(next(csv.reader(stream), ()))
        if {"intent_name", "intent_description"}.issubset(headers):
            return "catalog"
        return None
    if suffix == ".json":
        value = _read_json(path)
        if isinstance(value, dict) and isinstance(value.get("samples"), list):
            samples = value["samples"]
            if not samples or all(
                isinstance(item, dict) and "sample_id" in item and "query" in item and "expected_intents" in item
                for item in samples[:5]
            ):
                return "testset"
        return None
    if suffix == ".jsonl":
        rows = _read_jsonl(path)
        sample = rows[0] if rows else {}
        if {"sample_id", "expected_intents", "predicted_labels", "matched"}.issubset(sample):
            return "evaluation"
        if {"intent_name", "content"}.issubset(sample):
            return "knowledge"
    return None


def discover_wrong_route_inputs(
    sources: Mapping[str, Path],
) -> tuple[dict[str, tuple[str, Path]], list[str]]:
    """Identify required materials from their public file schemas.

    File names are not authority: each role is recognized by its content.  A
    missing or ambiguous role is reported instead of selecting one silently.
    """

    candidates: dict[str, list[tuple[str, Path]]] = defaultdict(list)
    issues: list[str] = []
    for locator, path in sources.items():
        if not path.is_file():
            issues.append(f"material_missing:{locator}")
            continue
        try:
            role = _classify_file(path)
        except (OSError, ValueError):
            issues.append(f"material_unreadable:{locator}")
            continue
        if role is not None:
            candidates[role].append((locator, path))

    selected: dict[str, tuple[str, Path]] = {}
    for role in ("catalog", "evaluation", "testset", "knowledge"):
        matches = candidates.get(role, [])
        if not matches:
            issues.append(f"required_material_missing:{role}")
        elif len(matches) > 1:
            issues.append(f"required_material_ambiguous:{role}")
        else:
            selected[role] = matches[0]
    return selected, sorted(set(issues))


def _unknown_report(*, sources: Mapping[str, Path], issues: list[str]) -> dict[str, Any]:
    return {
        "schema_version": WRONG_ROUTE_SCHEMA_VERSION,
        "kind": "wrong_route_diagnosis",
        "created_at": datetime.now(UTC).isoformat(),
        "status": "unknown",
        "method": "deterministic_exact_query_v1",
        "source_materials": [
            {
                "locator": locator,
                "sha256": _safe_sha256(path),
            }
            for locator, path in sorted(sources.items())
        ],
        "issues": issues,
        "summary": {},
        "confusion_pairs": [],
        "cases": [],
    }


def diagnose_wrong_routes(*, sources: Mapping[str, Path]) -> dict[str, Any]:
    """Build a bounded, public-safe diagnosis report from four input assets."""

    selected, issues = discover_wrong_route_inputs(sources)
    if issues or len(selected) != 4:
        return _unknown_report(sources=sources, issues=issues)

    catalog_locator, catalog_path = selected["catalog"]
    evaluation_locator, evaluation_path = selected["evaluation"]
    testset_locator, testset_path = selected["testset"]
    knowledge_locator, knowledge_path = selected["knowledge"]
    try:
        catalog_names = {
            str(item.get("intent_name") or "").strip()
            for item in load_intent_catalog(catalog_path)
            if str(item.get("intent_name") or "").strip()
        }
        evaluation_rows = _read_jsonl(evaluation_path)
        testset_payload = _read_json(testset_path)
        knowledge_rows = _read_jsonl(knowledge_path)
    except (OSError, ValueError) as exc:
        return _unknown_report(
            sources=sources,
            issues=[f"diagnosis_input_invalid:{type(exc).__name__}"],
        )

    test_samples = testset_payload.get("samples", []) if isinstance(testset_payload, dict) else []
    test_by_id: dict[str, dict[str, Any]] = {}
    duplicate_test_ids: set[str] = set()
    for row in test_samples:
        if not isinstance(row, dict):
            continue
        sample_id = str(row.get("sample_id") or "").strip()
        if not sample_id:
            continue
        if sample_id in test_by_id:
            duplicate_test_ids.add(sample_id)
        test_by_id[sample_id] = row

    exact_knowledge: dict[str, Counter[str]] = defaultdict(Counter)
    knowledge_coverage: Counter[str] = Counter()
    for row in knowledge_rows:
        intent = str(row.get("intent_name") or "").strip()
        query = _normalized_query(row.get("content"))
        if not intent or not query:
            continue
        knowledge_coverage[intent] += 1
        exact_knowledge[query][intent] += 1

    classification_counts: Counter[str] = Counter()
    confusion_counts: Counter[tuple[str, str]] = Counter()
    missing_test_samples = 0
    invalid_catalog_labels: set[str] = set()
    cases: list[dict[str, Any]] = []
    wrong_route_total = 0

    for row in evaluation_rows:
        if row.get("kind") != "sample" or row.get("matched") is not False:
            continue
        expected = _labels(row.get("expected_intents"))
        predicted = _labels(row.get("predicted_labels"))
        if not expected or not predicted:
            continue
        wrong_route_total += 1
        for label in (*expected, *predicted):
            if label not in catalog_names:
                invalid_catalog_labels.add(label)
        for expected_label in expected:
            for predicted_label in predicted:
                confusion_counts[(expected_label, predicted_label)] += 1

        sample_id = str(row.get("sample_id") or "").strip()
        test_row = test_by_id.get(sample_id)
        query = _normalized_query(test_row.get("query")) if test_row else ""
        if not test_row or not query:
            missing_test_samples += 1
            classification = "testset_sample_missing"
            exact_counts: Counter[str] = Counter()
        else:
            exact_counts = exact_knowledge.get(query, Counter())
            exact_labels = set(exact_counts)
            expected_set = set(expected)
            predicted_set = set(predicted)
            if len(exact_labels) > 1:
                classification = "knowledge_exact_query_conflict"
            elif exact_labels & expected_set and not exact_labels & predicted_set:
                classification = "knowledge_exact_query_supports_expected"
            elif exact_labels & predicted_set and not exact_labels & expected_set:
                classification = "knowledge_exact_query_supports_prediction"
            elif not exact_labels:
                classification = "knowledge_exact_query_missing"
            else:
                classification = "knowledge_exact_query_other"
        classification_counts[classification] += 1
        if len(cases) < _MAX_CASE_DETAILS:
            cases.append(
                {
                    "sample_id": sample_id,
                    "query_sha256": hashlib.sha256(query.encode("utf-8")).hexdigest() if query else "",
                    "expected_intents": list(expected),
                    "predicted_labels": list(predicted),
                    "evidence_classification": classification,
                    "exact_knowledge_labels": [
                        {"intent_name": label, "count": count} for label, count in sorted(exact_counts.items())
                    ],
                }
            )

    report_issues: list[str] = []
    if duplicate_test_ids:
        report_issues.append("duplicate_testset_sample_id")
    if missing_test_samples:
        report_issues.append("evaluation_sample_missing_from_testset")
    if invalid_catalog_labels:
        report_issues.append("evaluation_label_missing_from_catalog")

    involved_intent_set: set[str] = set()
    for pair in confusion_counts:
        for label in pair:
            involved_intent_set.add(label)
    involved_intents = sorted(involved_intent_set)
    exact_missing_count = classification_counts.get("knowledge_exact_query_missing", 0)
    unavailable_evidence_count = exact_missing_count + classification_counts.get("testset_sample_missing", 0)
    actionable_exact_evidence_count = wrong_route_total - unavailable_evidence_count
    evidence_status = (
        "not_applicable"
        if wrong_route_total == 0
        else "inconclusive"
        if wrong_route_total > 0 and actionable_exact_evidence_count == 0
        else "mixed_exact_query_evidence"
        if unavailable_evidence_count > 0
        else "exact_query_evidence_available"
    )
    confusion_pairs: list[dict[str, Any]] = []
    for pair, count in sorted(confusion_counts.items(), key=lambda item: (-item[1], item[0])):
        confusion_pairs.append(
            {
                "expected_intent": pair[0],
                "predicted_intent": pair[1],
                "count": count,
            }
        )
    return {
        "schema_version": WRONG_ROUTE_SCHEMA_VERSION,
        "kind": "wrong_route_diagnosis",
        "created_at": datetime.now(UTC).isoformat(),
        "status": "completed",
        "method": "deterministic_exact_query_v1",
        "method_limitations": [
            "exact-query evidence does not measure semantic-neighbor retrieval quality",
            "evidence classifications are observations, not module-level root causes",
        ],
        "source_materials": [
            {"role": role, "locator": locator, "sha256": sha256_file(path)}
            for role, (locator, path) in sorted(selected.items())
        ],
        "issues": report_issues,
        "summary": {
            "wrong_route_count": wrong_route_total,
            "case_detail_count": len(cases),
            "case_detail_truncated": wrong_route_total > len(cases),
            "missing_testset_sample_count": missing_test_samples,
            "invalid_catalog_labels": sorted(invalid_catalog_labels),
            "evidence_classification_counts": dict(sorted(classification_counts.items())),
            "knowledge_coverage_by_involved_intent": {
                intent: knowledge_coverage[intent] for intent in involved_intents
            },
            "evidence_status": evidence_status,
            "automatic_data_mutation_allowed": False,
            "decision_constraints": [
                "missing exact-query knowledge is not evidence of a knowledge defect",
                "do not copy evaluation queries into knowledge as a repair",
                "data mutation requires separate evidence and an explicit repair operation",
            ],
        },
        "confusion_pairs": confusion_pairs,
        "cases": cases,
        "privacy": {
            "full_query_included": False,
            "query_identity": "sha256_of_normalized_query",
        },
        "inputs": {
            "catalog": catalog_locator,
            "evaluation": evaluation_locator,
            "testset": testset_locator,
            "knowledge": knowledge_locator,
        },
    }


def write_wrong_route_report(path: str | Path, report: Mapping[str, Any]) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
