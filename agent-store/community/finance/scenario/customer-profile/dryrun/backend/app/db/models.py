"""持久化模型（逻辑模型见需求规格书第 5 章）。

金额一律定点 Decimal（Numeric），币种显式；IDs/枚举严格类型；bool 不作整数。
字段 nullable 区分「未知」与 0；空日期不补当前日。
"""

from __future__ import annotations

from datetime import datetime
from decimal import Decimal

from sqlalchemy import (
    JSON,
    Boolean,
    DateTime,
    ForeignKey,
    Integer,
    Numeric,
    String,
    Text,
    UniqueConstraint,
)
from sqlalchemy.orm import Mapped, mapped_column

from app.core.ids import new_id
from app.db.base import Base


def _pk(prefix: str) -> Mapped[str]:
    """外部主键：`<前缀>_<随机串>`，不由数据库自增。"""
    return mapped_column(String(64), primary_key=True, default=lambda: new_id(prefix))


def _at() -> Mapped[datetime]:
    """必填时间列（UTC，服务层显式写入）。"""
    return mapped_column(DateTime)


def _at_opt() -> Mapped[datetime | None]:
    """可空时间列：NULL 表示未知/尚未发生，不补当前时间。"""
    return mapped_column(DateTime, nullable=True)


def _blank(size: int) -> Mapped[str]:
    """短文本列，缺省空串表示未填写。"""
    return mapped_column(String(size), default="")


class Subject(Base):
    """主体：Person/Household/LegalEntity/LegalArrangement/Organization。"""

    __tablename__ = "subjects"

    id: Mapped[str] = _pk("sub")
    subject_type: Mapped[str] = mapped_column(String(32), index=True)
    display_name: Mapped[str] = mapped_column(String(200))
    name_lower: Mapped[str] = mapped_column(String(200), index=True, default="")
    tenant: Mapped[str] = mapped_column(String(64), default="default", index=True)
    org: Mapped[str] = _blank(64)
    owner: Mapped[str] = mapped_column(String(64), default="", index=True)  # 客户归属（RM/book）
    # Person 属性
    gender: Mapped[str | None] = mapped_column(String(16), nullable=True)
    birth_date: Mapped[datetime | None] = _at_opt()
    city: Mapped[str | None] = mapped_column(String(64), nullable=True)
    official_risk_level: Mapped[str | None] = mapped_column(String(16), nullable=True)
    official_tier: Mapped[str | None] = mapped_column(String(16), nullable=True)
    # 金额口径（本人 AUM；与企业权益、家庭汇总分开）
    aum: Mapped[Decimal | None] = mapped_column(Numeric(20, 2), nullable=True)
    aum_currency: Mapped[str | None] = mapped_column(String(8), nullable=True)
    aum_data_date: Mapped[datetime | None] = _at_opt()
    status: Mapped[str] = mapped_column(String(16), default="active")
    version: Mapped[int] = mapped_column(Integer, default=1)
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()
    extra: Mapped[dict] = mapped_column(JSON, default=dict)


class IdentityLink(Base):
    """多渠道身份链接；OneID 仅合并经确认同一主体。"""

    __tablename__ = "identity_links"
    __table_args__ = (UniqueConstraint("tenant", "id_type", "id_value", name="uq_identity"),)

    id: Mapped[str] = _pk("idn")
    subject_id: Mapped[str] = mapped_column(ForeignKey("subjects.id"), index=True)
    id_type: Mapped[str] = mapped_column(String(32))
    id_value: Mapped[str] = mapped_column(String(120))
    source: Mapped[str] = _blank(64)
    confirmed: Mapped[bool] = mapped_column(Boolean, default=False)
    tenant: Mapped[str] = mapped_column(String(64), default="default")
    created_at: Mapped[datetime] = _at()


class EntityMerge(Base):
    """OneID 合并/撤销审计（前后版本、证据）。"""

    __tablename__ = "entity_merges"

    id: Mapped[str] = _pk("mrg")
    tenant: Mapped[str] = mapped_column(String(64), default="default")
    from_subject_id: Mapped[str] = mapped_column(String(64), index=True)
    to_subject_id: Mapped[str] = mapped_column(String(64), index=True)
    status: Mapped[str] = mapped_column(String(16), default="draft")  # draft/approved/executed/reverted
    evidence_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    reason: Mapped[str] = mapped_column(Text, default="")
    # 类型化同人证明声明（id_type/
    # id_value/match_result/verified_by）随合并留痕，审计可复核核验依据。
    identity_match: Mapped[dict] = mapped_column(JSON, default=dict)
    before_snapshot: Mapped[dict] = mapped_column(JSON, default=dict)
    after_snapshot: Mapped[dict] = mapped_column(JSON, default=dict)
    actor: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()
    executed_at: Mapped[datetime | None] = _at_opt()


