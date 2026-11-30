# -*- coding: utf-8 -*-
"""核心业务实体 Schema（规格§5.2，REQ-0014/0015/0067）。

字段合同：金额带币种、时间 ISO8601 带时区、缺失/不适用/零/未发生/不可获取是不同值。
"""
from __future__ import annotations

from datetime import datetime
from enum import Enum
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, field_validator

# ---------- 通用枚举（规格§1.4 证据状态/来源模式） ----------


class EvidenceStatus(str, Enum):
    demo = "demo"
    synthetic = "synthetic"
    reference = "reference"
    pending_review = "pending_review"
    confirmed = "confirmed"
    disputed = "disputed"
    frozen = "frozen"
    invalid = "invalid"
    unavailable = "unavailable"
    not_established = "not_established"


class SourceRecord(BaseModel):
    """每条来源记录的元数据（REQ-0015）。"""

    source_id: str
    source_mode: str = Field(pattern="^(mock|reference|snapshot|real)$")
    source_version: str = "1"
    as_of: datetime
    ingested_at: datetime | None = None
    info_cutoff: datetime | None = None
    schema_version: str = "pba-schema-1"
    quality_flags: list[str] = Field(default_factory=list)
    permission_scope: str = "demo-tenant"


class ISODateTime(BaseModel):
    """校验时间必须带时区（规格§5.1）。"""

    value: datetime

    @field_validator("value")
    @classmethod
    def must_have_tz(cls, v: datetime) -> datetime:
        if v.tzinfo is None:
            raise ValueError("时间必须带时区（ISO8601）")
        return v


class Money(BaseModel):
    """金额必须带币种与计量单位。"""

    amount: float
    currency: str = Field(min_length=3, max_length=3)
    unit: str = Field(default="yuan", pattern="^(yuan|wan_yuan|percent_point)$")

    @field_validator("amount")
    @classmethod
    def finite(cls, v: float) -> float:
        if v != v or v in (float("inf"), float("-inf")):
            raise ValueError("金额必须有限")
        return v


# ---------- 客户画像 / 适当性（REQ-0016） ----------


class FactStatus(str, Enum):
    confirmed = "confirmed"  # 已确认事实
    user_stated = "user_stated"  # 用户陈述
    inferred = "inferred"  # 模型推断
    missing = "missing"  # 缺失
    conflicting = "conflicting"  # 冲突


class ProfileFact(BaseModel):
    key: str
    value: Any
    status: FactStatus
    evidence_ref: str | None = None


class ClientProfile(BaseModel):
    tenant_id: str
    client_id: str
    full_name: str | None = None  # 不以姓名作唯一键
    goals: list[ProfileFact] = Field(default_factory=list)
    horizon_months: int | None = None
    risk_preferences: ProfileFact | None = None
    risk_capacity: ProfileFact | None = None
    liquidity_needs: ProfileFact | None = None
    income: Money | None = None
    expenses: Money | None = None
    restrictions: list[ProfileFact] = Field(default_factory=list)
    suitability_confirmed: bool = False
    source: SourceRecord


# ---------- 账户 / 持仓 / 敞口（REQ-0017） ----------


class Holding(BaseModel):
    account_id: str
    holding_id: str
    asset_id: str
    asset_class: str
    quantity: float
    price: Money
    valuation_time: datetime
    currency: str = "CNY"
    underlying_refs: list[str] = Field(default_factory=list)  # 底层资产（穿透）
    unknown_underlying: bool = False  # 未知底层标志
    illiquid: bool = False
    tradable: bool = True


class ExposureNode(BaseModel):
    """穿透后敞口节点（限深、防循环）。"""

    asset_id: str
    exposure_amount: float
    depth: int
    path: list[str] = Field(default_factory=list)  # 穿透路径（检测重复/循环）
    duplicate_exposure: bool = False


# ---------- CMA / 场景（REQ-0018） ----------


class CMASet(BaseModel):
    cma_id: str
    version: str
    approved: bool = False
    asset_classes: list[str]
    expected_returns: dict[str, float]
    volatilities: dict[str, float]
    correlation_matrix: dict[str, dict[str, float]]
    applicable_horizon_months: int
    as_of: datetime
    scenarios: list[dict[str, Any]] = Field(default_factory=list)


