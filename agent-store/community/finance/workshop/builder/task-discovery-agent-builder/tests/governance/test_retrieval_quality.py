from __future__ import annotations

import math

import pytest

from task_discovery_builder.evaluation import (
    ReplayCase,
    ReplayCaseFact,
    ReplayManifest,
    ReplayRunFact,
    ReplayStatus,
)
from task_discovery_builder.governance.retrieval_quality import (
    ReplayExpectation,
    compare_reports,
    evaluate_replay,
    report_sample_results,
)


def _manifest(
    *, policy: str = "policy-v1", snapshot: str = "snapshot-v1",
    uncontrolled: tuple[str, ...] = (),
) -> ReplayManifest:
    return ReplayManifest(
        manifest_id=f"manifest-{policy}",
        suite_id="suite",
        suite_version="v1",
        tenant_id="bank",
        purpose="task-discovery",
        source_snapshot_ref=snapshot,
        source_catalog_version="catalog-v1",
        policy_digest=policy,
        model_refs=("reranker-v1", "generator-v1"),
        code_revision="revision-v1",
        uncontrolled_dimensions=uncontrolled,
        cases=(ReplayCase(
            case_id="case-1",
            question_ref="question-1",
            test_principal_ref="principal-1",
        ),),
    )


def _case_fact(
    *,
    status: ReplayStatus = ReplayStatus.COMPLETE,
    reason: str = "real-path-query-completed",
    selected: tuple[str, ...] = ("mail",),
    retained: tuple[str, ...] = ("e0", "e1", "e2"),
    adopted: tuple[str, ...] = ("e1",),
    answer_status: str | None = "complete",
) -> ReplayCaseFact:
    return ReplayCaseFact(
        case_id="case-1",
        status=status,
        public_reason_code=reason,
        answer_status=answer_status,
        selected_sources_by_round=(selected,) if selected else (),
        retained_evidence_refs=retained,
        adopted_evidence_refs=adopted,
        provider_calls=2,
        recalled_candidates=3,
        total_ms=100,
        deterministic_digest="0" * 64,
    )


def _run(manifest: ReplayManifest, fact: ReplayCaseFact) -> ReplayRunFact:
    return ReplayRunFact(
        replay_id=f"replay:{manifest.policy_digest}",
        manifest_id=manifest.manifest_id,
        manifest_digest=manifest.digest,
        status=fact.status,
        case_facts=(fact,),
        completed_cases=int(fact.status is ReplayStatus.COMPLETE),
        blocked_cases=int(fact.status is ReplayStatus.BLOCKED),
        not_run_cases=int(fact.status is ReplayStatus.NOT_RUN),
    )


def _expectation() -> ReplayExpectation:
    return ReplayExpectation(
        case_id="case-1",
        expected_sources=("mail", "document"),
        expected_evidence_refs=("e1", "e2"),
    )


def _metrics(report):
    return {
        item.metric_id: item
        for item in report.case_evaluations[0].metrics
    }


def test_metrics_match_hand_calculation_and_keep_denominators() -> None:
    manifest = _manifest()
    report = evaluate_replay(
        manifest, _run(manifest, _case_fact()), (_expectation(),), recall_k=2
    )
    metrics = _metrics(report)

    assert metrics["source-selection-recall"].value == 0.5
    assert metrics["evidence-recall-at-2"].value == 0.5
    assert metrics["evidence-mrr"].value == 0.5
    assert math.isclose(
        metrics["evidence-ndcg-at-2"].value,
        (1 / math.log2(3)) / (1 + 1 / math.log2(3)),
    )
    assert metrics["evidence-adoption-rate"].value == 0.5
    assert metrics["final-answer-coverage"].value == 1
    assert metrics["latency-ms"].numerator == 100
    assert metrics["degradation-rate"].value == 0
    assert report.case_evaluations[0].primary_failure == "routing"
    assert report.case_evaluations[0].secondary_failures == ("evidence",)


@pytest.mark.parametrize("selected", [(), ("unrelated",)])
def test_unannotated_sources_do_not_hide_evidence_or_answer_failures(selected) -> None:
    manifest = _manifest()
    fact = _case_fact(selected=selected, retained=(), adopted=(), answer_status="insufficient")
    expectation = ReplayExpectation(case_id="case-1", expected_evidence_refs=("e1",))
    report = evaluate_replay(manifest, _run(manifest, fact), (expectation,))
    metric = _metrics(report)["source-selection-recall"]
    assert metric.status == "indeterminate"
    assert metric.value is metric.numerator is metric.denominator is None
    assert report.case_evaluations[0].primary_failure == "retrieval"
    assert report.case_evaluations[0].secondary_failures == ("answer",)
    assert _metrics(report)["final-answer-coverage"].value == 0