class Evidence(Base):
    """原始证据与来源不可变身份。"""

    __tablename__ = "evidence"

    id: Mapped[str] = _pk("evd")
    customer_id: Mapped[str | None] = mapped_column(String(64), index=True, nullable=True)
    source_namespace: Mapped[str] = _blank(64)
    source_version: Mapped[int] = mapped_column(Integer, default=1)
    content_hash: Mapped[str] = _blank(64)
    quote_text: Mapped[str] = mapped_column(Text, default="")
    span_start: Mapped[int | None] = mapped_column(Integer, nullable=True)  # Unicode 码点计数
    span_end: Mapped[int | None] = mapped_column(Integer, nullable=True)  # 半开
    occurred_at: Mapped[datetime | None] = _at_opt()
    received_at: Mapped[datetime | None] = _at_opt()
    owner: Mapped[str] = _blank(64)
    purpose: Mapped[str] = _blank(32)
    custodian: Mapped[str] = _blank(120)
    retention_until: Mapped[datetime | None] = _at_opt()
    verified: Mapped[bool] = mapped_column(Boolean, default=False)
    supersedes_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = _at()


class Event(Base):
    """事件/纪要与稳定来源幂等。"""

    __tablename__ = "events"
    __table_args__ = (
        # 幂等作用域冻结为 客户+命名空间+外部键：同键不同客户不是重复
        UniqueConstraint("customer_id", "source_namespace", "source_event_id", name="uq_event_source_key"),
    )

    id: Mapped[str] = _pk("evt")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    source_namespace: Mapped[str] = mapped_column(String(64))
    source_event_id: Mapped[str] = mapped_column(String(160))
    event_type: Mapped[str] = mapped_column(String(48))
    channel: Mapped[str] = _blank(48)
    payload: Mapped[dict] = mapped_column(JSON, default=dict)
    raw_text: Mapped[str] = mapped_column(Text, default="")
    content_hash: Mapped[str] = _blank(64)
    occurred_at: Mapped[datetime | None] = _at_opt()
    received_at: Mapped[datetime] = mapped_column(DateTime)
    is_marketing: Mapped[bool] = mapped_column(Boolean, default=False)  # 服务器判定，不信前端
    evidence_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    recompute_status: Mapped[str] = mapped_column(String(16), default="pending")
    accepted_source_id: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()


class ExtractionRun(Base):
    """抽取质量与覆盖结果。"""

    __tablename__ = "extraction_runs"

    id: Mapped[str] = _pk("ext")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    event_id: Mapped[str | None] = mapped_column(String(64), index=True, nullable=True)
    input_manifest: Mapped[list] = mapped_column(JSON, default=list)
    source_hashes: Mapped[list] = mapped_column(JSON, default=list)
    status: Mapped[str] = mapped_column(String(16), default="complete")
    quality: Mapped[str] = mapped_column(String(24), default="ok")
    coverage: Mapped[dict] = mapped_column(JSON, default=dict)
    failed_sources: Mapped[list] = mapped_column(JSON, default=list)
    unprocessed_sources: Mapped[list] = mapped_column(JSON, default=list)
    truncated_sources: Mapped[list] = mapped_column(JSON, default=list)
    abstentions: Mapped[list] = mapped_column(JSON, default=list)
    model_version: Mapped[str] = _blank(64)
    rule_version: Mapped[str] = _blank(64)
    prompt_version: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()


