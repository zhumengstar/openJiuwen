"""组合验收：规则求值、逐条件判断记录、三态结论与规则留痕（FEAT-003 T002）。

规则形态：任务输入的 ``AcceptanceRuleSet``（all/any + 条件列表）转换为 base
``RuleGroup`` 求值；AND/OR/括号组合即 base ``RuleGroup`` 的 all/any 与嵌套
``groups``。比较算子集合固定为 ``>``、``>=``、``<``、``<=``、``==``
（base ``RuleOperator``），规则不执行任意代码——只做结构化解析与真值求值。

真值语义复用 base ``compare_metric``/``evaluate_rules``（同一三值逻辑：任一被引用
指标不可计算 → 该条件 unknown → 整体可能为"无法判定"），不在 intent 侧另起
平行实现；逐条件判断记录与 base 求值共用同一份指标映射与比较函数，保证一致。

三态结论（base ``EvaluationConclusion``）：

- 达标 PASSED / 未达标 FAILED / 无法判定 INDETERMINATE；
- "未达标"是评测成功完成后的业务结论，与执行级技术失败明确区分；
- 未完成 Run（取消或存在未执行样本）结论绝不为"达标"：取消 → CANCELLED，
  其他未完成 → INDETERMINATE，"无法判定"优先于"达标"。

规则留痕：默认规则版本、任务级调整（是否发生、其版本）与最终生效规则。
"""

from __future__ import annotations

from finance_builder_base.contracts import ContractModel
from finance_builder_base.evaluation import (
    AcceptanceRule,
    EvaluationConclusion,
    MetricValue,
    RuleGroup,
    RuleOperator,
    compare_metric,
    evaluate_rules,
)
from pydantic import Field

from evaluation_agent.input.models import (
    DEFAULT_RULE_VERSION,
    AcceptanceRuleSet,
    MetricCondition,
)
from evaluation_agent.input.snapshot import default_acceptance_rules
from evaluation_agent.metrics import MetricResult, TestsetMetrics, metric_key


class ConditionJudgment(ContractModel):
    """单条验收条件的判断留痕：引用、阈值、指标值、真值与不可判定原因。"""

    testset_id: str = Field(min_length=1)
    metric: str = Field(min_length=1)
    operator: RuleOperator
    threshold: float
    metric_value: float | None
    result: bool | None
    reason: str | None = None


class RulesTrace(ContractModel):
    """规则留痕：默认规则版本、任务级调整与最终生效规则。"""

    default_version: str = Field(min_length=1)
    task_adjusted: bool
    task_adjustment_version: str | None = None
    effective: AcceptanceRuleSet


class AcceptanceOutcome(ContractModel):
    """验收结果：三态结论、逐条件判断、规则留痕与完成度。"""

    conclusion: EvaluationConclusion
    condition_judgments: tuple[ConditionJudgment, ...]
    rules_trace: RulesTrace
    completed: bool
    completion_note: str = Field(min_length=1)


def ruleset_to_rule_group(rules: AcceptanceRuleSet) -> RuleGroup:
    """把任务规则集转换为 base RuleGroup（条件键为 ``测试集.指标``）。"""
    return RuleGroup(
        logic=rules.logic,
        rules=tuple(
            AcceptanceRule(
                metric=metric_key(condition.testset_id, condition.metric),
                operator=condition.operator,
                threshold=condition.threshold,
            )
            for condition in rules.conditions
        ),
    )


def _metrics_map(testset_metrics: tuple[TestsetMetrics, ...]) -> dict[str, MetricValue]:
    values: dict[str, MetricValue] = {}
    for testset in testset_metrics:
        for metric in testset.metrics:
            values[metric_key(testset.testset_id, metric.name)] = metric.to_base_metric_value()
    return values


def _reason_lookup(testset_metrics: tuple[TestsetMetrics, ...]) -> dict[str, MetricResult]:
    reasons: dict[str, MetricResult] = {}
    for testset in testset_metrics:
        for metric in testset.metrics:
            reasons[metric_key(testset.testset_id, metric.name)] = metric
    return reasons