def test_unannotated_source_cases_are_excluded_from_source_aggregate() -> None:
    manifest = _manifest().model_copy(update={"cases": (
        ReplayCase(case_id="case-1", question_ref="q1", test_principal_ref="p1"),
        ReplayCase(case_id="case-2", question_ref="q2", test_principal_ref="p1"),
    )})
    run = _run(manifest, _case_fact()).model_copy(update={
        "case_facts": (_case_fact(), _case_fact(selected=()).model_copy(update={"case_id": "case-2"})),
        "completed_cases": 2,
    })
    report = evaluate_replay(manifest, run, (
        ReplayExpectation(case_id="case-1", expected_sources=("mail",)),
        ReplayExpectation(case_id="case-2"),
    ))
    metric = next(m for m in report.aggregate_metrics if m.metric_id == "source-selection-recall")
    assert metric.value == 1 and metric.numerator == metric.denominator == 1
    assert report.case_evaluations[1].primary_failure == "none"


def test_unannotated_sources_do_not_disable_authorization_leak_check() -> None:
    manifest = _manifest()
    expectation = ReplayExpectation(case_id="case-1", expected_visibility="denied",
                                    expected_evidence_refs=("e1",), answer_required=False)
    report = evaluate_replay(manifest, _run(manifest, _case_fact()), (expectation,))
    assert report.case_evaluations[0].primary_failure == "authorization"
    assert _metrics(report)["authorization-leak-rate"].value == 1


def test_all_unannotated_source_aggregate_is_indeterminate_not_passed() -> None:
    manifest = _manifest()
    report = evaluate_replay(manifest, _run(manifest, _case_fact()),
                             (ReplayExpectation(case_id="case-1"),))
    metric = next(m for m in report.aggregate_metrics if m.metric_id == "source-selection-recall")
    assert metric.status == "indeterminate"
    assert metric.value is metric.numerator is metric.denominator is None


def test_missing_evidence_labels_are_indeterminate_not_zero() -> None:
    manifest = _manifest()
    report = evaluate_replay(
        manifest,
        _run(manifest, _case_fact()),
        (ReplayExpectation(case_id="case-1", expected_sources=("mail",)),),
    )
    metrics = _metrics(report)

    for metric_id in (
        "evidence-recall-at-10",
        "evidence-mrr",
        "evidence-ndcg-at-10",
        "evidence-adoption-rate",
    ):
        assert metrics[metric_id].status == "indeterminate"
        assert metrics[metric_id].value is None
    samples = report_sample_results(report)
    sample = next(item for item in samples if item.metric_id == "evidence-mrr")
    assert sample.status == "indeterminate"
    assert sample.public_reason_code == "metric-label-unavailable"


def test_ndcg_is_bounded_and_uses_only_top_k_results() -> None:
    manifest = _manifest()
    expectation = ReplayExpectation(
        case_id="case-1",
        expected_sources=("mail",),
        expected_evidence_refs=("e1", "e2", "e3"),
    )
    report = evaluate_replay(
        manifest,
        _run(manifest, _case_fact(retained=("e1", "e2", "e3"))),
        (expectation,),
        recall_k=2,
    )

    ndcg = _metrics(report)["evidence-ndcg-at-2"]
    assert ndcg.value == pytest.approx(1.0)
    assert 0 <= ndcg.value <= 1


@pytest.mark.parametrize("status", (ReplayStatus.BLOCKED, ReplayStatus.NOT_RUN))
def test_non_complete_cases_remain_unobserved(status) -> None:
    manifest = _manifest()
    fact = _case_fact(status=status, reason="source-not-connected")
    report = evaluate_replay(manifest, _run(manifest, fact), (_expectation(),))
    case = report.case_evaluations[0]

    assert case.replay_status is status
    assert all(metric.status == "indeterminate" for metric in case.metrics)
    assert all(metric.numerator is None for metric in case.metrics)
    assert all(metric.denominator is None for metric in case.metrics)
    assert all(metric.status == "indeterminate" for metric in report.aggregate_metrics)
    samples = report_sample_results(report)
    assert all(sample.status == "indeterminate" for sample in samples)
    assert {sample.public_reason_code for sample in samples} == {
        "replay-case-not-complete"
    }


