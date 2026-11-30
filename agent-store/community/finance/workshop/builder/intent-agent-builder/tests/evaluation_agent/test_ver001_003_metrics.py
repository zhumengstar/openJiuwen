"""VER-001~003：分测试集指标、分母纪律与可计算性（FEAT-003 T001/T004）。

VER-001：两个测试集的指标分别计算且分母独立，与手工核算一致；
VER-002：业务错误、技术失败、未执行分别计数，不进入同一分母；
VER-003：指标不可计算时给出原因，不以零值或成功状态呈现。
"""

from __future__ import annotations

import pytest

from evaluation_agent.execution import EvaluationRunEngine, ResultCategory
from evaluation_agent.input import build_snapshot, validate_evaluation_task
from evaluation_agent.invoker import A2ASampleInvoker
from evaluation_agent.metrics import compute_run_metrics, compute_testset_metrics
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)
from tests.evaluation_agent.feat003_helpers import make_record, make_testset_snapshot

FAST = {
    "max_concurrency": 4,
    "sample_timeout_seconds": 0.6,
    "transient_retry_backoff_seconds": 0.05,
}


async def _run_two_testsets(tmp_path, fake):
    """两测试集全形态样本（匹配/不匹配/NO_MATCH/业务错误/超时），返回指标。"""
    samples_a = [
        make_sample("a1", "MARK-A1 查账单", ["账单查询"]),
        make_sample("a2", "MARK-A2 转账", ["转账"]),
        make_sample("a3", "MARK-A3 无关", ["NO_MATCH"]),
        make_sample("a4", "MARK-A4 业务失败", ["账单查询"]),
    ]
    samples_b = [
        make_sample("b1", "MARK-B1 转账", ["转账"]),
        make_sample("b2", "MARK-B2 慢样本", ["余额查询"]),
        make_sample("b3", "MARK-B3 查余额", ["余额查询"]),
    ]
    catalog = write_catalog(tmp_path)
    locator_a = write_testset(tmp_path, "ts-a.json", samples_a, testset_id="ts-A")
    locator_b = write_testset(tmp_path, "ts-b.json", samples_b, testset_id="ts-B")
    task = make_task_input(fake.rpc_url, [locator_a, locator_b], catalog, constraints=FAST)
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    engine = EvaluationRunEngine(
        workspace_root=tmp_path,
        run_id="run-metrics",
        invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id="run-metrics"),
        constraints=snapshot.constraints,
    )
    outcome = await engine.run(snapshot)
    return compute_run_metrics(snapshot, outcome.records)


def _behaviors() -> dict:
    return {
        "MARK-A1": {"type": "labels", "labels": ["账单查询"]},
        "MARK-A2": {"type": "labels", "labels": ["余额查询"]},
        "MARK-A3": {"type": "no_match"},
        "MARK-A4": {"type": "fail_task"},
        "MARK-B1": {"type": "labels", "labels": ["转账"]},
        "MARK-B2": {"type": "slow", "sleep": 5.0, "labels": ["余额查询"]},
        "MARK-B3": {"type": "labels", "labels": ["余额查询", "转账"]},
    }


# ------------------------------------------------------------------ VER-001


async def test_ver_001_per_testset_metrics_match_hand_computation(tmp_path):
    """VER-001：两测试集分别计算且来源可区分；五项指标与手工核算一致。"""
    async with FakeTargetAgent(_behaviors()) as fake:
        metrics = await _run_two_testsets(tmp_path, fake)

    assert [testset.testset_id for testset in metrics] == ["ts-A", "ts-B"]
    ts_a, ts_b = metrics

    # ts-A 手工核算：a1 匹配、a2 不匹配、a3 NO_MATCH 匹配、a4 业务错误。
    # coverage=3/4；accuracy=2/3；TP=1/FP=1/FN=1 → P=R=F1=1/2。
    assert (ts_a.total, ts_a.executed) == (4, 3)
    assert ts_a.metric("coverage").value == pytest.approx(0.75)
    assert (ts_a.metric("coverage").numerator, ts_a.metric("coverage").denominator) == (3, 4)
    assert ts_a.metric("accuracy").value == pytest.approx(2 / 3)
    assert (ts_a.metric("accuracy").numerator, ts_a.metric("accuracy").denominator) == (2, 3)
    for name in ("precision", "recall"):
        assert ts_a.metric(name).value == pytest.approx(0.5)
        assert (ts_a.metric(name).numerator, ts_a.metric(name).denominator) == (1, 2)
    assert ts_a.metric("f1").value == pytest.approx(0.5)
    assert (ts_a.metric("f1").numerator, ts_a.metric("f1").denominator) == (2, 4)

    # ts-B 手工核算：b1 匹配、b2 超时（技术失败）、b3 多预测一个标签（不匹配）。
    # coverage=2/3；accuracy=1/2；TP=2/FP=1/FN=0 → P=2/3、R=1、F1=4/5。
    assert (ts_b.total, ts_b.executed) == (3, 2)
    assert ts_b.metric("coverage").value == pytest.approx(2 / 3)
    assert ts_b.metric("accuracy").value == pytest.approx(0.5)
    assert (ts_b.metric("accuracy").numerator, ts_b.metric("accuracy").denominator) == (1, 2)
    assert ts_b.metric("precision").value == pytest.approx(2 / 3)
    assert (ts_b.metric("precision").numerator, ts_b.metric("precision").denominator) == (2, 3)
    assert ts_b.metric("recall").value == pytest.approx(1.0)
    assert (ts_b.metric("recall").numerator, ts_b.metric("recall").denominator) == (2, 2)
    assert ts_b.metric("f1").value == pytest.approx(0.8)
    assert (ts_b.metric("f1").numerator, ts_b.metric("f1").denominator) == (4, 5)

    # 分母独立：ts-A 的分母不含 ts-B 样本（ts-B 共 3 样本，任何分母不为合并值）。
    assert ts_a.metric("accuracy").denominator != ts_b.metric("accuracy").denominator