class Assertion(Base):
    """意图语义候选：类型化 Assertion，不直接写最终标签。"""

    __tablename__ = "assertions"

    id: Mapped[str] = _pk("ast")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    extraction_run_id: Mapped[str | None] = mapped_column(String(64), index=True, nullable=True)
    event_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    evidence_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    topic: Mapped[str] = mapped_column(String(64), index=True, default="")
    speaker: Mapped[str] = mapped_column(String(24), default="customer")  # customer/third_party/assistant
    subject_ref: Mapped[str] = mapped_column(String(64), default="self")
    predicate: Mapped[str] = _blank(48)
    object_ref: Mapped[str] = _blank(120)
    polarity: Mapped[str] = mapped_column(String(16), default="positive")
    assertion_type: Mapped[str] = mapped_column(String(32), default="ASSERT_NEED")
    condition_text: Mapped[str] = mapped_column(Text, default="")
    condition_resolved: Mapped[bool] = mapped_column(Boolean, default=True)
    confidence: Mapped[Decimal | None] = mapped_column(Numeric(5, 4), nullable=True)
    evidence_time: Mapped[datetime | None] = _at_opt()
    # 意图 C 独立时态。
    # valid_from/valid_to=业务适用窗口（客户明示期限；NULL=未知，不伪造）；
    # known_from/known_to=系统获知窗口（缺省=事件 received_at，known_to 未知=NULL）。
    # 旧行 NULL 保留未知语义，不回填历史；C 到期不等于 S 窗口/Consent 到期。
    valid_from: Mapped[datetime | None] = _at_opt()
    valid_to: Mapped[datetime | None] = _at_opt()
    known_from: Mapped[datetime | None] = _at_opt()
    known_to: Mapped[datetime | None] = _at_opt()
    model_version: Mapped[str] = _blank(64)
    rule_version: Mapped[str] = _blank(64)
    prompt_version: Mapped[str] = _blank(64)
    sequence_no: Mapped[int] = mapped_column(Integer, default=0)  # 同纪要内顺序
    created_at: Mapped[datetime] = _at()


class State(Base):
    """状态权威：生命周期 + 独立核验维度。"""

    __tablename__ = "states"

    id: Mapped[str] = _pk("st")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    state_type: Mapped[str] = mapped_column(String(32), index=True)  # intent/relation/score/summary
    state_key: Mapped[str] = mapped_column(String(80), index=True)
    value: Mapped[dict] = mapped_column(JSON, default=dict)
    status: Mapped[str] = mapped_column(String(16), index=True, default="active")
    verification: Mapped[str] = mapped_column(String(20), default="unverified")
    confidence: Mapped[Decimal | None] = mapped_column(Numeric(5, 4), nullable=True)
    evidence_ids: Mapped[list] = mapped_column(JSON, default=list)
    prev_state_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    valid_from: Mapped[datetime] = mapped_column(DateTime)
    valid_to: Mapped[datetime | None] = _at_opt()
    as_of: Mapped[datetime] = mapped_column(DateTime)
    source_version: Mapped[str] = _blank(64)
    rule_version: Mapped[str] = _blank(64)
    derivation_version: Mapped[int] = mapped_column(Integer, default=1)
    commit_revision: Mapped[int] = mapped_column(Integer, default=0)
    reason: Mapped[str] = mapped_column(Text, default="")
    verification_info: Mapped[dict] = mapped_column(JSON, default=dict)
    created_at: Mapped[datetime] = _at()


class StateDecision(Base):
    """可回放 Decision：记录归约依据。"""

    __tablename__ = "state_decisions"

    id: Mapped[str] = _pk("dec")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    state_key: Mapped[str] = mapped_column(String(80), index=True)
    decision_type: Mapped[str] = mapped_column(String(24))
    basis: Mapped[dict] = mapped_column(JSON, default=dict)
    reason: Mapped[str] = mapped_column(Text, default="")
    prev_state_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    prev_version: Mapped[int | None] = mapped_column(Integer, nullable=True)
    new_window_from: Mapped[datetime | None] = _at_opt()
    new_window_to: Mapped[datetime | None] = _at_opt()
    evidence_ids: Mapped[list] = mapped_column(JSON, default=list)
    policy_version: Mapped[str] = _blank(64)
    derivation_version: Mapped[int] = mapped_column(Integer, default=1)
    replay_key: Mapped[str] = mapped_column(String(120), index=True, default="")
    created_at: Mapped[datetime] = _at()


class Watermark(Base):
    """负向水位：撤回/否定留决策水位，阻止更早肯定复活。"""

    __tablename__ = "watermarks"
    __table_args__ = (UniqueConstraint("customer_id", "state_key", name="uq_watermark"),)

    id: Mapped[str] = _pk("wm")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    state_key: Mapped[str] = mapped_column(String(80))
    basis_time: Mapped[datetime] = mapped_column(DateTime)  # 业务证据时间水位
    decision_type: Mapped[str] = mapped_column(String(24))
    updated_at: Mapped[datetime] = _at()


