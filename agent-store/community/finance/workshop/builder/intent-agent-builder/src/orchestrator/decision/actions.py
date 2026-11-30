"""结构化决策输出 NextAction 模型与非法输出显式拒绝（FEAT-004 / T001，VER-001 前段）。

语义（Orchestrator L1 §3.4）：编排决策以结构化的下一步动作输出（参考 Scheduling
Builder 的 NextAction 枚举模式），不实现为固定状态机：

- ``call_agent``：调用指定专业 Agent（四个专业 Agent 白名单之一），携带明确工作
  目标与材料引用；
- ``launch_for_evaluation``：请求运行控制拉起待测实例并转交 Evaluation（携带
  待测产物引用；转交目标恒为 Evaluation Agent）；
- ``ask_user``：反问用户（至少一条待答问题）；
- ``finish_turn``：结束本轮（携带本轮结论回复；**不许携带** ``passed``——
  评测结论只能由编排循环在解析有效 Evaluation 结果后设置，决策引擎自称
  达标/未达标即非法输出）。

每个动作携带依据字段（``reason``）。非法输出——未知动作、目标 Agent 不存在
（白名单外）、缺必填字段、禁带字段——经 ``parse_next_action`` 显式拒绝
（``InvalidDecisionOutputError``，带公共安全错误码），绝不静默落到默认路径；
直接构造模型同样按动作种类强制必填字段（赋值校验 + extra=forbid 继承 base
``ContractModel``）。
"""

from __future__ import annotations

from enum import Enum
from typing import Any, Literal

from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ResourceRef,
)
from pydantic import Field, model_validator

from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_EVALUATION,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_INTENT_INGESTION,
    PendingQuestion,
)

#: 决策动作可调用的专业 Agent 白名单（目标 Agent 不存在即非法输出）。
CALLABLE_AGENT_IDS: tuple[str, ...] = (
    AGENT_ID_INTENT_INGESTION,
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_EVALUATION,
)

_AGENT_PATTERN = (
    rf"^({AGENT_ID_INTENT_INGESTION}|{AGENT_ID_DATA_FACTORY}"
    rf"|{AGENT_ID_INTENT_AGENT_DEVELOPER}|{AGENT_ID_EVALUATION})$"
)


class NextActionKind(str, Enum):
    """结构化下一步动作（L1 §3.4 枚举模式；非固定状态机）。"""

    CALL_AGENT = "call_agent"
    LAUNCH_FOR_EVALUATION = "launch_for_evaluation"
    ASK_USER = "ask_user"
    FINISH_TURN = "finish_turn"


