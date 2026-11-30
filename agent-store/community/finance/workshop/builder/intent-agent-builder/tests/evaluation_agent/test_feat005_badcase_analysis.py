"""FEAT-005：类别级 Bad Case 聚合、隔离与隐私边界。"""

from __future__ import annotations

from finance_builder_base.contracts import ErrorDetail

from evaluation_agent.analysis import NO_MATCH_LABEL, compute_badcase_analysis
from evaluation_agent.execution import ExecutionRecord, ResultCategory
from evaluation_agent.input.models import (
    AcceptanceRuleSet,
    AgentUnderTest,
    AnalysisSwitches,
    EvaluationSample,
    ExecutionConstraints,
    IntentCatalog,
    IntentDefinition,
    MaterialSource,
    MetricCondition,
)
from evaluation_agent.input.models import (
    TestSet as EvaluationTestSet,
)
from evaluation_agent.input.snapshot import (
    EvaluationSnapshot,
)
from evaluation_agent.input.snapshot import (
    TestsetSnapshot as EvaluationTestsetSnapshot,
)

REDACTION_MARKER = "redaction-regression-marker"
UNSAFE_LABEL = f"{'api' + '_key'}=redacted-value C:\\private\\intent"


def _testset(testset_id: str, samples: list[tuple[str, tuple[str, ...]]]) -> EvaluationTestsetSnapshot:
    return EvaluationTestsetSnapshot(
        testset_id=testset_id,
        version="v1",
        digest="0" * 64,
        testset=EvaluationTestSet(
            testset_id=testset_id,
            version="v1",
            samples=tuple(
                EvaluationSample(
                    sample_id=sample_id,
                    query=f"{REDACTION_MARKER}-{sample_id}",
                    expected_intents=expected,
                )
                for sample_id, expected in samples
            ),
        ),
    )


def _snapshot(*testsets: EvaluationTestsetSnapshot) -> EvaluationSnapshot:
    return EvaluationSnapshot(
        snapshot_id="snapshot-feat005",
        agent=AgentUnderTest(
            agent_id="intent-agent",
            source=MaterialSource(kind="workspace-path", locator="agents/intent-agent"),
        ),
        target_endpoint="http://127.0.0.1:9999",
        testsets=testsets,
        intent_catalog=IntentCatalog(
            version="v1",
            intents=tuple(IntentDefinition(name=label) for label in ("A", "B", "C", "X")),
        ),
        intent_catalog_digest="1" * 64,
        rules=AcceptanceRuleSet(
            conditions=tuple(
                MetricCondition(
                    testset_id=testset.testset_id,
                    metric="accuracy",
                    operator=">=",
                    threshold=0.8,
                )
                for testset in testsets
            )
        ),
        switches=AnalysisSwitches(badcase_analysis=True),
        constraints=ExecutionConstraints(),
    )


def _record(
    testset_id: str,
    sample_id: str,
    category: ResultCategory,
    *,
    predicted: tuple[str, ...] | None = None,
    no_match: bool | None = None,
) -> ExecutionRecord:
    error = None
    if category in {ResultCategory.BUSINESS_ERROR, ResultCategory.TECHNICAL_FAILURE}:
        error = ErrorDetail(code="evaluation.synthetic", message="sanitized failure")
    return ExecutionRecord(
        run_id="run-feat005",
        testset_id=testset_id,
        sample_id=sample_id,
        context_id=f"ctx-{testset_id}-{sample_id}",
        category=category,
        predicted_labels=predicted,
        no_match=no_match,
        latency_ms=1.0,
        attempts=1,
        error=error,
        response_excerpt=f"{REDACTION_MARKER} C:\\private\\response.txt",
    )


def test_category_analysis_isolated_metrics_confusions_and_error_distribution():
    first = _testset(
        "ts-a",
        [
            ("s1", ("A",)),
            ("s2", ("A",)),
            ("s3", ("B",)),
            ("s4", ("A",)),
            ("s5", (NO_MATCH_LABEL,)),
            ("s6", ("A", "B")),
            ("s7", ("A",)),
            ("s8", ("B",)),
            ("s9", ("A",)),
        ],
    )
    second = _testset("ts-b", [("s1", ("X",))])
    records = (
        _record("ts-a", "s1", ResultCategory.EXECUTED, predicted=("A",)),
        _record("ts-a", "s2", ResultCategory.EXECUTED, predicted=("B",)),
        _record("ts-a", "s3", ResultCategory.EXECUTED, predicted=("A",)),
        _record("ts-a", "s4", ResultCategory.EXECUTED, no_match=True),
        _record("ts-a", "s5", ResultCategory.EXECUTED, predicted=("B",)),
        _record("ts-a", "s6", ResultCategory.EXECUTED, predicted=("A", "C")),
        _record("ts-a", "s7", ResultCategory.BUSINESS_ERROR),
        _record("ts-a", "s8", ResultCategory.TECHNICAL_FAILURE),
        _record("ts-a", "s9", ResultCategory.NOT_EXECUTED),
        _record("ts-b", "s1", ResultCategory.EXECUTED, predicted=("X",)),
    )

    analysis = compute_badcase_analysis(_snapshot(first, second), records)

    assert [item.testset_id for item in analysis.testsets] == ["ts-a", "ts-b"]
    first_result = analysis.testsets[0]
    by_intent = {item.intent: item for item in first_result.intents}
    assert set(by_intent) == {"A", "B", "C"}
    assert by_intent["A"].model_dump() == {
        "intent": "A",
        "true_positive": 2,
        "false_positive": 1,
        "false_negative": 2,
        "precision": 2 / 3,
        "precision_reason": None,
        "recall": 0.5,
        "recall_reason": None,
        "f1": 4 / 7,
        "f1_reason": None,
        "error_count": 3,
    }
    assert by_intent["C"].recall is None
    assert [pair.model_dump() for pair in first_result.confusion_pairs] == [
        {"expected_intent": "A", "predicted_intent": "B", "count": 1},
        {"expected_intent": "A", "predicted_intent": NO_MATCH_LABEL, "count": 1},
        {"expected_intent": "B", "predicted_intent": "A", "count": 1},
        {"expected_intent": "B", "predicted_intent": "C", "count": 1},
        {"expected_intent": NO_MATCH_LABEL, "predicted_intent": "B", "count": 1},
    ]
    assert first_result.error_distribution.model_dump() == {
        "no_match": 1,
        "wrong_route": 4,
        "business_error": 1,
        "technical_failure": 1,
    }
    assert analysis.testsets[1].intents[0].true_positive == 1


def test_category_analysis_does_not_expose_sample_content_or_response_excerpt():
    testset = _testset("ts-private", [("sample-private", ("A",))])
    record = _record(
        "ts-private",
        "sample-private",
        ResultCategory.EXECUTED,
        predicted=(UNSAFE_LABEL,),
    )

    serialized = compute_badcase_analysis(_snapshot(testset), (record,)).model_dump_json()

    assert REDACTION_MARKER not in serialized
    assert "redacted-value" not in serialized
    assert "C:\\private" not in serialized
    assert "sample-private" not in serialized
    assert "response_excerpt" not in serialized
