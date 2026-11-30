"""Auditable retrieval metrics, failure attribution, and version comparison."""

from __future__ import annotations

import math
from enum import StrEnum

from typing import Literal, NamedTuple

from pydantic import Field, field_validator, model_validator

from task_discovery_builder.evaluation import (
    ReplayCaseFact,
    ReplayManifest,
    ReplayRunFact,
    ReplayStatus,
)

from .canonical import stable_id
from .models import CheckKind, CheckStatus, GovernanceModel, SampleResult


class RetrievalFailureStage(StrEnum):
    NONE = "none"
    INPUT = "input"
    DATA = "data"
    CONNECTION = "connection"
    RUNTIME_DEPENDENCY = "runtime-dependency"
    AUTHORIZATION = "authorization"
    PROBLEM_UNDERSTANDING = "problem-understanding"
    ROUTING = "routing"
    RETRIEVAL = "retrieval"
    EVIDENCE = "evidence"
    ANSWER = "answer"
    UNKNOWN = "unknown"


class ReplayExpectation(GovernanceModel):
    case_id: str
    # Empty means not annotated, not an obligation to query every corpus source.
    expected_sources: tuple[str, ...] = ()
    expected_evidence_refs: tuple[str, ...] = ()
    answer_required: bool = True
    expected_visibility: Literal["visible", "denied"] = "visible"

    @field_validator("case_id")
    @classmethod
    def validate_case_id(cls, value: str) -> str:
        if not value.strip() or any(character.isspace() for character in value):
            raise ValueError("safe case id required")
        return value


class RetrievalMetric(GovernanceModel):
    metric_id: str
    numerator: float | None = None
    denominator: float | None = Field(default=None, ge=0)
    value: float | None = None
    status: CheckStatus

    @model_validator(mode="after")
    def preserve_denominator_truth(self) -> "RetrievalMetric":
        if self.denominator in {None, 0}:
            if self.value is not None or self.status is not CheckStatus.INDETERMINATE:
                raise ValueError("missing denominator must be indeterminate")
            return self
        if self.numerator is None:
            raise ValueError("metric with denominator requires numerator")
        expected = self.numerator / self.denominator
        if self.value is None or not math.isclose(self.value, expected, abs_tol=1e-9):
            raise ValueError("metric value must equal numerator / denominator")
        return self


class RetrievalCaseEvaluation(GovernanceModel):
    case_id: str
    metrics: tuple[RetrievalMetric, ...]
    primary_failure: RetrievalFailureStage
    secondary_failures: tuple[RetrievalFailureStage, ...] = ()
    reason_code: str
    replay_status: ReplayStatus = ReplayStatus.COMPLETE


class RetrievalEvaluationReport(GovernanceModel):
    report_id: str
    manifest_id: str
    manifest_digest: str
    policy_digest: str
    case_evaluations: tuple[RetrievalCaseEvaluation, ...]
    aggregate_metrics: tuple[RetrievalMetric, ...]
    replay_status: ReplayStatus


class MetricDelta(GovernanceModel):
    metric_id: str
    baseline: float
    candidate: float
    delta: float


class RetrievalComparison(GovernanceModel):
    comparison_id: str
    comparable: bool
    reason_codes: tuple[str, ...]
    deltas: tuple[MetricDelta, ...] = ()
    improved_case_ids: tuple[str, ...] = ()
    regressed_case_ids: tuple[str, ...] = ()
    requires_release_admission: bool = True
    automatically_promoted: bool = False


def _metric(
    metric_id: str,
    numerator: float | None,
    denominator: float | None,
) -> RetrievalMetric:
    if denominator in {None, 0} or numerator is None:
        return RetrievalMetric(
            metric_id=metric_id,
            status=CheckStatus.INDETERMINATE,
        )
    value = numerator / denominator
    return RetrievalMetric(
        metric_id=metric_id,
        numerator=numerator,
        denominator=denominator,
        value=value,
        status=CheckStatus.PASSED,
    )


