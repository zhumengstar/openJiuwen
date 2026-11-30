"""共享 DTO（SRS ）：OpenAPI/工具 Schema/前端类型通过契约测试比对。"""

from __future__ import annotations

from datetime import datetime
from decimal import Decimal

from pydantic import BaseModel, Field, field_validator


class EvidenceRef(BaseModel):
    evidence_id: str
    quote: str = ""
    span_start: int | None = None
    span_end: int | None = None
    occurred_at: datetime | None = None
    verified: bool = False


class AssertionDTO(BaseModel):
    assertion_id: str
    topic: str
    speaker: str
    subject_ref: str
    predicate: str
    object_ref: str
    polarity: str
    assertion_type: str
    condition_text: str = ""
    condition_resolved: bool = True
    confidence: float | None = None
    evidence_id: str = ""
    evidence_time: datetime | None = None
    # 意图 C 独立时态窗口（业务适用 + 系统获知；None=未知，不伪造）。
    valid_from: datetime | None = None
    valid_to: datetime | None = None
    known_from: datetime | None = None
    known_to: datetime | None = None
    sequence_no: int = 0

    @field_validator("confidence", mode="before")
    @classmethod
    def _confidence_not_bool(cls, v):
        # （SCHEMA-02）：共享 DTO 本身严格——
        # bool 输入不得被 pydantic 静默强转为 1.0/0.0。
        if isinstance(v, bool):
            raise ValueError("confidence must be a number, not boolean")
        return v


class ExtractionResult(BaseModel):
    """合法空结果/未配置/超时/拒答/坏 JSON/截断不混用 []。"""

    run_id: str
    customer_id: str
    event_id: str | None = None
    status: str  # complete | partial | failed
    quality: str  # ok | empty_valid | not_configured | timeout | refused | bad_json | truncated | abstained
    coverage: dict = Field(default_factory=dict)
    input_manifest: list[str] = Field(default_factory=list)
    source_hashes: list[str] = Field(default_factory=list)
    assertions: list[AssertionDTO] = Field(default_factory=list)
    failed_sources: list[str] = Field(default_factory=list)
    unprocessed_sources: list[str] = Field(default_factory=list)
    truncated_sources: list[str] = Field(default_factory=list)
    abstentions: list[dict] = Field(default_factory=list)
    model_version: str = ""
    rule_version: str = ""
    prompt_version: str = ""


class StateDecisionDTO(BaseModel):
    decision_id: str
    decision_type: str
    state_key: str
    reason: str
    basis: dict = Field(default_factory=dict)
    prev_state_id: str | None = None
    new_window_from: datetime | None = None
    new_window_to: datetime | None = None


class StateDTO(BaseModel):
    state_id: str
    state_type: str
    state_key: str
    value: dict = Field(default_factory=dict)
    status: str
    verification: str
    confidence: float | None = None
    evidence_ids: list[str] = Field(default_factory=list)
    valid_from: datetime | None = None
    valid_to: datetime | None = None
    as_of: datetime | None = None
    # 状态提交（计算成功）时间，
    # 与查询视角 as_of 分开暴露，前端不得把查询时点标成“更新于”。
    created_at: datetime | None = None
    display_from: str | None = None
    display_to: str | None = None
    reason: str = ""
    # 后端当前裁决标记——同一 state_key 以最新
    # commit_revision 为权威版本，被遮蔽的历史行（含窗口未结束的旧 active）
    # 为 False。include_history=false 视图恒 True；None=非历史查询不适用
    # （旧消费者兼容）。前端只消费该裁决，不自行按 TTL+status 猜测。
    is_current_effective: bool | None = None
    # 非当前行的确定性成因（与裁决同源计算）——
    # superseded（被同键较新版本遮蔽）/revoked（本行记录撤回遮蔽，常为
    # valid_to 空的自撤回时点起遮蔽）/expired（窗口自然结束）/future（未生效）/
    # corrected（被纠错修正）；None=当前有效行或默认视图不适用。模型与前端
    # 消费该字段，不再仅凭 status+非当前自行拼解释。
    noncurrent_reason: str | None = None


class StateQueryResult(BaseModel):
    """响应含 as_of、policy/derivation 版本、scope、includes_history、pruned 说明。"""

    customer_id: str
    as_of: datetime | None
    policy_version: str
    derivation_version: int
    scope: str
    includes_history: bool = False
    pruned: list[str] = Field(default_factory=list)
    coverage: dict = Field(default_factory=dict)
    states: list[StateDTO] = Field(default_factory=list)
    decisions: list[StateDecisionDTO] = Field(default_factory=list)
    notes: list[str] = Field(default_factory=list)


class ConsentDecisionDTO(BaseModel):
    allow: bool
    decision_state: str
    reason_code: str
    consent_id: str = ""
    consent_version: int | None = None
    window_from: datetime | None = None
    window_to: datetime | None = None
    policy: str = "consent-v1"
    restrictions: list[str] = Field(default_factory=list)


class ContextEnvelope(BaseModel):
    """统一上下文服务输出：授权 State/关系/指标与 coverage。"""

    customer_id: str
    as_of: datetime | None
    principal_actor: str
    purpose: str
    view: str
    states: list[StateDTO] = Field(default_factory=list)
    relations: list[dict] = Field(default_factory=list)
    metrics: dict = Field(default_factory=dict)
    nba: list[dict] = Field(default_factory=list)
    actions: list[dict] = Field(default_factory=list)
    coverage: dict = Field(default_factory=dict)
    pruned: list[str] = Field(default_factory=list)


class ActionQualificationDTO(BaseModel):
    allow: bool
    reason_code: str
    required_missing: list[str] = Field(default_factory=list)
    groups_unsatisfied: list[list[str]] = Field(default_factory=list)
    metric_gate: dict | None = None
    detail: dict = Field(default_factory=dict)


class ActionCreate(BaseModel):
    """公开 API / 工具 Schema / 存储 / 助手消费同名字段。

    action_type 值域与词典目录一致——目录已含 service
    词项，运行值域同口径枚举校验。
    """

    customer_id: str
    action_type: str
    title: str = ""
    owner: str = ""
    priority: str = "medium"
    purpose: str = "customer_service"
    recipient: str = ""
    required: list[str] = Field(default_factory=list)
    alternatives: list[list[str]] = Field(default_factory=list)
    basis: list[dict] = Field(default_factory=list)
    product: str = ""
    target_product: str = ""  # 动作固化的目标产品（不与被评估的 product 混用）
    due_at: datetime | None = None
    sla_hours: int | None = None
    drill: bool = False

    @field_validator("action_type")
    @classmethod
    def _action_type_in_dictionary(cls, v: str) -> str:
        allowed = {
            "marketing",
            "outbound_marketing",
            "product_pitch",
            "care",
            "service",
            "customer_service",
            "referral",
        }
        if v not in allowed:
            raise ValueError(f"action_type must be one of {sorted(allowed)}, got: {v}")
        return v


class ActionAssist(BaseModel):
    action_id: str
    allow: bool
    reason_code: str
    basis_changed: bool = False
    review_required: bool = False
    text: str = ""
    consent: ConsentDecisionDTO | None = None
    qualification: ActionQualificationDTO | None = None


class RunEvent(BaseModel):
    run_id: str
    type: str  # run_started | tool_call | text_delta | run_finished | error | cancelled
    data: dict = Field(default_factory=dict)
    seq: int = 0
    at: datetime | None = None


class Money(BaseModel):
    amount: Decimal | None = None
    currency: str | None = None
    data_date: datetime | None = None
    basis: str = ""
