"""分测试集指标计算：覆盖率、准确率、精确率、召回率、F1（FEAT-003 T001）。

输入为 FEAT-002 的逐样本执行记录与输入快照（期望标签来自快照，执行记录只
含预测标签与分类）。指标定义（L2 固定）：

- 覆盖率 coverage = 已执行样本数 / 测试集样本总数；
- 准确率 accuracy = 判定正确的已执行样本数 / 已执行样本数（成功分母只含
  已执行样本；业务错误、技术失败、未执行三类分别计数，不进入成功分母）；
- 精确率/召回率/F1 为已执行样本上的多标签 micro 聚合：
  TP = Σ|P∩E|，FP = Σ|P−E|，FN = Σ|E−P|；
  precision = TP/(TP+FP)，recall = TP/(TP+FN)，F1 = 2TP/(2TP+FP+FN)
  （该恒等式与 2PR/(P+R) 等价，且天然满足 base MetricValue 的分子/分母形态）；
- 期望为 NO_MATCH 的样本期望标签集视为空集，预测 NO_MATCH 视为空预测集。

分母纪律：每个指标记录分子与分母；分母为零时指标不可计算，``value`` 为
None 并给出明确原因，不以零值或成功状态掩盖（VER-002/VER-003）。
"""

from __future__ import annotations

from finance_builder_base.contracts import ContractModel
from finance_builder_base.evaluation.models import MetricValue
from pydantic import Field

from evaluation_agent.contracts import EXPECTED_NO_MATCH
from evaluation_agent.execution.records import ExecutionRecord, ResultCategory
from evaluation_agent.input.snapshot import EvaluationSnapshot, TestsetSnapshot

COVERAGE = "coverage"
ACCURACY = "accuracy"
PRECISION = "precision"
RECALL = "recall"
F1 = "f1"

#: 指标输出顺序固定，报告与测试按此顺序消费。
METRIC_ORDER: tuple[str, ...] = (COVERAGE, ACCURACY, PRECISION, RECALL, F1)


def metric_key(testset_id: str, metric: str) -> str:
    """验收规则引用指标的键：``<测试集标识>.<指标名>``。"""
    return f"{testset_id}.{metric}"


class MetricResult(ContractModel):
    """单测试集单指标：数值、分子、分母与不可计算原因（公共安全文本）。"""

    testset_id: str = Field(min_length=1)
    name: str = Field(min_length=1)
    value: float | None
    numerator: int = Field(ge=0)
    denominator: int = Field(ge=0)
    reason: str | None = None

    def to_base_metric_value(self) -> MetricValue:
        """转为 base MetricValue（验收求值消费；不可计算时 value=None）。"""
        return MetricValue(
            name=metric_key(self.testset_id, self.name),
            value=self.value,
            numerator=self.numerator,
            denominator=self.denominator,
        )


class TestsetMetrics(ContractModel):
    """单测试集的分类计数与指标集合（三类结果分别计数，分母分离）。"""

    testset_id: str = Field(min_length=1)
    total: int = Field(ge=0)
    executed: int = Field(ge=0)
    matched: int = Field(ge=0)
    mismatched: int = Field(ge=0)
    business_error: int = Field(ge=0)
    technical_failure: int = Field(ge=0)
    not_executed: int = Field(ge=0)
    metrics: tuple[MetricResult, ...]

    def metric(self, name: str) -> MetricResult:
        for result in self.metrics:
            if result.name == name:
                return result
        raise KeyError(f"metric {name!r} not computed for testset {self.testset_id!r}")


def _expected_label_set(expected_intents: tuple[str, ...]) -> frozenset[str]:
    """期望标签集：期望 NO_MATCH 的样本视为空集（micro 聚合不贡献正例）。"""
    if expected_intents == (EXPECTED_NO_MATCH,):
        return frozenset()
    return frozenset(expected_intents)


def _predicted_label_set(record: ExecutionRecord) -> frozenset[str]:
    if record.no_match or not record.predicted_labels:
        return frozenset()
    return frozenset(record.predicted_labels)