class ProfileProjection(Base):
    """受控投影，不是第二真源。"""

    __tablename__ = "profile_projections"

    id: Mapped[str] = _pk("prj")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    generation: Mapped[int] = mapped_column(Integer, default=1)
    as_of: Mapped[datetime] = mapped_column(DateTime)
    input_revision: Mapped[str] = _blank(120)
    stale: Mapped[bool] = mapped_column(Boolean, default=False)
    quality: Mapped[str] = mapped_column(String(16), default="ok")
    summary: Mapped[dict] = mapped_column(JSON, default=dict)
    state_ids: Mapped[list] = mapped_column(JSON, default=list)
    created_at: Mapped[datetime] = _at()


class RulePolicy(Base):
    """规则中心及版本化政策。"""

    __tablename__ = "rule_policies"
    __table_args__ = (UniqueConstraint("policy_id", "version", name="uq_policy_version"),)

    id: Mapped[str] = _pk("pol")
    policy_id: Mapped[str] = mapped_column(String(80), index=True)
    version: Mapped[int] = mapped_column(Integer, default=1)
    name: Mapped[str] = _blank(120)
    kind: Mapped[str] = _blank(40)
    params: Mapped[dict] = mapped_column(JSON, default=dict)
    effective_from: Mapped[datetime | None] = _at_opt()
    effective_to: Mapped[datetime | None] = _at_opt()
    owner: Mapped[str] = _blank(64)
    status: Mapped[str] = mapped_column(String(24), default="active")
    content_hash: Mapped[str] = _blank(64)
    approved_by: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()


class Predicate(Base):
    """关系目录：方向/逆关系/允许主体/敏感度。"""

    __tablename__ = "predicates"

    id: Mapped[str] = _pk("pred")
    predicate: Mapped[str] = mapped_column(String(64), unique=True)
    label_cn: Mapped[str] = _blank(80)
    direction: Mapped[str] = mapped_column(String(16), default="directed")
    inverse: Mapped[str | None] = mapped_column(String(64), nullable=True)
    allowed_subject_types: Mapped[list] = mapped_column(JSON, default=list)
    allowed_fields: Mapped[list] = mapped_column(JSON, default=list)
    sensitivity: Mapped[str] = mapped_column(String(16), default="low")
    requires_evidence: Mapped[bool] = mapped_column(Boolean, default=True)
    requires_verification: Mapped[bool] = mapped_column(Boolean, default=False)
    version: Mapped[int] = mapped_column(Integer, default=1)
    status: Mapped[str] = mapped_column(String(16), default="active")
    # 目录生命周期治理——注册 Owner/TTL/审批人；
    # candidate→active(approve)→retired，退役做在用 claim 影响分析
    owner: Mapped[str] = _blank(64)
    ttl_hours: Mapped[int | None] = mapped_column(Integer, nullable=True)
    approved_by: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()


