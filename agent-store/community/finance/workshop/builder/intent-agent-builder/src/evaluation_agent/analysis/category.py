"""按测试集聚合 Intent 类别级 Bad Case 证据。"""

from __future__ import annotations

from collections import Counter
from typing import TYPE_CHECKING

from finance_builder_base.contracts import ContractModel, sanitize_public_text
from pydantic import Field

from evaluation_agent.contracts import EXPECTED_NO_MATCH

if TYPE_CHECKING:
    from evaluation_agent.execution.records import ExecutionRecord
    from evaluation_agent.input.snapshot import EvaluationSnapshot, TestsetSnapshot

NO_MATCH_LABEL = EXPECTED_NO_MATCH


class IntentClassMetrics(ContractModel):
    """一个 Intent 在单个测试集内的 one-vs-rest 分类指标。"""

    intent: str = Field(min_length=1)
    true_positive: int = Field(ge=0)
    false_positive: int = Field(ge=0)
    false_negative: int = Field(ge=0)
    precision: float | None
    precision_reason: str | None = None
    recall: float | None
    recall_reason: str | None = None
    f1: float | None
    f1_reason: str | None = None
    error_count: int = Field(ge=0)


class ConfusionPair(ContractModel):
    """期望 Intent 到实际 Intent 的有向混淆计数。"""

    expected_intent: str = Field(min_length=1)
    predicted_intent: str = Field(min_length=1)
    count: int = Field(ge=1)


class ErrorDistribution(ContractModel):
    """每条样本至多归入一个错误类别。"""

    no_match: int = Field(ge=0)
    wrong_route: int = Field(ge=0)
    business_error: int = Field(ge=0)
    technical_failure: int = Field(ge=0)


class TestsetBadCaseAnalysis(ContractModel):
    """一个测试集的类别指标、混淆对和错误分布。"""

    testset_id: str = Field(min_length=1)
    intents: tuple[IntentClassMetrics, ...]
    confusion_pairs: tuple[ConfusionPair, ...]
    error_distribution: ErrorDistribution


class BadCaseAnalysis(ContractModel):
    """一次 Evaluation Run 的类别级分析；测试集之间不混算。"""

    testsets: tuple[TestsetBadCaseAnalysis, ...]


def _expected_labels(expected_intents: tuple[str, ...]) -> frozenset[str]:
    if expected_intents == (EXPECTED_NO_MATCH,):
        return frozenset()
    return frozenset(expected_intents)


def _predicted_labels(record: ExecutionRecord) -> frozenset[str]:
    if record.no_match or not record.predicted_labels:
        return frozenset()
    return frozenset(record.predicted_labels)


def _ratio(numerator: int, denominator: int, reason: str) -> tuple[float | None, str | None]:
    if denominator == 0:
        return None, reason
    return numerator / denominator, None


def _intent_metrics(label: str, true_positive: int, false_positive: int, false_negative: int) -> IntentClassMetrics:
    precision, precision_reason = _ratio(
        true_positive,
        true_positive + false_positive,
        "没有该 Intent 的预测正例，precision 分母为零",
    )
    recall, recall_reason = _ratio(
        true_positive,
        true_positive + false_negative,
        "没有该 Intent 的期望正例，recall 分母为零",
    )
    f1, f1_reason = _ratio(
        2 * true_positive,
        2 * true_positive + false_positive + false_negative,
        "没有该 Intent 的正例证据，F1 分母为零",
    )
    return IntentClassMetrics(
        intent=sanitize_public_text(label),
        true_positive=true_positive,
        false_positive=false_positive,
        false_negative=false_negative,
        precision=precision,
        precision_reason=precision_reason,
        recall=recall,
        recall_reason=recall_reason,
        f1=f1,
        f1_reason=f1_reason,
        error_count=false_positive + false_negative,
    )


def _compute_testset(testset: TestsetSnapshot, records: tuple[ExecutionRecord, ...]) -> TestsetBadCaseAnalysis:
    expected_by_sample = {sample.sample_id: sample.expected_intents for sample in testset.testset.samples}
    own_records: list[ExecutionRecord] = []
    for record in records:
        belongs_to_testset = record.testset_id == testset.testset_id
        has_expected_sample = record.sample_id in expected_by_sample
        if belongs_to_testset and has_expected_sample:
            own_records.append(record)
    true_positive: Counter[str] = Counter()
    false_positive: Counter[str] = Counter()
    false_negative: Counter[str] = Counter()
    confusions: Counter[tuple[str, str]] = Counter()
    errors: Counter[str] = Counter()

    for record in own_records:
        if record.category.value == "business_error":
            errors["business_error"] += 1
            continue
        if record.category.value == "technical_failure":
            errors["technical_failure"] += 1
            continue
        if record.category.value == "not_executed":
            continue

        expected = _expected_labels(expected_by_sample[record.sample_id])
        predicted = _predicted_labels(record)
        for label in expected & predicted:
            true_positive[label] += 1
        for label in predicted - expected:
            false_positive[label] += 1
        for label in expected - predicted:
            false_negative[label] += 1

        if expected == predicted:
            continue
        errors["no_match" if not predicted else "wrong_route"] += 1
        expected_only = expected - predicted
        predicted_only = predicted - expected
        expected_side = expected_only or frozenset({NO_MATCH_LABEL})
        predicted_side = predicted_only or frozenset({NO_MATCH_LABEL})
        for expected_label in expected_side:
            for predicted_label in predicted_side:
                confusions[(expected_label, predicted_label)] += 1

    labels = sorted(true_positive.keys() | false_positive.keys() | false_negative.keys())
    intent_results: list[IntentClassMetrics] = []
    for label in labels:
        intent_results.append(
            _intent_metrics(
                label,
                true_positive[label],
                false_positive[label],
                false_negative[label],
            )
        )
    confusion_results: list[ConfusionPair] = []
    for (expected_label, predicted_label), count in sorted(
        confusions.items(), key=lambda item: (-item[1], item[0][0], item[0][1])
    ):
        confusion_results.append(
            ConfusionPair(
                expected_intent=sanitize_public_text(expected_label),
                predicted_intent=sanitize_public_text(predicted_label),
                count=count,
            )
        )
    return TestsetBadCaseAnalysis(
        testset_id=sanitize_public_text(testset.testset_id),
        intents=tuple(intent_results),
        confusion_pairs=tuple(confusion_results),
        error_distribution=ErrorDistribution(
            no_match=errors["no_match"],
            wrong_route=errors["wrong_route"],
            business_error=errors["business_error"],
            technical_failure=errors["technical_failure"],
        ),
    )


def compute_badcase_analysis(snapshot: EvaluationSnapshot, records: tuple[ExecutionRecord, ...]) -> BadCaseAnalysis:
    """仅从固定快照和基础执行记录计算类别级聚合结果。"""
    return BadCaseAnalysis(testsets=tuple(_compute_testset(testset, records) for testset in snapshot.testsets))