def compute_testset_metrics(testset: TestsetSnapshot, records: tuple[ExecutionRecord, ...]) -> TestsetMetrics:
    """计算单个测试集的指标；只消费属于该测试集的执行记录。"""
    own = [record for record in records if record.testset_id == testset.testset_id]
    # sample_id 仅在单个测试集内唯一：期望标签以 (testset_id, sample_id) 复合键索引。
    expected_by_sample = {
        (testset.testset_id, sample.sample_id): sample.expected_intents for sample in testset.testset.samples
    }
    executed = [record for record in own if record.category is ResultCategory.EXECUTED]
    business_error = sum(1 for record in own if record.category is ResultCategory.BUSINESS_ERROR)
    technical_failure = sum(1 for record in own if record.category is ResultCategory.TECHNICAL_FAILURE)
    not_executed = sum(1 for record in own if record.category is ResultCategory.NOT_EXECUTED)

    total = len(own)
    matched = sum(1 for record in executed if record.matched is True)
    mismatched = sum(1 for record in executed if record.matched is False)

    true_positive = 0
    false_positive = 0
    false_negative = 0
    for record in executed:
        predicted = _predicted_label_set(record)
        expected = _expected_label_set(expected_by_sample.get((record.testset_id, record.sample_id), ()))
        true_positive += len(predicted & expected)
        false_positive += len(predicted - expected)
        false_negative += len(expected - predicted)

    testset_id = testset.testset_id
    metrics: list[MetricResult] = []

    # 覆盖率：分母为测试集样本总数。
    metrics.append(
        MetricResult(
            testset_id=testset_id,
            name=COVERAGE,
            value=len(executed) / total if total else None,
            numerator=len(executed),
            denominator=total,
            reason=None if total else "测试集没有样本，覆盖率分母为零",
        )
    )

    # 准确率：成功分母只含已执行样本。
    if executed:
        metrics.append(
            MetricResult(
                testset_id=testset_id,
                name=ACCURACY,
                value=matched / len(executed),
                numerator=matched,
                denominator=len(executed),
            )
        )
    else:
        metrics.append(
            MetricResult(
                testset_id=testset_id,
                name=ACCURACY,
                value=None,
                numerator=0,
                denominator=0,
                reason="没有已执行样本，准确率成功分母为零",
            )
        )

    # 精确率 / 召回率 / F1：micro 聚合，分母为零即不可计算并给出原因。
    precision_denominator = true_positive + false_positive
    metrics.append(
        MetricResult(
            testset_id=testset_id,
            name=PRECISION,
            value=true_positive / precision_denominator if precision_denominator else None,
            numerator=true_positive,
            denominator=precision_denominator,
            reason=None if precision_denominator else "已执行样本没有任何预测标签，精确率分母为零",
        )
    )
    recall_denominator = true_positive + false_negative
    metrics.append(
        MetricResult(
            testset_id=testset_id,
            name=RECALL,
            value=true_positive / recall_denominator if recall_denominator else None,
            numerator=true_positive,
            denominator=recall_denominator,
            reason=None if recall_denominator else "已执行样本没有任何期望标签，召回率分母为零",
        )
    )
    f1_denominator = 2 * true_positive + false_positive + false_negative
    metrics.append(
        MetricResult(
            testset_id=testset_id,
            name=F1,
            value=2 * true_positive / f1_denominator if f1_denominator else None,
            numerator=2 * true_positive,
            denominator=f1_denominator,
            reason=None if f1_denominator else "已执行样本没有正例标签证据，F1 分母为零",
        )
    )

    return TestsetMetrics(
        testset_id=testset_id,
        total=total,
        executed=len(executed),
        matched=matched,
        mismatched=mismatched,
        business_error=business_error,
        technical_failure=technical_failure,
        not_executed=not_executed,
        metrics=tuple(metrics),
    )


def compute_run_metrics(
    snapshot: EvaluationSnapshot, records: tuple[ExecutionRecord, ...]
) -> tuple[TestsetMetrics, ...]:
    """分测试集聚合指标；不混合测试集样本，来源可区分。"""
    return tuple(compute_testset_metrics(testset, records) for testset in snapshot.testsets)
