"""FEAT-003 契约测试公共构造：合成执行记录、测试集快照与指标集。"""

from __future__ import annotations

from evaluation_agent.execution import ExecutionRecord, ResultCategory
from evaluation_agent.input.models import EvaluationSample, TestSet
from evaluation_agent.input.snapshot import TestsetSnapshot
from evaluation_agent.metrics import MetricResult, TestsetMetrics


def make_record(
    testset_id: str,
    sample_id: str,
    category: ResultCategory,
    *,
    matched: bool | None = None,
    predicted: tuple[str, ...] | None = None,
    no_match: bool | None = None,
) -> ExecutionRecord:
    """合成一条执行记录（确定性指标计算的输入）。"""
    return ExecutionRecord(
        run_id="run-synthetic",
        testset_id=testset_id,
        sample_id=sample_id,
        context_id=f"ctx-{testset_id}-{sample_id}",
        category=category,
        matched=matched,
        predicted_labels=predicted,
        no_match=no_match,
        latency_ms=1.0,
        attempts=1,
    )


def make_testset_snapshot(testset_id: str, samples: list[tuple[str, tuple[str, ...]]]) -> TestsetSnapshot:
    """合成测试集快照：[(sample_id, expected_intents), ...]。"""
    return TestsetSnapshot(
        testset_id=testset_id,
        version="v-synthetic",
        digest="0" * 64,
        testset=TestSet(
            testset_id=testset_id,
            version="v-synthetic",
            samples=tuple(
                EvaluationSample(sample_id=sample_id, query=f"q-{sample_id}", expected_intents=expected)
                for sample_id, expected in samples
            ),
        ),
    )


def make_testset_metrics(
    testset_id: str,
    metrics: dict[str, tuple[float | None, int, int]],
    *,
    not_executed: int = 0,
) -> TestsetMetrics:
    """手工构造测试集指标集：{name: (value, numerator, denominator)}。"""
    results = []
    for name, (value, numerator, denominator) in metrics.items():
        reason = "测试构造的不可计算指标" if value is None else None
        results.append(
            MetricResult(
                testset_id=testset_id,
                name=name,
                value=value,
                numerator=numerator,
                denominator=denominator,
                reason=reason,
            )
        )
    executed = sum(1 for _, (value, _, _) in metrics.items() if value is not None)
    return TestsetMetrics(
        testset_id=testset_id,
        total=executed + not_executed,
        executed=executed,
        matched=0,
        mismatched=0,
        business_error=0,
        technical_failure=0,
        not_executed=not_executed,
        metrics=tuple(results),
    )