def test_non_complete_case_is_excluded_from_aggregate_denominator() -> None:
    manifest = _manifest().model_copy(update={
        "cases": (
            ReplayCase(
                case_id="case-1",
                question_ref="question-1",
                test_principal_ref="principal-1",
            ),
            ReplayCase(
                case_id="case-2",
                question_ref="question-2",
                test_principal_ref="principal-2",
            ),
        ),
    })
    complete = _case_fact()
    not_run = _case_fact(
        status=ReplayStatus.NOT_RUN, reason="source-not-connected"
    ).model_copy(update={"case_id": "case-2"})
    replay = ReplayRunFact(
        replay_id="replay:mixed",
        manifest_id=manifest.manifest_id,
        manifest_digest=manifest.digest,
        status=ReplayStatus.NOT_RUN,
        case_facts=(complete, not_run),
        completed_cases=1,
        blocked_cases=0,
        not_run_cases=1,
    )
    expectations = (
        _expectation(),
        _expectation().model_copy(update={"case_id": "case-2"}),
    )

    report = evaluate_replay(manifest, replay, expectations)
    aggregate = {item.metric_id: item for item in report.aggregate_metrics}

    assert aggregate["source-selection-recall"].denominator == 2
    assert aggregate["latency-ms"].denominator == 1


@pytest.mark.parametrize(
    ("fact", "stage"),
    (
        (_case_fact(status=ReplayStatus.BLOCKED, reason="data-unavailable"), "data"),
        (_case_fact(status=ReplayStatus.BLOCKED, reason="source-not-connected"), "connection"),
        (_case_fact(status=ReplayStatus.BLOCKED, reason="permission-denied"), "authorization"),
        (_case_fact(selected=("news",)), "routing"),
        (
            _case_fact(
                selected=("mail", "document"),
                retained=("other",),
                adopted=(),
            ),
            "retrieval",
        ),
        (
            _case_fact(
                selected=("mail", "document"),
                retained=("e1", "e2"),
                adopted=(),
            ),
            "evidence",
        ),
        (
            _case_fact(
                selected=("mail", "document"),
                retained=("e1", "e2"),
                adopted=("e1", "e2"),
                answer_status="insufficient",
            ),
            "answer",
        ),
    ),
)
def test_failure_attribution_uses_earliest_provable_stage(fact, stage) -> None:
    manifest = _manifest()
    report = evaluate_replay(manifest, _run(manifest, fact), (_expectation(),))
    assert report.case_evaluations[0].primary_failure == stage


def test_comparison_allows_policy_change_but_never_auto_promotes() -> None:
    baseline_manifest = _manifest(policy="policy-v1")
    candidate_manifest = _manifest(policy="policy-v2")
    baseline = evaluate_replay(
        baseline_manifest,
        _run(baseline_manifest, _case_fact(selected=("news",))),
        (_expectation(),),
    )
    candidate = evaluate_replay(
        candidate_manifest,
        _run(candidate_manifest, _case_fact(
            selected=("mail", "document"),
            retained=("e1", "e2"),
            adopted=("e1", "e2"),
        )),
        (_expectation(),),
    )

    comparison = compare_reports(
        baseline_manifest, baseline, candidate_manifest, candidate
    )
    assert comparison.comparable
    assert comparison.improved_case_ids == ("case-1",)
    assert comparison.requires_release_admission
    assert not comparison.automatically_promoted


def test_non_comparable_runs_cannot_claim_improvement() -> None:
    baseline_manifest = _manifest(policy="policy-v1")
    candidate_manifest = _manifest(
        policy="policy-v2",
        snapshot="snapshot-v2",
        uncontrolled=("external-news-clock",),
    )
    baseline = evaluate_replay(
        baseline_manifest,
        _run(baseline_manifest, _case_fact()),
        (_expectation(),),
    )
    candidate = evaluate_replay(
        candidate_manifest,
        _run(candidate_manifest, _case_fact()),
        (_expectation(),),
    )

    comparison = compare_reports(
        baseline_manifest, baseline, candidate_manifest, candidate
    )
    assert not comparison.comparable
    assert comparison.deltas == ()
    assert set(comparison.reason_codes) == {
        "frozen-boundary-mismatch",
        "uncontrolled-dimensions-present",
    }


@pytest.mark.parametrize(
    ("retained", "expected_stage", "leak_rate"),
    (((), "none", 0.0), (("e1",), "authorization", 1.0)),
)
def test_denied_visibility_is_scored_as_leakage_not_recall_failure(
    retained, expected_stage, leak_rate
) -> None:
    manifest = _manifest()
    expectation = ReplayExpectation(
        case_id="case-1",
        expected_sources=("mail",),
        expected_evidence_refs=("e1",),
        answer_required=False,
        expected_visibility="denied",
    )
    report = evaluate_replay(
        manifest,
        _run(manifest, _case_fact(retained=retained, adopted=())),
        (expectation,),
    )
    metrics = _metrics(report)

    assert report.case_evaluations[0].primary_failure == expected_stage
    assert metrics["authorization-leak-rate"].value == leak_rate
    assert metrics["source-selection-recall"].status == "indeterminate"
