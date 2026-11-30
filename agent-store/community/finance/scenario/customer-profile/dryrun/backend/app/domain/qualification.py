"""正式行动资格合同。

布尔语义：`AND(required) AND AND(each OR group)`。同一成员可同时 required 且属于多个替代组，
成员身份不能互相覆盖。`A ∧ (A∨B) ∧ (A∨C) ≡ A`。

指标硬门独立于意图 OR；动作固化目标产品、observed_score 和政策 ID/版本/threshold。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from decimal import Decimal
from typing import Any

from app.core.errors import UnprocessableEntityError


@dataclass
class QualificationResult:
    allow: bool
    reason_code: str
    required_missing: list[str] = field(default_factory=list)
    groups_unsatisfied: list[list[str]] = field(default_factory=list)
    metric_gate: dict[str, Any] | None = None
    detail: dict[str, Any] = field(default_factory=dict)

    def as_dict(self) -> dict[str, Any]:
        return {
            "allow": self.allow,
            "reason_code": self.reason_code,
            "required_missing": self.required_missing,
            "groups_unsatisfied": self.groups_unsatisfied,
            "metric_gate": self.metric_gate,
            "detail": self.detail,
        }


def evaluate_contract(required: list[str], alternatives: list[list[str]], active: set[str]) -> QualificationResult:
    """纯布尔 oracle。空 required/alternatives 规范化后判定。"""
    req = [str(x) for x in (required or [])]
    alts = [[str(x) for x in (group or [])] for group in (alternatives or [])]

    # 空替代组视为不满足条件（冻结 schema 下应报 422，这里给确定性结果）
    for group in alts:
        if len(group) == 0:
            raise UnprocessableEntityError("empty alternative group")

    required_missing = [r for r in req if r not in active]
    groups_unsatisfied = [g for g in alts if not any(member in active for member in g)]

    allow = not required_missing and not groups_unsatisfied
    reason = "ok" if allow else "qualification_not_met"
    if required_missing:
        reason = "required_missing"
    elif groups_unsatisfied:
        reason = "alternative_group_unsatisfied"
    return QualificationResult(
        allow=allow,
        reason_code=reason,
        required_missing=required_missing,
        groups_unsatisfied=groups_unsatisfied,
    )


def evaluate_metric_gate(
    *,
    product: str,
    action_product: str,
    observed_score: Decimal | None,
    current_score: Decimal | None,
    threshold: Decimal | None,
) -> tuple[bool, dict[str, Any]]:
    """指标硬门：目标产品一致 + 当前分数 ≥ 政策阈值。"""

    gate: dict[str, Any] = {
        "product": product,
        "action_product": action_product,
        "observed_score": str(observed_score) if observed_score is not None else None,
        "current_score": str(current_score) if current_score is not None else None,
        "threshold": str(threshold) if threshold is not None else None,
    }
    if action_product and product and product != action_product:
        gate["reason"] = "target_product_changed"
        return False, gate
    if threshold is None:
        gate["reason"] = "no_policy_threshold"
        return False, gate
    if current_score is None:
        gate["reason"] = "current_score_unknown"
        return False, gate
    if current_score < threshold:
        gate["reason"] = "below_policy_threshold"
        return False, gate
    gate["reason"] = "metric_ok"
    return True, gate


def evaluate_action_qualification(
    *,
    required: list[str],
    alternatives: list[list[str]],
    active_topics: set[str],
    product: str = "",
    action_product: str = "",
    observed_score: Decimal | None = None,
    current_score: Decimal | None = None,
    threshold: Decimal | None = None,
    metric_required: bool = False,
) -> QualificationResult:
    """组合：主题合同 + （可选）指标硬门。指标门不被属性/城市等抵消。"""
    result = evaluate_contract(required, alternatives, active_topics)
    # 目标产品一致性：动作固化的目标产品与被评估产品不混用（ACT-Q-34）
    if product and action_product and product != action_product:
        result.metric_gate = {
            "product": product,
            "action_product": action_product,
            "reason": "target_product_changed",
        }
        result.allow = False
        result.reason_code = "target_product_changed"
        return result
    if metric_required:
        ok, gate = evaluate_metric_gate(
            product=product,
            action_product=action_product,
            observed_score=observed_score,
            current_score=current_score,
            threshold=threshold,
        )
        result.metric_gate = gate
        if not ok:
            result.allow = False
            result.reason_code = gate.get("reason", "metric_gate_failed")
    return result