class TagDefinition(Base):
    """标签治理注册表（治理继承缺口）。

    标签生命周期 candidate→active→retired；并入记 merged_into 留痕不删除。
    与谓词目录同构：owner/TTL/证据定义/审批人/版本。
    """

    __tablename__ = "tag_definitions"

    id: Mapped[str] = _pk("tag")
    tag: Mapped[str] = mapped_column(String(80), unique=True)  # 如 intent:education_fund
    kind: Mapped[str] = mapped_column(String(24), default="intent")
    label_cn: Mapped[str] = _blank(80)
    definition: Mapped[str] = mapped_column(Text, default="")
    owner: Mapped[str] = _blank(64)
    ttl_hours: Mapped[int | None] = mapped_column(Integer, nullable=True)
    requires_evidence: Mapped[bool] = mapped_column(Boolean, default=True)
    requires_verification: Mapped[bool] = mapped_column(Boolean, default=False)
    status: Mapped[str] = mapped_column(String(16), default="candidate")  # candidate/active/retired
    merged_into: Mapped[str | None] = mapped_column(String(64), nullable=True)
    version: Mapped[int] = mapped_column(Integer, default=1)
    approved_by: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class RelationshipClaim(Base):
    """关系 Claim：治理状态 + 双时态 + 证据。"""

    __tablename__ = "relationship_claims"

    id: Mapped[str] = _pk("clm")
    tenant: Mapped[str] = mapped_column(String(64), default="default")
    subject_id: Mapped[str] = mapped_column(String(64), index=True)
    predicate: Mapped[str] = mapped_column(String(64), index=True)
    object_id: Mapped[str] = mapped_column(String(64), index=True)
    qualifiers: Mapped[dict] = mapped_column(JSON, default=dict)
    information_class: Mapped[str] = mapped_column(String(16), default="fact")
    status: Mapped[str] = mapped_column(String(24), index=True, default="DRAFT")
    evidence_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    submitted_by: Mapped[str] = _blank(64)
    verified_by: Mapped[str] = _blank(64)
    verified_at: Mapped[datetime | None] = _at_opt()
    owner: Mapped[str] = _blank(64)
    share_with: Mapped[list] = mapped_column(JSON, default=list)
    consent_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    sensitivity: Mapped[str] = mapped_column(String(16), default="low")
    # 双时态：业务有效时间 vs 系统获知时间
    valid_from: Mapped[datetime | None] = _at_opt()
    valid_to: Mapped[datetime | None] = _at_opt()
    known_from: Mapped[datetime] = mapped_column(DateTime)
    known_to: Mapped[datetime | None] = _at_opt()
    supersedes_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    detail: Mapped[str] = mapped_column(Text, default="")
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class Consent(Base):
    """带范围的同意决策。"""

    __tablename__ = "consents"

    id: Mapped[str] = _pk("cns")
    subject_id: Mapped[str] = mapped_column(String(64), index=True)
    recipient: Mapped[str] = mapped_column(String(64), index=True, default="")
    purpose: Mapped[str] = mapped_column(String(32), index=True, default="")
    action_scope: Mapped[str] = mapped_column(String(32), default="marketing")  # marketing/care/data_share
    status: Mapped[str] = mapped_column(String(24), default="granted")
    valid_from: Mapped[datetime | None] = _at_opt()
    valid_to: Mapped[datetime | None] = _at_opt()
    granted_at: Mapped[datetime | None] = _at_opt()
    revoked_at: Mapped[datetime | None] = _at_opt()
    source: Mapped[str] = _blank(64)
    version: Mapped[int] = mapped_column(Integer, default=1)
    evidence_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    detail: Mapped[str] = mapped_column(Text, default="")
    created_at: Mapped[datetime] = _at()


class Action(Base):
    """正式行动：资格合同贯穿 HTTP/工具/存储/assist。"""

    __tablename__ = "actions"

    id: Mapped[str] = _pk("act")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    action_type: Mapped[str] = _blank(48)
    title: Mapped[str] = _blank(200)
    owner: Mapped[str] = mapped_column(String(64), index=True, default="")
    status: Mapped[str] = mapped_column(String(16), index=True, default="pending")
    priority: Mapped[str] = mapped_column(String(16), default="medium")
    due_at: Mapped[datetime | None] = _at_opt()
    sla_hours: Mapped[int | None] = mapped_column(Integer, nullable=True)
    purpose: Mapped[str] = mapped_column(String(32), default="customer_service")
    recipient: Mapped[str] = _blank(64)
    # 资格合同（结构化）
    required: Mapped[list] = mapped_column(JSON, default=list)
    alternatives: Mapped[list] = mapped_column(JSON, default=list)
    basis: Mapped[list] = mapped_column(JSON, default=list)  # [{kind,key}]
    product: Mapped[str] = _blank(64)
    target_product: Mapped[str] = _blank(64)
    observed_score: Mapped[Decimal | None] = mapped_column(Numeric(8, 2), nullable=True)
    policy_id: Mapped[str] = _blank(80)
    policy_version: Mapped[int | None] = mapped_column(Integer, nullable=True)
    threshold: Mapped[Decimal | None] = mapped_column(Numeric(8, 2), nullable=True)
    policy_generation: Mapped[int | None] = mapped_column(Integer, nullable=True)
    generation: Mapped[int] = mapped_column(Integer, default=1)
    created_by: Mapped[str] = _blank(64)
    created_from: Mapped[str] = mapped_column(String(32), default="api")
    drill: Mapped[bool] = mapped_column(Boolean, default=False)  # 演练与正式隔离
    revision: Mapped[int] = mapped_column(Integer, default=1)
    review_required: Mapped[bool] = mapped_column(Boolean, default=False)
    basis_changed: Mapped[bool] = mapped_column(Boolean, default=False)
    cancel_reason: Mapped[str] = _blank(120)
    last_assist_at: Mapped[datetime | None] = _at_opt()
    last_assist_text: Mapped[str] = mapped_column(Text, default="")
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class Outcome(Base):
    """结果事实与幂等回流。"""

    __tablename__ = "outcomes"
    __table_args__ = (UniqueConstraint("action_id", "idempotency_key", name="uq_outcome_idem"),)

    id: Mapped[str] = _pk("out")
    action_id: Mapped[str] = mapped_column(String(64), index=True)
    customer_id: Mapped[str] = mapped_column(String(64), index=True, default="")
    source: Mapped[str] = _blank(64)
    idempotency_key: Mapped[str] = _blank(120)
    outcome_type: Mapped[str] = _blank(48)
    occurred_at: Mapped[datetime | None] = _at_opt()
    evidence: Mapped[dict] = mapped_column(JSON, default=dict)
    manual: Mapped[bool] = mapped_column(Boolean, default=False)
    created_at: Mapped[datetime] = _at()