class InvalidDecisionOutputError(ValueError):
    """非法决策输出：显式拒绝，message 公共安全（不含模型推理原文）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail

    @property
    def code(self) -> str:
        return self.detail.code


def _reject(code: str, message: str, field: str | None = None) -> InvalidDecisionOutputError:
    return InvalidDecisionOutputError(ErrorDetail(code=code, message=message, field=field))


class EvaluationRuleCondition(ContractModel):
    """用户指定的单条可计算评测条件。"""

    testset_ref: ResourceRef
    metric: Literal["coverage", "accuracy", "precision", "recall", "f1"]
    operator: Literal[">", ">=", "<", "<=", "==", "!="]
    threshold: float


class EvaluationAcceptancePolicy(ContractModel):
    """随 launch 动作交接的任务级验收规则。"""

    version: str = Field(default="task-1.0", min_length=1)
    logic: Literal["all", "any"] = "all"
    conditions: list[EvaluationRuleCondition] = Field(min_length=1)


class EvaluationAnalysisSwitches(ContractModel):
    """随 launch 动作交接的评测分析开关。"""

    badcase_analysis: bool = False
    diagnostic_mode: bool = False


class DecisionPair(ContractModel):
    """批量裁决登记的单项（intent-ingestion call_agent 专用）。"""

    finding_id: str = Field(pattern=r"^[a-z][a-z0-9_-]*-[0-9a-f]{16}$")
    decision: Literal["confirm", "reject"]
    note: str | None = Field(default=None, min_length=1, max_length=1000)


class IngestionReviewTarget(ContractModel):
    """对当前 Intent 目录执行定向语义复核的非裁决证据。"""

    intent_names: tuple[str, str]
    boundary_rule: str = Field(min_length=1, max_length=2000)

    @model_validator(mode="after")
    def validate_pair(self) -> IngestionReviewTarget:
        normalized = tuple(name.strip() for name in self.intent_names)
        if any(not name for name in normalized) or len(set(normalized)) != 2:
            raise ValueError("review target requires two distinct Intent names")
        object.__setattr__(self, "intent_names", normalized)
        return self


class NextAction(ContractModel):
    """一轮决策的结构化输出：动作 + 目标 + 依据。

    必填字段按动作种类强制（``model_validator``）：缺必填字段即非法输出。
    ``target_agent`` 仅 ``call_agent`` 携带（白名单校验）；其余动作携带目标
    Agent 属非法。``passed`` 不许由决策输出携带——评测结论只能由编排循环在
    解析有效 Evaluation 结果后设置（决策引擎自称达标/未达标即非法输出）。
    """

    kind: NextActionKind
    reason: str = ""
    target_agent: str | None = Field(default=None, pattern=_AGENT_PATTERN)
    goal: str = ""
    material_refs: list[ResourceRef] = Field(default_factory=list)
    finding_id: str | None = Field(
        default=None,
        pattern=r"^[a-z][a-z0-9_-]*-[0-9a-f]{16}$",
    )
    decision: Literal["confirm", "reject"] | None = None
    note: str | None = Field(default=None, min_length=1, max_length=1000)
    decisions: tuple[DecisionPair, ...] | None = Field(
        default=None,
        min_length=1,
    )
    work_id: str | None = Field(
        default=None,
        min_length=1,
        max_length=128,
        pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]*$",
    )
    ingestion_operation: Literal["review_current"] | None = None
    review_targets: tuple[IngestionReviewTarget, ...] | None = Field(
        default=None,
        min_length=1,
    )
    lineage_operation: Literal["inspect_lineage", "reconcile_affected_data"] | None = None
    diagnosis_operation: Literal["diagnose_wrong_routes"] | None = None
    artifact_ref: ResourceRef | None = None
    acceptance_rules: EvaluationAcceptancePolicy | None = None
    switches: EvaluationAnalysisSwitches | None = None
    questions: list[PendingQuestion] = Field(default_factory=list)
    reply: str = ""
    passed: bool | None = None

    @model_validator(mode="after")
    def required_fields_per_kind(self) -> NextAction:
        if self.kind is NextActionKind.CALL_AGENT:
            if self.target_agent is None:
                raise ValueError("call_agent requires a target specialist agent")
            if not self.goal.strip():
                raise ValueError("call_agent requires an explicit work objective")
        elif self.kind is NextActionKind.LAUNCH_FOR_EVALUATION:
            if self.artifact_ref is None:
                raise ValueError("launch_for_evaluation requires the artifact under test")
        elif self.kind is NextActionKind.ASK_USER:
            if not self.questions:
                raise ValueError("ask_user requires at least one question")
        elif self.kind is NextActionKind.FINISH_TURN:
            if not self.reply.strip():
                raise ValueError("finish_turn requires an explicit closing reply")
            if self.passed is not None:
                # 决策引擎不得自称评测结论（L1 §6：Orchestrator 不重新计算或
                # 伪造评测结论）；passed 只能由编排循环在解析有效 Evaluation
                # 结果后设置。
                raise ValueError(
                    "finish_turn may not carry an evaluation conclusion "
                    "(passed is set only from a valid Evaluation result)"
                )
        if self.kind is not NextActionKind.CALL_AGENT and self.target_agent is not None:
            raise ValueError("target_agent is only valid for call_agent")
        has_single_finding_decision = any(
            (self.finding_id is not None, self.decision is not None, self.note is not None)
        )
        if has_single_finding_decision:
            has_valid_finding_decision = all(
                (
                    self.kind is NextActionKind.CALL_AGENT,
                    self.target_agent == AGENT_ID_INTENT_INGESTION,
                    self.finding_id is not None,
                    self.decision is not None,
                )
            )
            if not has_valid_finding_decision:
                raise ValueError(
                    "finding decision fields require an intent-ingestion "
                    "call_agent action and must be supplied together"
                )
        if self.decisions:
            has_valid_bulk_decisions = all(
                (
                    self.kind is NextActionKind.CALL_AGENT,
                    self.target_agent == AGENT_ID_INTENT_INGESTION,
                    self.finding_id is None,
                    self.decision is None,
                    self.note is None,
                )
            )
            if not has_valid_bulk_decisions:
                raise ValueError(
                    "bulk decisions require an intent-ingestion call_agent "
                    "action and are mutually exclusive with a single "
                    "finding_id/decision pair"
                )
        has_work_id = self.work_id is not None
        is_ingestion_call = self.kind is NextActionKind.CALL_AGENT and self.target_agent == AGENT_ID_INTENT_INGESTION
        if has_work_id and not is_ingestion_call:
            raise ValueError("work_id is only valid for an intent-ingestion call_agent action")
        if self.kind is NextActionKind.CALL_AGENT and self.target_agent == AGENT_ID_INTENT_INGESTION:
            normalized_goal = self.goal.casefold()
            if self.work_id is None and "work_id" in normalized_goal:
                raise ValueError("intent-ingestion work_id must use the structured work_id field")
            review_markers = (
                "review_current",
                "ingestion_operation",
                "review_targets",
            )
            if self.ingestion_operation is None and any(marker in normalized_goal for marker in review_markers):
                raise ValueError(
                    "intent-ingestion review control must use structured ingestion_operation and review_targets fields"
                )
        if self.ingestion_operation is not None or self.review_targets is not None:
            has_valid_review_control = all(
                (
                    self.kind is NextActionKind.CALL_AGENT,
                    self.target_agent == AGENT_ID_INTENT_INGESTION,
                    self.ingestion_operation == "review_current",
                    bool(self.review_targets),
                    self.work_id is not None,
                    self.finding_id is None,
                    self.decision is None,
                    self.note is None,
                    self.decisions is None,
                )
            )
            if not has_valid_review_control:
                raise ValueError(
                    "review_current requires work_id and non-empty review_targets "
                    "on an intent-ingestion call_agent action and cannot carry decisions"
                )
        has_lineage_operation = self.lineage_operation is not None
        is_data_factory_call = self.kind is NextActionKind.CALL_AGENT and self.target_agent == AGENT_ID_DATA_FACTORY
        if has_lineage_operation and not is_data_factory_call:
            raise ValueError("lineage_operation is only valid for a data-factory call_agent action")
        has_diagnosis_operation = self.diagnosis_operation is not None
        if has_diagnosis_operation and not is_data_factory_call:
            raise ValueError("diagnosis_operation is only valid for a data-factory call_agent action")
        if self.lineage_operation is not None and self.diagnosis_operation is not None:
            raise ValueError("lineage_operation and diagnosis_operation are mutually exclusive")
        has_evaluation_policy = self.acceptance_rules is not None or self.switches is not None
        is_evaluation_launch = self.kind is NextActionKind.LAUNCH_FOR_EVALUATION
        if has_evaluation_policy and not is_evaluation_launch:
            raise ValueError("evaluation policy fields are only valid for launch_for_evaluation")
        return self


#: 各动作种类的必填字段（``parse_next_action`` 预检，缺失即显式拒绝）。
_REQUIRED_FIELDS: dict[NextActionKind, tuple[str, ...]] = {
    NextActionKind.CALL_AGENT: ("target_agent", "goal"),
    NextActionKind.LAUNCH_FOR_EVALUATION: ("artifact_ref",),
    NextActionKind.ASK_USER: ("questions",),
    NextActionKind.FINISH_TURN: ("reply",),
}


def _present(value: Any) -> bool:
    """必填字段存在性：非 None、非空串、非空集合。"""
    if value is None:
        return False
    if isinstance(value, str):
        return bool(value.strip())
    if isinstance(value, (list, tuple, dict)):
        return bool(value)
    return True


def parse_next_action(payload: Any) -> NextAction:
    """把决策引擎的原始输出解析为 NextAction；非法输出显式拒绝。

    拒绝顺序固定（错误码稳定可断言）：非映射载荷 → 未知动作 → 缺必填字段 →
    目标 Agent 白名单外 → 模型校验（引用形状等）。任何失败都抛
    ``InvalidDecisionOutputError``，不静默落到默认路径。
    """
    if not isinstance(payload, dict):
        raise _reject(
            "orchestrator.decision_invalid_payload",
            "decision output is not a structured mapping",
        )
    raw_kind = payload.get("kind")
    try:
        kind = NextActionKind(raw_kind)
    except ValueError:
        raise _reject(
            "orchestrator.decision_unknown_action",
            "decision output carries an unknown action kind",
            "kind",
        ) from None
    for field_name in _REQUIRED_FIELDS[kind]:
        if not _present(payload.get(field_name)):
            raise _reject(
                "orchestrator.decision_missing_field",
                "decision output misses a required field for its action kind",
                field_name,
            )
    if kind is NextActionKind.CALL_AGENT:
        target = payload.get("target_agent")
        if target not in CALLABLE_AGENT_IDS:
            raise _reject(
                "orchestrator.decision_unknown_agent",
                "decision output targets an agent outside the specialist whitelist",
                "target_agent",
            )
    bulk_decisions = payload.get("decisions")
    if bulk_decisions is not None and not bulk_decisions:
        raise _reject(
            "orchestrator.decision_empty_decisions",
            "bulk decisions requires at least one item",
            "decisions",
        )
    if kind is NextActionKind.FINISH_TURN and payload.get("passed") is not None:
        raise _reject(
            "orchestrator.decision_forbidden_field",
            "finish_turn may not carry an evaluation conclusion; passed is set only from a valid Evaluation result",
            "passed",
        )
    try:
        return NextAction.model_validate(payload)
    except ValueError as exc:
        raise _reject(
            "orchestrator.decision_invalid_payload",
            "decision output failed contract validation",
        ) from exc
