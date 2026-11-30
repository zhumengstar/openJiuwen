"""评测输入校验入口：信封拒绝、模型解析、数量与规则语义校验。

所有失败转化为携带反问项的 ``EvaluationInputError``；不伪造默认材料。
"""

from __future__ import annotations

from typing import Any

from finance_builder_base.contracts import ErrorDetail, sanitize_public_text
from pydantic import ValidationError

from evaluation_agent.input.models import (
    COMPUTABLE_METRICS,
    AcceptanceRuleSet,
    ClarificationItem,
    EvaluationInputError,
    EvaluationTaskInput,
)


def reject_rpc_envelope(raw: Any) -> None:
    """拒绝 `{operation, payload}` RPC 信封输入。"""
    is_mapping = isinstance(raw, dict)
    has_operation = is_mapping and "operation" in raw
    has_payload = is_mapping and "payload" in raw
    if all((has_operation, has_payload)):
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.input.rpc_envelope",
                message="rpc envelope input is not accepted",
            ),
            (
                ClarificationItem(
                    field="operation/payload",
                    reason="输入为 RPC 信封，请改以业务参数形式转交评测任务",
                ),
            ),
        )


def _item_from_error(error: dict[str, Any]) -> ClarificationItem:
    loc = ".".join(str(part) for part in error.get("loc", ())) or "(root)"
    if error.get("type") == "missing":
        reason = "缺少必填输入项"
    else:
        # 只取错误类型与消息，不回显输入值；脱敏截断保证公共安全。
        reason = sanitize_public_text(str(error.get("msg", "输入无效")))[:200]
    return ClarificationItem(field=loc, reason=reason)


def validate_evaluation_task(raw: Any) -> EvaluationTaskInput:
    """校验任务输入（信封、结构、数量、入口），失败时给出结构化反问项。"""
    reject_rpc_envelope(raw)
    if not isinstance(raw, dict):
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.input.invalid",
                message="evaluation task input must be a mapping",
            ),
            (ClarificationItem(field="(root)", reason="评测任务输入必须是结构化对象"),),
        )
    try:
        task = EvaluationTaskInput.model_validate(raw)
    except ValidationError as exc:
        items = tuple(_item_from_error(error) for error in exc.errors())
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.input.invalid",
                message="evaluation task input failed validation",
            ),
            items,
        ) from exc
    if task.intent_catalog is None:
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.input.missing",
                message="standard intent catalog is required",
            ),
            (
                ClarificationItem(
                    field="intent_catalog",
                    reason="缺少标准 Intent 清单，请提供 requirements/ 下的清单材料",
                ),
            ),
        )
    return task


def validate_acceptance_rules(rules: AcceptanceRuleSet, *, testset_ids: frozenset[str]) -> None:
    """验收规则只允许引用本次任务的测试集与本次可计算指标。"""
    items: list[ClarificationItem] = []
    for index, condition in enumerate(rules.conditions):
        field = f"acceptance_rules.conditions[{index}]"
        if condition.metric not in COMPUTABLE_METRICS:
            items.append(
                ClarificationItem(
                    field=f"{field}.metric",
                    reason=f"指标 {condition.metric!r} 本次不可计算，"
                    f"可计算指标：{', '.join(sorted(COMPUTABLE_METRICS))}",
                )
            )
        if condition.testset_id not in testset_ids:
            items.append(
                ClarificationItem(
                    field=f"{field}.testset_id",
                    reason="规则引用了不属于本次任务的测试集",
                )
            )
    if items:
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.rules.invalid",
                message="acceptance rules reference non-computable inputs",
            ),
            tuple(items),
        )
