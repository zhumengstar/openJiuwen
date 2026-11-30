"""VER-004~007：组合验收、三态结论、"未达标≠技术失败"与规则留痕（FEAT-003 T002/T004）。"""

from __future__ import annotations

from finance_builder_base.evaluation.models import (
    AcceptanceRule,
    EvaluationConclusion,
    RuleGroup,
)

from evaluation_agent.acceptance import (
    build_rules_trace,
    evaluate_acceptance,
    evaluate_rule_group,
    judge_conditions,
)
from evaluation_agent.input.models import (
    DEFAULT_RULE_VERSION,
    AcceptanceRuleSet,
    MetricCondition,
)
from tests.evaluation_agent.feat003_helpers import make_testset_metrics


def _metrics() -> tuple:
    """两个测试集的指标集（ts-B.accuracy 不可计算用于无法判定场景）。"""
    ts_a = make_testset_metrics(
        "ts-A",
        {
            "coverage": (1.0, 4, 4),
            "accuracy": (0.9, 9, 10),
            "precision": (0.85, 17, 20),
            "recall": (0.8, 8, 10),
            "f1": (0.85, 34, 40),
        },
    )
    ts_b = make_testset_metrics(
        "ts-B",
        {
            "coverage": (1.0, 2, 2),
            "accuracy": (None, 0, 0),
            "precision": (0.7, 7, 10),
            "recall": (0.7, 7, 10),
            "f1": (0.7, 14, 20),
        },
    )
    return (ts_a, ts_b)


def _ruleset(logic: str, conditions: list[tuple[str, str, str, float]], version: str = "task-2.1") -> AcceptanceRuleSet:
    return AcceptanceRuleSet(
        version=version,
        logic=logic,
        conditions=tuple(
            MetricCondition(testset_id=testset_id, metric=metric, operator=operator, threshold=threshold)
            for testset_id, metric, operator, threshold in conditions
        ),
    )


# ------------------------------------------------------------------ VER-004


def test_ver_004_nested_and_or_parentheses_truth_values():
    """VER-004：AND/OR/括号组合真值正确（三值逻辑与 base 固定语义一致）。"""
    metrics = _metrics()
    # (ts-A.accuracy >= 0.8 AND ts-A.f1 > 0.9) OR (ts-A.precision >= 0.85)
    # = (True AND False) OR True = True
    group = RuleGroup(
        logic="any",
        groups=(
            RuleGroup(
                logic="all",
                rules=(
                    AcceptanceRule(metric="ts-A.accuracy", operator=">=", threshold=0.8),
                    AcceptanceRule(metric="ts-A.f1", operator=">", threshold=0.9),
                ),
            ),
            RuleGroup(
                logic="all",
                rules=(AcceptanceRule(metric="ts-A.precision", operator=">=", threshold=0.85),),
            ),
        ),
    )
    assert evaluate_rule_group(group, metrics) is True

    # 全比较算子语义：>、>=、<、<=、==。
    checks = [
        (">", 0.85, True),
        (">", 0.9, False),
        (">=", 0.9, True),
        ("<", 0.95, True),
        ("<=", 0.9, True),
        ("==", 0.9, True),
        ("==", 0.9000001, False),
    ]
    for operator, threshold, expected in checks:
        single = RuleGroup(
            logic="all",
            rules=(AcceptanceRule(metric="ts-A.accuracy", operator=operator, threshold=threshold),),
        )
        assert evaluate_rule_group(single, metrics) is expected, (operator, threshold)

    # 三值传播：AND 中 False 优先于 unknown；OR 中 True 优先于 unknown。
    unknown = AcceptanceRule(metric="ts-B.accuracy", operator=">=", threshold=0.8)
    true_rule = AcceptanceRule(metric="ts-A.accuracy", operator=">=", threshold=0.8)
    false_rule = AcceptanceRule(metric="ts-A.accuracy", operator="<", threshold=0.8)
    assert evaluate_rule_group(RuleGroup(logic="all", rules=(unknown, false_rule)), metrics) is False
    assert evaluate_rule_group(RuleGroup(logic="all", rules=(unknown, true_rule)), metrics) is None
    assert evaluate_rule_group(RuleGroup(logic="any", rules=(unknown, true_rule)), metrics) is True
    assert evaluate_rule_group(RuleGroup(logic="any", rules=(unknown, false_rule)), metrics) is None