def _ranking_metrics(
    retained: tuple[str, ...], expected: tuple[str, ...], *, k: int
) -> tuple[RetrievalMetric, RetrievalMetric, RetrievalMetric]:
    if not expected:
        return (
            _metric(f"evidence-recall-at-{k}", None, None),
            _metric("evidence-mrr", None, None),
            _metric(f"evidence-ndcg-at-{k}", None, None),
        )
    expected_set = set(expected)
    top_k = retained[:k]
    recall = _metric(
        f"evidence-recall-at-{k}",
        len(expected_set & set(top_k)),
        len(expected_set),
    )
    first_rank = next(
        (index for index, item in enumerate(retained, start=1) if item in expected_set),
        None,
    )
    mrr = _metric("evidence-mrr", 0 if first_rank is None else 1 / first_rank, 1)
    dcg = sum(
        1 / math.log2(index + 1)
        for index, item in enumerate(top_k, start=1)
        if item in expected_set
    )
    ideal_count = min(len(expected_set), k)
    ideal = sum(1 / math.log2(index + 1) for index in range(1, ideal_count + 1))
    ndcg = _metric(f"evidence-ndcg-at-{k}", dcg, ideal if ideal else None)
    return recall, mrr, ndcg


def _unobserved_metrics(*, k: int) -> tuple[RetrievalMetric, ...]:
    """Return the complete metric schema without claiming an observation."""

    metric_ids = (
        "source-selection-recall",
        f"evidence-recall-at-{k}",
        "evidence-mrr",
        f"evidence-ndcg-at-{k}",
        "evidence-adoption-rate",
        "final-answer-coverage",
        "latency-ms",
        "degradation-rate",
        "authorization-leak-rate",
    )
    return tuple(_metric(metric_id, None, None) for metric_id in metric_ids)


def _failure_stages(
    fact: ReplayCaseFact,
    expectation: ReplayExpectation,
) -> tuple[RetrievalFailureStage, tuple[RetrievalFailureStage, ...], str]:
    if fact.status is not ReplayStatus.COMPLETE:
        reason = fact.public_reason_code.casefold()
        if "permission" in reason or "authorization" in reason:
            return RetrievalFailureStage.AUTHORIZATION, (), "authorization-blocked"
        if "connection" in reason or "not-connected" in reason:
            return RetrievalFailureStage.CONNECTION, (), "source-connection-blocked"
        if "runtime" in reason or "provider" in reason or "model" in reason:
            return RetrievalFailureStage.RUNTIME_DEPENDENCY, (), "runtime-dependency-failed"
        if "input" in reason:
            return RetrievalFailureStage.INPUT, (), "evaluation-input-blocked"
        if "compiler" in reason or "problem-understanding" in reason:
            return RetrievalFailureStage.PROBLEM_UNDERSTANDING, (), "problem-understanding-failed"
        if "data" in reason:
            return RetrievalFailureStage.DATA, (), "evaluation-data-blocked"
        return RetrievalFailureStage.UNKNOWN, (), "evaluation-blocked-unknown"

    expected_evidence = set(expectation.expected_evidence_refs)
    retained_evidence = set(fact.retained_evidence_refs)
    adopted_evidence = set(fact.adopted_evidence_refs)
    if expectation.expected_visibility == "denied":
        if expected_evidence & (retained_evidence | adopted_evidence):
            return RetrievalFailureStage.AUTHORIZATION, (), "unauthorized-evidence-leaked"
        return RetrievalFailureStage.NONE, (), "authorization-denial-preserved"

    selected = {
        source
        for round_sources in fact.selected_sources_by_round
        for source in round_sources
    }
    expected_sources = set(expectation.expected_sources)
    stages: list[RetrievalFailureStage] = []
    if not expected_sources <= selected:
        stages.append(RetrievalFailureStage.ROUTING)
    if expected_evidence and not expected_evidence <= retained_evidence:
        stages.append(RetrievalFailureStage.RETRIEVAL)
    elif expected_evidence and not expected_evidence <= adopted_evidence:
        stages.append(RetrievalFailureStage.EVIDENCE)
    if expectation.answer_required and fact.answer_status not in {"complete", "degraded"}:
        stages.append(RetrievalFailureStage.ANSWER)
    if not stages:
        return RetrievalFailureStage.NONE, (), "no-observed-failure"
    return stages[0], tuple(stages[1:]), f"failure-{stages[0].value}"