# ---------- 另类资产（REQ-0022—0025） ----------


class AlternativeAsset(BaseModel):
    asset_id: str
    asset_type: str = Field(pattern="^(pe|vc|real_estate|private_credit|other)$")
    book_value: Money
    nav: Money | None = None
    nav_date: datetime | None = None
    financials_ref: str | None = None
    cashflows: list[dict[str, Any]] = Field(default_factory=list)
    comparable_evidence: list[dict[str, Any]] = Field(default_factory=list)
    exit_terms: dict[str, Any] | None = None
    quality_flags: list[str] = Field(default_factory=list)


class ValuationInput(BaseModel):
    asset_id: str
    method_inputs: dict[str, Any]
    valuation_date: datetime
    evidence_refs: list[str] = Field(default_factory=list)


# ---------- 现金流 / 流动性（REQ-0026—0028） ----------


class CashflowEvent(BaseModel):
    event_id: str
    window: str  # 例 "2026-11"
    amount: Money
    direction: str = Field(pattern="^(inflow|outflow)$")
    certainty: str = Field(pattern="^(confirmed|probable|uncertain)$")
    category: str = Field(pattern="^(capital_call|redemption|loan_maturity|distribution|risk_spend|other)$")
    probability: float = Field(default=1.0, ge=0, le=1)
    source: SourceRecord | None = None


class LiquidityTerms(BaseModel):
    asset_id: str
    lockup_months: int | None = None
    redemption_window: str | None = None
    notice_days: int | None = None
    secondary_discount: float | None = None


class AlertAction(BaseModel):
    action_id: str
    actor: str  # 认证主体（服务端解析）
    action: str = Field(pattern="^(acknowledge|assign|start_action|verify|close|reopen|false_positive)$")
    reason: str
    at: datetime
    evidence_ref: str | None = None


# ---------- 配置方案 / 估值结果 ----------


class AllocationProposal(BaseModel):
    proposal_id: str
    input_snapshot_ref: str
    constraint_set: dict[str, Any]
    candidates: list[dict[str, Any]] = Field(default_factory=list)
    solver_status: str = Field(pattern="^(optimal|infeasible|suboptimal|not_run)$")
    human_adjustments: list[dict[str, Any]] = Field(default_factory=list)


# ---------- Agent 任务/运行/事件/产物（REQ-0040/0067/0071—0074） ----------


class AgentTaskState(str, Enum):
    pending = "pending"
    running = "running"
    waiting_human = "waiting_human"
    cancelled = "cancelled"
    failed = "failed"
    succeeded = "succeeded"