def test_ver_004_per_condition_judgments_recorded():
    """VER-004：逐条件记录判断结果（值、真值、原因）。"""
    metrics = _metrics()
    rules = _ruleset(
        "all",
        [
            ("ts-A", "accuracy", ">=", 0.8),
            ("ts-A", "f1", ">", 0.9),
            ("ts-B", "accuracy", ">=", 0.8),
        ],
    )
    judgments = judge_conditions(rules.conditions, metrics)
    assert len(judgments) == 3
    first, second, third = judgments
    assert first.result is True and first.metric_value == 0.9
    assert second.result is False and second.metric_value == 0.85
    assert third.result is None and third.metric_value is None
    assert third.reason and "不可计算" in third.reason
    # 判断留痕包含完整引用（测试集、指标、算子、阈值）。
    assert (first.testset_id, first.metric, first.operator.value, first.threshold) == (
        "ts-A",
        "accuracy",
        ">=",
        0.8,
    )


# ------------------------------------------------------------------ VER-005


def test_ver_005_uncomputable_referenced_metric_indeterminate():
    """VER-005：被引用指标不可计算时整体结论为"无法判定"，不得判达标。"""
    metrics = _metrics()
    rules = _ruleset(
        "all",
        [("ts-A", "accuracy", ">=", 0.8), ("ts-B", "accuracy", ">=", 0.8)],
    )
    outcome = evaluate_acceptance(rules, metrics, cancelled=False)
    assert outcome.completed is True
    assert outcome.conclusion is EvaluationConclusion.INDETERMINATE
    assert outcome.conclusion is not EvaluationConclusion.PASSED
    # OR 组合下另一个分支为 False 时，unknown 仍然传导为无法判定。
    rules_any = _ruleset(
        "any",
        [("ts-A", "accuracy", "<", 0.8), ("ts-B", "accuracy", ">=", 0.8)],
    )
    outcome_any = evaluate_acceptance(rules_any, metrics, cancelled=False)
    assert outcome_any.conclusion is EvaluationConclusion.INDETERMINATE


# ------------------------------------------------------------------ VER-006


def test_ver_006_failed_is_business_conclusion_on_successful_run():
    """VER-006："未达标"是评测成功完成的业务结论，与技术失败明确区分。"""
    metrics = _metrics()
    rules = _ruleset("all", [("ts-A", "accuracy", ">=", 0.95)])
    outcome = evaluate_acceptance(rules, metrics, cancelled=False)
    # 技术状态：评测成功完成（completed=True，未取消）；业务结论：未达标。
    assert outcome.completed is True
    assert outcome.conclusion is EvaluationConclusion.FAILED
    assert outcome.completion_note == "Run 已完成，结论为完整结论"

    passed = evaluate_acceptance(_ruleset("all", [("ts-A", "accuracy", ">=", 0.8)]), metrics, cancelled=False)
    assert passed.conclusion is EvaluationConclusion.PASSED
    assert passed.completed is True


# ------------------------------------------------------------------ VER-007


def test_ver_007_rules_trace_default_and_task_adjustment():
    """VER-007：留痕默认规则版本、任务级调整与最终生效规则。"""
    testset_ids = ("ts-A", "ts-B")
    default_rules = AcceptanceRuleSet(
        logic="all",
        conditions=tuple(
            MetricCondition(testset_id=testset_id, metric="accuracy", operator=">=", threshold=0.8)
            for testset_id in testset_ids
        ),
    )
    trace_default = build_rules_trace(default_rules, testset_ids)
    assert trace_default.default_version == DEFAULT_RULE_VERSION
    assert trace_default.task_adjusted is False
    assert trace_default.task_adjustment_version is None
    assert trace_default.effective.version == DEFAULT_RULE_VERSION
    assert [(c.testset_id, c.metric, c.operator.value, c.threshold) for c in trace_default.effective.conditions] == [
        ("ts-A", "accuracy", ">=", 0.8),
        ("ts-B", "accuracy", ">=", 0.8),
    ]

    task_rules = _ruleset(
        "any",
        [("ts-A", "f1", ">", 0.8), ("ts-B", "accuracy", ">=", 0.75)],
        version="task-2.1",
    )
    trace_task = build_rules_trace(task_rules, testset_ids)
    assert trace_task.default_version == DEFAULT_RULE_VERSION
    assert trace_task.task_adjusted is True
    assert trace_task.task_adjustment_version == "task-2.1"
    assert trace_task.effective.version == "task-2.1"
    assert trace_task.effective.logic == "any"
    assert len(trace_task.effective.conditions) == 2