# ------------------------------------------------------------------ VER-002


async def test_ver_002_three_categories_counted_separately_e2e(tmp_path):
    """VER-002（端到端）：业务错误/技术失败分别计数，不进成功分母。"""
    async with FakeTargetAgent(_behaviors()) as fake:
        metrics = await _run_two_testsets(tmp_path, fake)
    ts_a, ts_b = metrics
    assert ts_a.business_error == 1 and ts_a.technical_failure == 0
    assert ts_b.business_error == 0 and ts_b.technical_failure == 1
    # 成功分母只含已执行样本：业务错误/技术失败不稀释准确率。
    assert ts_a.metric("accuracy").denominator == ts_a.executed == 3
    assert ts_b.metric("accuracy").denominator == ts_b.executed == 2
    assert ts_a.executed + ts_a.business_error + ts_a.technical_failure + ts_a.not_executed == ts_a.total
    assert ts_b.executed + ts_b.business_error + ts_b.technical_failure + ts_b.not_executed == ts_b.total


def test_ver_002_not_executed_counted_separately_synthetic():
    """VER-002（合成记录）：未执行项单独计数，不进入任何成功分母。"""
    testset = make_testset_snapshot(
        "ts-1",
        [("s1", ("账单查询",)), ("s2", ("转账",)), ("s3", ("转账",)), ("s4", ("转账",))],
    )
    records = (
        make_record("ts-1", "s1", ResultCategory.EXECUTED, matched=True, predicted=("账单查询",), no_match=False),
        make_record("ts-1", "s2", ResultCategory.BUSINESS_ERROR),
        make_record("ts-1", "s3", ResultCategory.TECHNICAL_FAILURE),
        make_record("ts-1", "s4", ResultCategory.NOT_EXECUTED),
    )
    metrics = compute_testset_metrics(testset, records)
    assert (metrics.executed, metrics.business_error) == (1, 1)
    assert (metrics.technical_failure, metrics.not_executed) == (1, 1)
    # 覆盖率分母含全部样本；成功分母只含已执行样本。
    assert (metrics.metric("coverage").numerator, metrics.metric("coverage").denominator) == (1, 4)
    assert (metrics.metric("accuracy").numerator, metrics.metric("accuracy").denominator) == (1, 1)


# ------------------------------------------------------------------ VER-003


def test_ver_003_zero_executed_metrics_uncomputable_with_reason():
    """VER-003：全部技术失败时指标不可计算并给出原因，不以零值呈现。"""
    testset = make_testset_snapshot("ts-1", [("s1", ("账单查询",)), ("s2", ("转账",))])
    records = (
        make_record("ts-1", "s1", ResultCategory.TECHNICAL_FAILURE),
        make_record("ts-1", "s2", ResultCategory.TECHNICAL_FAILURE),
    )
    metrics = compute_testset_metrics(testset, records)
    accuracy = metrics.metric("accuracy")
    assert accuracy.value is None
    assert accuracy.value != 0.0
    assert accuracy.denominator == 0
    assert accuracy.reason and "没有已执行样本" in accuracy.reason
    # 不可计算指标可转为 base MetricValue（value=None），不伪装成功。
    base_value = accuracy.to_base_metric_value()
    assert base_value.value is None and base_value.denominator == 0
    # 覆盖率仍可计算（分母为样本总数），与不可计算指标明确区分。
    assert metrics.metric("coverage").value == pytest.approx(0.0)
    assert metrics.metric("coverage").denominator == 2


def test_ver_003_no_positive_evidence_precision_recall_f1_uncomputable():
    """VER-003：已执行样本全为 NO_MATCH 正确时，P/R/F1 不可计算且有原因。"""
    testset = make_testset_snapshot("ts-1", [("s1", ("NO_MATCH",)), ("s2", ("NO_MATCH",))])
    records = (
        make_record("ts-1", "s1", ResultCategory.EXECUTED, matched=True, predicted=(), no_match=True),
        make_record("ts-1", "s2", ResultCategory.EXECUTED, matched=True, predicted=(), no_match=True),
    )
    metrics = compute_testset_metrics(testset, records)
    assert metrics.metric("accuracy").value == pytest.approx(1.0)
    for name in ("precision", "recall", "f1"):
        metric = metrics.metric(name)
        assert metric.value is None
        assert metric.denominator == 0
        assert metric.reason, f"{name} 不可计算必须给出原因"