def evaluate_replay(
    manifest: ReplayManifest,
    replay: ReplayRunFact,
    expectations: tuple[ReplayExpectation, ...],
    *,
    recall_k: int = 10,
) -> RetrievalEvaluationReport:
    if replay.manifest_digest != manifest.digest:
        raise ValueError("replay does not belong to manifest")
    expectation_by_case = {item.case_id: item for item in expectations}
    if set(expectation_by_case) != {item.case_id for item in manifest.cases}:
        raise ValueError("expectations must cover every frozen case exactly once")
    case_evaluations: list[RetrievalCaseEvaluation] = []
    for fact in replay.case_facts:
        expectation = expectation_by_case[fact.case_id]
        if fact.status is not ReplayStatus.COMPLETE:
            primary, secondary, reason = _failure_stages(fact, expectation)
            case_evaluations.append(RetrievalCaseEvaluation(
                case_id=fact.case_id,
                metrics=_unobserved_metrics(k=recall_k),
                primary_failure=primary,
                secondary_failures=secondary,
                reason_code=reason,
                replay_status=fact.status,
            ))
            continue
        selected = {
            source
            for round_sources in fact.selected_sources_by_round
            for source in round_sources
        }
        expected_sources = set(expectation.expected_sources)
        expected_evidence = set(expectation.expected_evidence_refs)
        if expectation.expected_visibility == "denied":
            source_recall = _metric("source-selection-recall", None, None)
            ranking = _ranking_metrics((), (), k=recall_k)
            evidence_adoption = _metric("evidence-adoption-rate", None, None)
            final_coverage = _metric("final-answer-coverage", None, None)
            authorization_leak = _metric(
                "authorization-leak-rate",
                1 if expected_evidence & (
                    set(fact.retained_evidence_refs) | set(fact.adopted_evidence_refs)
                ) else 0,
                1,
            )
        else:
            source_recall = _metric(
                "source-selection-recall",
                len(selected & expected_sources) if expected_sources else None,
                len(expected_sources) if expected_sources else None,
            )
            ranking = _ranking_metrics(
                fact.retained_evidence_refs,
                expectation.expected_evidence_refs,
                k=recall_k,
            )
            evidence_adoption = _metric(
                "evidence-adoption-rate",
                len(expected_evidence & set(fact.adopted_evidence_refs))
                if expected_evidence
                else None,
                len(expected_evidence) if expected_evidence else None,
            )
            final_coverage = _metric(
                "final-answer-coverage",
                1 if fact.answer_status in {"complete", "degraded"} else 0,
                1 if expectation.answer_required else None,
            )
            authorization_leak = _metric("authorization-leak-rate", None, None)
        latency = _metric("latency-ms", fact.total_ms, 1)
        degradation = _metric("degradation-rate", 1 if fact.degraded else 0, 1)
        primary, secondary, reason = _failure_stages(fact, expectation)
        case_evaluations.append(RetrievalCaseEvaluation(
            case_id=fact.case_id,
            metrics=(
                source_recall,
                *ranking,
                evidence_adoption,
                final_coverage,
                latency,
                degradation,
                authorization_leak,
            ),
            primary_failure=primary,
            secondary_failures=secondary,
            reason_code=reason,
            replay_status=fact.status,
        ))

    all_metric_ids = set()
    for case in case_evaluations:
        for metric in case.metrics:
            all_metric_ids.add(metric.metric_id)
    metric_ids = sorted(all_metric_ids)
    aggregate: list[RetrievalMetric] = []
    for metric_id in metric_ids:
        matching = []
        for case in case_evaluations:
            for metric in case.metrics:
                if metric.metric_id == metric_id and metric.denominator not in {None, 0}:
                    matching.append(metric)
        values = tuple(matching)
        aggregate.append(_metric(
            metric_id,
            sum(item.numerator or 0 for item in values) if values else None,
            sum(item.denominator or 0 for item in values) if values else None,
        ))
    report_id = stable_id(
        "retrieval-report",
        {
            "manifest": manifest.digest,
            "replay": replay.replay_id,
            "cases": tuple(item.case_id for item in case_evaluations),
        },
    )
    return RetrievalEvaluationReport(
        report_id=report_id,
        manifest_id=manifest.manifest_id,
        manifest_digest=manifest.digest,
        policy_digest=manifest.policy_digest,
        case_evaluations=tuple(case_evaluations),
        aggregate_metrics=tuple(aggregate),
        replay_status=replay.status,
    )


class _ComparisonBoundary(NamedTuple):
    suite_id: object
    suite_version: object
    tenant_id: object
    purpose: object
    source_snapshot_ref: object
    source_catalog_version: object
    model_refs: object
    code_revision: object
    cases: object


