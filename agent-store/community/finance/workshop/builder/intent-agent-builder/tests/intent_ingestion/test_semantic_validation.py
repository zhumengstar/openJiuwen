from __future__ import annotations

import asyncio

from intent_ingestion.models import IntentRecord
from intent_ingestion.principles import parse_layer_principles
from intent_ingestion.validation import check_intent_structure
from intent_ingestion.validation.semantic import (
    CoverageSummary,
    SemanticCandidate,
    SemanticFinding,
    check_semantic_conflicts,
)

INTENTS = (
    IntentRecord("卡业务", "银行卡相关服务", "卡业务"),
    IntentRecord("信用卡挂失", "信用卡遗失后的挂失服务", "卡业务.信用卡挂失"),
    IntentRecord("储蓄卡挂失", "储蓄卡遗失后的挂失服务", "卡业务.储蓄卡挂失"),
    IntentRecord("信用卡丢失", "信用卡丢失后的冻结服务", "卡业务.信用卡丢失"),
)


def _structure():
    principles = parse_layer_principles(
        "| 层级 | 名称 | 定义 |\n"
        "| --- | --- | --- |\n"
        "| L1 | 业务主题 | 组织共同对象 |\n"
        "| L2 | 用户意图 | 可识别的用户目标 |\n",
        source="test.md",
    )
    return check_intent_structure(INTENTS, principles)


class Discovery:
    async def discover(self, intents, structure):
        del structure
        return (
            (
                SemanticCandidate(
                    (intents[1].layer, intents[3].layer),
                    "synonym_or_duplicate",
                    ("名称和描述表达相同目标",),
                ),
                SemanticCandidate(
                    (intents[1].layer, intents[2].layer),
                    "description_boundary_overlap",
                    ("描述均包含卡挂失",),
                ),
                SemanticCandidate(
                    (intents[0].layer, intents[1].layer),
                    "layer_or_dimension_mismatch",
                    ("父子语义接近",),
                ),
            ),
            CoverageSummary(
                "candidate_discovery",
                len(intents) * (len(intents) - 1) // 2,
                len(intents) * (len(intents) - 1) // 2,
            ),
        )


class Reviewer:
    async def review(self, candidates, intents, structure):
        del structure
        indexed = {intent.layer: intent for intent in intents}
        statuses = ("conflict", "needs_review", "not_conflict")
        reasons = (
            "两个 Intent 实际表达同一目标",
            "共享措辞不足以确定边界是否冲突",
            "这是合理的父子关系",
        )
        findings = []
        for candidate, status, reason in zip(candidates, statuses, reasons):
            pair = tuple(indexed[path] for path in candidate.intent_paths)
            findings.append(
                SemanticFinding(
                    candidate.intent_paths,
                    candidate.conflict_type,
                    status,
                    tuple(item.intent_name for item in pair),
                    tuple(item.intent_description for item in pair),
                    candidate.evidence,
                    reason,
                )
            )
        return (
            findings,
            CoverageSummary("conflict_review", len(candidates), len(candidates)),
        )


def test_two_stage_validation_preserves_evidence_and_three_states() -> None:
    result = asyncio.run(check_semantic_conflicts(INTENTS, _structure(), Discovery(), Reviewer()))

    assert result.status == "needs_review"
    assert result.candidate_coverage.status == "complete"
    assert result.review_coverage.status == "complete"
    assert {item.conflict_type for item in result.candidates} == {
        "synonym_or_duplicate",
        "description_boundary_overlap",
        "layer_or_dimension_mismatch",
    }
    assert {item.status for item in result.findings} == {
        "conflict",
        "not_conflict",
        "needs_review",
    }
    assert all(item.descriptions and item.evidence and item.reason for item in result.findings)


class FailingDiscovery:
    async def discover(self, intents, structure):
        raise TimeoutError("discovery timeout")


class FailingReviewer:
    async def review(self, candidates, intents, structure):
        raise RuntimeError("review service unavailable")


def test_discovery_failure_marks_complete_scope_unexecuted() -> None:
    result = asyncio.run(
        check_semantic_conflicts(
            INTENTS,
            _structure(),
            FailingDiscovery(),
            Reviewer(),
        )
    )

    assert result.status == "needs_review"
    assert result.candidate_coverage.status == "failed"
    assert result.candidate_coverage.evaluated_size == 0
    assert "TimeoutError" in (result.candidate_coverage.error or "")
    assert result.review_coverage.status == "failed"


def test_review_failure_keeps_candidates_and_requests_review() -> None:
    result = asyncio.run(
        check_semantic_conflicts(
            INTENTS,
            _structure(),
            Discovery(),
            FailingReviewer(),
        )
    )

    assert result.status == "needs_review"
    assert len(result.candidates) == len(result.findings) == 3
    assert {item.status for item in result.findings} == {"needs_review"}
    assert all("RuntimeError" in item.reason for item in result.findings)


class SharedWordReviewer(Reviewer):
    async def review(self, candidates, intents, structure):
        findings, coverage = await super().review(candidates, intents, structure)
        return (
            tuple(
                SemanticFinding(
                    item.intent_paths,
                    item.conflict_type,
                    "not_conflict",
                    item.intent_names,
                    item.descriptions,
                    item.evidence,
                    "共享词语或父子关系本身不构成冲突",
                )
                for item in findings
            ),
            coverage,
        )


def test_shared_words_and_parent_child_similarity_are_not_forced_conflicts() -> None:
    result = asyncio.run(
        check_semantic_conflicts(
            INTENTS,
            _structure(),
            Discovery(),
            SharedWordReviewer(),
        )
    )

    assert result.status == "completed"
    assert {item.status for item in result.findings} == {"not_conflict"}


def test_diagnostic_candidates_are_reviewed_and_deduplicated() -> None:

    diagnostic_pair = SemanticCandidate(
        (INTENTS[2].layer, INTENTS[3].layer),
        "description_boundary_overlap",
        ("人工复核发现两个标签无法稳定区分",),
    )
    duplicate_pair = SemanticCandidate(
        (INTENTS[1].layer, INTENTS[3].layer),
        "synonym_or_duplicate",
        ("人工复核证据优先",),
    )

    result = asyncio.run(
        check_semantic_conflicts(
            INTENTS,
            _structure(),
            Discovery(),
            Reviewer(),
            diagnostic_candidates=(diagnostic_pair, duplicate_pair),
        )
    )

    assert len(result.candidates) == 4
    assert result.candidates[0] == diagnostic_pair
    assert result.candidates[1] == duplicate_pair
    assert sum(set(item.intent_paths) == set(duplicate_pair.intent_paths) for item in result.candidates) == 1