class RecomputeJob(Base):
    """持久重算意图 + Outbox。"""

    __tablename__ = "recompute_jobs"
    __table_args__ = (UniqueConstraint("customer_id", "dedupe_key", name="uq_recompute_dedupe"),)

    id: Mapped[str] = _pk("job")
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    dedupe_key: Mapped[str] = _blank(160)
    kind: Mapped[str] = mapped_column(String(32), default="recompute")  # recompute/boundary
    boundary_kind: Mapped[str] = _blank(32)
    source_event_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    input_revision: Mapped[str] = _blank(160)
    status: Mapped[str] = mapped_column(String(16), index=True, default="pending")
    attempt: Mapped[int] = mapped_column(Integer, default=0)
    next_retry_at: Mapped[datetime | None] = _at_opt()
    lease_owner: Mapped[str] = _blank(64)
    lease_until: Mapped[datetime | None] = _at_opt()
    error: Mapped[str] = mapped_column(Text, default="")
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class OutboxEvent(Base):
    """领域事件 outbox：与权威写同事务发布。"""

    __tablename__ = "outbox_events"

    id: Mapped[str] = _pk("obx")
    aggregate_type: Mapped[str] = _blank(48)
    aggregate_id: Mapped[str] = mapped_column(String(64), index=True, default="")
    event_type: Mapped[str] = _blank(64)
    payload: Mapped[dict] = mapped_column(JSON, default=dict)
    status: Mapped[str] = mapped_column(String(16), index=True, default="pending")
    attempts: Mapped[int] = mapped_column(Integer, default=0)
    created_at: Mapped[datetime] = _at()
    dispatched_at: Mapped[datetime | None] = _at_opt()


class AuditLog(Base):
    """审计完整性：哈希链，actor/context/理由/版本/证据。"""

    __tablename__ = "audit_logs"

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    at: Mapped[datetime] = mapped_column(DateTime, index=True)
    actor: Mapped[str] = _blank(64)
    context: Mapped[dict] = mapped_column(JSON, default=dict)
    action: Mapped[str] = mapped_column(String(64), index=True)
    target: Mapped[str] = _blank(120)
    reason: Mapped[str] = mapped_column(Text, default="")
    version: Mapped[str] = _blank(64)
    evidence_ref: Mapped[str] = _blank(120)
    trace_id: Mapped[str] = _blank(64)
    prev_hash: Mapped[str] = _blank(64)
    entry_hash: Mapped[str] = _blank(64)
    hash_version: Mapped[int] = mapped_column(Integer, default=1)  # v2 含 context