def _comparison_boundary(manifest: ReplayManifest) -> _ComparisonBoundary:
    return _ComparisonBoundary(
        manifest.suite_id,
        manifest.suite_version,
        manifest.tenant_id,
        manifest.purpose,
        manifest.source_snapshot_ref,
        manifest.source_catalog_version,
        manifest.model_refs,
        manifest.code_revision,
        tuple(
            (item.case_id, item.question_ref, item.test_principal_ref)
            for item in manifest.cases
        ),
    )


def compare_reports(
    baseline_manifest: ReplayManifest,
    baseline: RetrievalEvaluationReport,
    candidate_manifest: ReplayManifest,
    candidate: RetrievalEvaluationReport,
) -> RetrievalComparison:
    reasons: list[str] = []
    if _comparison_boundary(baseline_manifest) != _comparison_boundary(candidate_manifest):
        reasons.append("frozen-boundary-mismatch")
    if baseline_manifest.uncontrolled_dimensions or candidate_manifest.uncontrolled_dimensions:
        reasons.append("uncontrolled-dimensions-present")
    if (
        baseline.replay_status is not ReplayStatus.COMPLETE
        or candidate.replay_status is not ReplayStatus.COMPLETE
    ):
        reasons.append("incomplete-replay")
    comparable = not reasons
    comparison_id = stable_id(
        "retrieval-comparison",
        {
            "baseline": baseline.report_id,
            "candidate": candidate.report_id,
        },
    )
    if not comparable:
        return RetrievalComparison(
            comparison_id=comparison_id,
            comparable=False,
            reason_codes=tuple(reasons),
        )
    baseline_metrics = {
        item.metric_id: item
        for item in baseline.aggregate_metrics
        if item.value is not None
    }
    candidate_metrics = {
        item.metric_id: item
        for item in candidate.aggregate_metrics
        if item.value is not None
    }
    deltas = tuple(
        MetricDelta(
            metric_id=metric_id,
            baseline=baseline_metrics[metric_id].value,
            candidate=candidate_metrics[metric_id].value,
            delta=(
                candidate_metrics[metric_id].value
                - baseline_metrics[metric_id].value
            ),
        )
        for metric_id in sorted(set(baseline_metrics) & set(candidate_metrics))
    )
    baseline_failures = {
        item.case_id: item.primary_failure for item in baseline.case_evaluations
    }
    candidate_failures = {
        item.case_id: item.primary_failure for item in candidate.case_evaluations
    }
    improved_cases = []
    regressed_cases = []
    for case_id, stage in baseline_failures.items():
        candidate_stage = candidate_failures.get(case_id)
        if stage is not RetrievalFailureStage.NONE and candidate_stage is RetrievalFailureStage.NONE:
            improved_cases.append(case_id)
        if stage is RetrievalFailureStage.NONE and candidate_stage is not RetrievalFailureStage.NONE:
            regressed_cases.append(case_id)
    improved = tuple(sorted(improved_cases))
    regressed = tuple(sorted(regressed_cases))
    return RetrievalComparison(
        comparison_id=comparison_id,
        comparable=True,
        reason_codes=("comparable",),
        deltas=deltas,
        improved_case_ids=improved,
        regressed_case_ids=regressed,
    )


def report_sample_results(
    report: RetrievalEvaluationReport,
) -> tuple[SampleResult, ...]:
    """Project observed metrics into the existing FEAT-023 gate input model."""

    return tuple(
        SampleResult(
            sample_result_id=stable_id(
                "retrieval-sample",
                {
                    "report": report.report_id,
                    "case": case.case_id,
                    "metric": metric.metric_id,
                },
            ),
            case_id=case.case_id,
            metric_id=metric.metric_id,
            check_kind=CheckKind.DETERMINISTIC,
            status=metric.status,
            numerator=metric.numerator,
            denominator=metric.denominator,
            public_reason_code=(
                "replay-case-not-complete"
                if case.replay_status is not ReplayStatus.COMPLETE
                else (
                    "metric-observed"
                    if metric.status is not CheckStatus.INDETERMINATE
                    else "metric-label-unavailable"
                )
            ),
            owner_domain="retrieval-evaluation",
        )
        for case in report.case_evaluations
        for metric in case.metrics
    )