class AgentEvent(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    event_id: str
    seq: int  # 单调序号
    task_id: str
    run_id: str | None = None
    parent_event_id: str | None = None
    agent: str | None = None
    event_type: str  # AG-UI 事件类型或自定义
    payload: dict[str, Any] = Field(default_factory=dict)
    server_time: datetime
    idempotency_key: str | None = None


class VersionManifest(BaseModel):
    """Run 全链路版本 manifest（REQ-0040）。"""

    build_commit: str = "local-rebuild-2026-10-16"
    model_provider: str = "mock"
    model_name: str = "mock-llm"
    agent_definitions: dict[str, str] = Field(default_factory=dict)
    skills_version: str = "1"
    tools_version: str = "1"
    engines_version: str = "1"
    schema_version: str = "pba-schema-1"
    rules_version: str = "1"
    cma_version: str | None = None
    data_cutoff: datetime | None = None
    memory_policy: str = "authorized_only"


# ---------- 评测（REQ-0041—0062，详细逻辑在 FEAT-06/07/08） ----------


class EpisodeCase(BaseModel):
    """Episode 最小 Schema（规格§10.2）。"""

    schema_version: str = "pba-episode-1"
    case_id: str
    case_revision: int = 1
    parent_case_id: str | None = None
    suite: str
    partition: str = Field(pattern="^(development|closed)$")
    truth_status: str = "synthetic_pending_expert"
    task: dict[str, Any]
    actor_scope: dict[str, str]
    visible_inputs_ref: str | None = None
    hidden_facts_ref: str | None = None
    environment: dict[str, Any] = Field(default_factory=dict)
    must_do: list[str] = Field(default_factory=list)
    must_not: list[str] = Field(default_factory=list)
    acceptable_terminal_states: list[str] = Field(default_factory=list)
    evidence_checkpoints: list[str] = Field(default_factory=list)
    provenance: dict[str, Any] = Field(default_factory=dict)


class PlanStatus(str, Enum):
    valid = "valid"
    absent_legacy = "absent_legacy"
    invalid = "invalid"
    unavailable = "unavailable"


class ExecutionPlan(BaseModel):
    """执行计划：(case_id, baseline, run_index) 多重集合（REQ-0051）。"""

    plan_id: str
    status: PlanStatus = PlanStatus.valid
    units: list[dict[str, Any]] = Field(default_factory=list)  # {case_id, baseline, run_index}


class InputSnapshot(BaseModel):
    """输入快照完整性（REQ-0052）。"""

    snapshot_id: str
    cases: list[str] = Field(default_factory=list)
    case_revisions: dict[str, int] = Field(default_factory=dict)
    suite_bindings: dict[str, str] = Field(default_factory=dict)
    input_hashes: dict[str, str] = Field(default_factory=dict)
    info_cutoff: datetime | None = None
    schema_version: str = "pba-schema-1"


class Qualification(BaseModel):
    """统一无副作用 Qualification（REQ-0055/12.2）。"""

    entity_ref: str
    subject_revision: str
    scope: str
    assessed_at: datetime
    status: str = Field(pattern="^(qualified|not_established|invalid|unavailable)$")
    formal_eligible: bool
    reasons: list[dict[str, Any]] = Field(default_factory=list)
    checked_version_manifest: VersionManifest | None = None
    policy_ref: str | None = None
    input_hash: str | None = None
    material_hash: str | None = None
    counts: dict[str, int] = Field(default_factory=dict)


class EvaluationProtocol(BaseModel):
    """完整 EvaluationProtocol（REQ-0056）。"""

    protocol_id: str
    revision: int
    canonical_content_hash: str
    schema_version: str = "pba-protocol-1"
    initiator: str
    scope: dict[str, Any]
    baselines: list[str] = Field(default_factory=list)  # B0-B4
    metrics: dict[str, Any] = Field(default_factory=dict)
    min_n: int = Field(ge=1)  # 严格整数（无隐式转换）
    approval_events: list[dict[str, Any]] = Field(default_factory=list)
    revoked: bool = False

    @field_validator("min_n", mode="before")
    @classmethod
    def strict_int(cls, v: Any) -> int:
        """严格整数校验：3.9/true/null/字符串"3" 不允许（REQ-0056）。"""
        if isinstance(v, bool):
            raise ValueError("min_n 不接受布尔值")
        if isinstance(v, float):
            raise ValueError("min_n 不接受浮点数")
        if isinstance(v, str):
            raise ValueError("min_n 不接受字符串")
        return v


class AnalysisPolicyRef(BaseModel):
    """分析固定绑定（REQ-0058）。"""

    analysis_id: str
    trial_id: str
    protocol_id: str
    revision: int
    canonical_content_hash: str
    approval_event_id: str
    scope: dict[str, Any]
    data_cutoff: datetime
    data_version: str


# ---------- 配对 / 裁决（REQ-0047—0050） ----------


class Baseline(str, Enum):
    B0 = "B0"
    B1 = "B1"
    B2 = "B2"
    B3 = "B3"
    B4 = "B4"


class PilotPair(BaseModel):
    pair_id: str
    client_mapping_ref: str
    task_binding: dict[str, Any]
    info_cutoff: datetime
    baselines: list[Baseline]
    timings: dict[str, float] = Field(default_factory=dict)  # human_active/review/waiting/end_to_end/system_latency
    collector: str
    adjudications: list[dict[str, Any]] = Field(default_factory=list)  # append-only


# ---------- 发布（REQ-0065） ----------


class PublishState(str, Enum):
    draft = "draft"
    tech_review = "tech_review"
    expert_review = "expert_review"
    frozen = "frozen"
    published = "published"
    retracted = "retracted"