def judge_conditions(
    conditions: tuple[MetricCondition, ...],
    testset_metrics: tuple[TestsetMetrics, ...],
) -> tuple[ConditionJudgment, ...]:
    """逐条件判断：与 base 求值共用同一比较函数与指标映射。"""
    values = _metrics_map(testset_metrics)
    reasons = _reason_lookup(testset_metrics)
    judgments: list[ConditionJudgment] = []
    for condition in conditions:
        key = metric_key(condition.testset_id, condition.metric)
        metric = values.get(key)
        if metric is None or metric.value is None:
            referenced = reasons.get(key)
            reason = referenced.reason if referenced is not None and referenced.reason else "被引用指标不可计算"
            judgments.append(
                ConditionJudgment(
                    testset_id=condition.testset_id,
                    metric=condition.metric,
                    operator=condition.operator,
                    threshold=condition.threshold,
                    metric_value=None,
                    result=None,
                    reason=reason,
                )
            )
            continue
        rule = AcceptanceRule(metric=key, operator=condition.operator, threshold=condition.threshold)
        judgments.append(
            ConditionJudgment(
                testset_id=condition.testset_id,
                metric=condition.metric,
                operator=condition.operator,
                threshold=condition.threshold,
                metric_value=metric.value,
                result=compare_metric(metric.value, rule),
            )
        )
    return tuple(judgments)


def evaluate_rule_group(group: RuleGroup, testset_metrics: tuple[TestsetMetrics, ...]) -> bool | None:
    """按 base 固定三值语义求值组合规则（AND/OR/嵌套括号）。"""
    return evaluate_rules(group, _metrics_map(testset_metrics))


def build_rules_trace(rules: AcceptanceRuleSet, testset_ids: tuple[str, ...]) -> RulesTrace:
    """规则留痕：默认版本恒定记录；与默认规则不一致即存在任务级调整。"""
    default_rules = default_acceptance_rules(testset_ids)
    task_adjusted = rules.model_dump(mode="json") != default_rules.model_dump(mode="json")
    return RulesTrace(
        default_version=DEFAULT_RULE_VERSION,
        task_adjusted=task_adjusted,
        task_adjustment_version=rules.version if task_adjusted else None,
        effective=rules,
    )


def evaluate_acceptance(
    rules: AcceptanceRuleSet,
    testset_metrics: tuple[TestsetMetrics, ...],
    *,
    cancelled: bool,
) -> AcceptanceOutcome:
    """合成整体验收结论（三态；未完成 Run 绝不为"达标"）。

    完成度：未取消且全部测试集无未执行样本为完成；取消 → CANCELLED，其他
    未完成 → INDETERMINATE（"无法判定"优先于"达标"）。
    """
    testset_ids = tuple(testset.testset_id for testset in testset_metrics)
    total_not_executed = sum(testset.not_executed for testset in testset_metrics)
    completed = not cancelled and total_not_executed == 0
    judgments = judge_conditions(rules.conditions, testset_metrics)
    trace = build_rules_trace(rules, testset_ids)

    if cancelled:
        conclusion = EvaluationConclusion.CANCELLED
        completion_note = f"Run 已取消：{total_not_executed} 个样本未执行，结论按未完成处理"
    elif total_not_executed:
        conclusion = EvaluationConclusion.INDETERMINATE
        completion_note = f"Run 未完成：{total_not_executed} 个样本未执行，整体结论无法判定"
    else:
        decision = evaluate_rule_group(ruleset_to_rule_group(rules), testset_metrics)
        conclusion = {
            True: EvaluationConclusion.PASSED,
            False: EvaluationConclusion.FAILED,
            None: EvaluationConclusion.INDETERMINATE,
        }[decision]
        completion_note = "Run 已完成，结论为完整结论"

    return AcceptanceOutcome(
        conclusion=conclusion,
        condition_judgments=judgments,
        rules_trace=trace,
        completed=completed,
        completion_note=completion_note,
    )