class AIRun(Base):
    """AI/工具运行与 Memory 模式观测。"""

    __tablename__ = "ai_runs"

    id: Mapped[str] = _pk("run")
    run_id: Mapped[str] = mapped_column(String(64), index=True, default="")
    actor: Mapped[str] = _blank(64)
    customer_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    model: Mapped[str] = _blank(80)
    prompt_version: Mapped[str] = _blank(64)
    tools: Mapped[list] = mapped_column(JSON, default=list)
    tool_trace: Mapped[list] = mapped_column(JSON, default=list)  # 工具调用轨迹（可核）
    status: Mapped[str] = mapped_column(String(24), default="running")
    memory_mode: Mapped[str] = mapped_column(String(16), default="shadow")
    # 失败类型化七类——success/
    # rule_fallback/auth_denied_before/auth_denied_after/provider_error/
    # pipeline_error/cancelled；旧数据空串保守按 provider_error 计入健康分母
    error_category: Mapped[str] = _blank(32)
    started_at: Mapped[datetime] = mapped_column(DateTime)
    finished_at: Mapped[datetime | None] = _at_opt()
    duration_ms: Mapped[int | None] = mapped_column(Integer, nullable=True)
    error_summary: Mapped[str] = _blank(240)
    # 最小结果文本持久化——
    # A2A 冷路径（registry 丢失/进程重启）GetTask 回读真实答案，
    # 不再生成新 artifactId + 空字符串的伪结果
    result_text: Mapped[str] = mapped_column(Text, default="")


class MemoryRef(Base):
    """记忆引用审计（非权威旁路）。"""

    __tablename__ = "memory_refs"

    id: Mapped[str] = _pk("mref")
    scope: Mapped[dict] = mapped_column(JSON, default=dict)
    unit_id: Mapped[str] = _blank(80)
    customer_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    purpose: Mapped[str] = _blank(32)
    recipient: Mapped[str] = _blank(64)
    state_version_ref: Mapped[str] = _blank(120)
    mode: Mapped[str] = mapped_column(String(16), default="shadow")
    retention_until: Mapped[datetime | None] = _at_opt()
    created_at: Mapped[datetime] = _at()


class MetricCounter(Base):
    """指标计数（分桶），样本量/窗口/起点。"""

    __tablename__ = "metric_counters"
    __table_args__ = (UniqueConstraint("bucket", "name", name="uq_metric_bucket_name"),)

    id: Mapped[str] = _pk("met")
    bucket: Mapped[str] = mapped_column(String(32), default="")  # 时间桶 ISO 天
    name: Mapped[str] = mapped_column(String(64))
    value: Mapped[int] = mapped_column(Integer, default=0)
    window_start: Mapped[datetime | None] = _at_opt()
    updated_at: Mapped[datetime] = _at()


class Alert(Base):
    """告警：open/resolved/复发。"""

    __tablename__ = "alerts"

    id: Mapped[str] = _pk("alr")
    key: Mapped[str] = mapped_column(String(120), index=True)
    status: Mapped[str] = mapped_column(String(16), default="open")  # open/resolved
    severity: Mapped[str] = mapped_column(String(16), default="warning")
    reason: Mapped[str] = mapped_column(Text, default="")
    count: Mapped[int] = mapped_column(Integer, default=1)
    opened_at: Mapped[datetime] = mapped_column(DateTime)
    resolved_at: Mapped[datetime | None] = _at_opt()
    last_seen_at: Mapped[datetime] = mapped_column(DateTime)


class ChannelMessage(Base):
    """渠道触达消息。

    状态机 draft→prepared→confirmed→queued→sent/failed/cancelled；
    preview 只生成草稿，UI 不能"生成即发送"。短时确认凭证绑定
    actor/purpose/recipient/action/channel/template_version/input_revision/
    expires_at，执行端再验证。适配器仅模拟，回执显式 synthetic 标记。
    """

    __tablename__ = "channel_messages"
    __table_args__ = (UniqueConstraint("action_id", "channel", "template_version", "send_key", name="uq_channel_send"),)

    id: Mapped[str] = _pk("chm")
    action_id: Mapped[str] = mapped_column(String(64), index=True)
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    channel: Mapped[str] = mapped_column(String(16), default="sms")  # sms/app_push
    template_id: Mapped[str] = _blank(64)
    template_version: Mapped[int] = mapped_column(Integer, default=1)
    content: Mapped[str] = mapped_column(Text, default="")
    status: Mapped[str] = mapped_column(String(16), index=True, default="draft")
    # draft→prepared→confirmed→queued→sent/failed/cancelled
    purpose: Mapped[str] = mapped_column(String(32), default="customer_service")
    recipient: Mapped[str] = _blank(64)
    # 短时确认凭证（执行端再验证，绑定要素变化即失效）
    confirm_token: Mapped[str] = mapped_column(String(120), default="", index=True)
    confirm_expires_at: Mapped[datetime | None] = _at_opt()
    confirmed_by: Mapped[str] = _blank(64)
    confirmed_at: Mapped[datetime | None] = _at_opt()
    # 绑定要素快照（prepare 时固化，execute 时比对）
    bound_actor: Mapped[str] = _blank(64)
    bound_purpose: Mapped[str] = _blank(32)
    bound_recipient: Mapped[str] = _blank(64)
    bound_input_revision: Mapped[str] = _blank(160)
    # prepare 检查结果（客户/用途/同意/action_scope/频控/适当性/状态有效期）
    precheck: Mapped[dict] = mapped_column(JSON, default=dict)
    # 模拟回执（synthetic 显式标记；无真实外部渠道）
    receipt: Mapped[dict] = mapped_column(JSON, default=dict)
    send_key: Mapped[str] = mapped_column(String(120), default="")  # 幂等键（outbox 去重）
    error_reason: Mapped[str] = _blank(240)
    created_by: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class ProfessionalParty(Base):
    """专业协作方治理。

    party_id/profession/qualification_refs/admission_status/admission_valid_to/
    conflict_status/case_scope/purpose/reviewer/revision；状态迁移受限。
    """

    __tablename__ = "professional_parties"

    id: Mapped[str] = _pk("pp")
    party_id: Mapped[str] = mapped_column(String(80), unique=True)
    name: Mapped[str] = _blank(200)
    profession: Mapped[str] = mapped_column(String(64), default="")  # lawyer/tax_advisor/insurance...
    qualification_refs: Mapped[list] = mapped_column(JSON, default=list)  # [{ref,valid_to}]
    admission_status: Mapped[str] = mapped_column(String(24), default="pending")  # pending/admitted/suspended/expired
    admission_valid_to: Mapped[datetime | None] = _at_opt()
    conflict_status: Mapped[str] = mapped_column(String(24), default="none")  # none/pending_review/conflicted
    case_scope: Mapped[str] = mapped_column(String(120), default="")  # 限定案件范围
    purpose: Mapped[str] = mapped_column(String(32), default="customer_service")
    reviewer: Mapped[str] = _blank(64)
    revision: Mapped[int] = mapped_column(Integer, default=1)
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class ReferralPack(Base):
    """转介包（受控披露工件；MVP 仅准备/预览不自动发专家）。

    准入/资质/用途/案件/同意满足、冲突按政策处理才可准备；
    输出最小必要字段+可验证引用/水印/到期。
    """

    __tablename__ = "referral_packs"

    id: Mapped[str] = _pk("rpk")
    party_id: Mapped[str] = mapped_column(String(80), index=True)
    customer_id: Mapped[str] = mapped_column(String(64), index=True)
    case_ref: Mapped[str] = _blank(120)
    purpose: Mapped[str] = mapped_column(String(32), default="customer_service")
    status: Mapped[str] = mapped_column(String(16), default="prepared")  # prepared/exported/cancelled
    # 最小必要字段快照（准备时刻）
    pack_content: Mapped[dict] = mapped_column(JSON, default=dict)
    # 逐项检查结果（准入/资质/用途/案件/同意/冲突）
    checks: Mapped[dict] = mapped_column(JSON, default=dict)
    watermark: Mapped[str] = _blank(120)
    expires_at: Mapped[datetime | None] = _at_opt()
    missing_items: Mapped[list] = mapped_column(JSON, default=list)  # 证据缺项逐项可见
    created_by: Mapped[str] = _blank(64)
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()


class DemoAccount(Base):
    """演示登录账号（合成身份，非真实员工）。

    身份、角色、机构与可见归属范围持久化在数据库，认证与账号列表从本表
    读取；演示数据文件只作首次播种来源，运行期代码不持有账号字面量。
    """

    __tablename__ = "demo_accounts"

    username: Mapped[str] = mapped_column(String(64), primary_key=True)
    roles: Mapped[list] = mapped_column(JSON, default=list)
    org: Mapped[str] = _blank(64)
    owner_scope: Mapped[list] = mapped_column(JSON, default=list)
    display: Mapped[str] = _blank(200)
    status: Mapped[str] = mapped_column(String(16), default="active", index=True)
    created_at: Mapped[datetime] = _at()
    updated_at: Mapped[datetime] = _at()
