# -*- coding: utf-8 -*-
"""持久化存储（REQ-0067/0079）：SQLModel + SQLite，显式 schema 版本与迁移记录。"""
from __future__ import annotations

import datetime as dt
import json
import uuid
from typing import Any

from sqlalchemy import event
from sqlmodel import JSON, Column, Field, Session, SQLModel, create_engine, select
from sqlmodel.sql.sqltypes import AutoString

from .config import get_settings

SCHEMA_VERSION = "pba-schema-1"


def utcnow() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc)


def new_id(prefix: str) -> str:
    return f"{prefix}-{uuid.uuid4().hex[:12]}"


# ---------- 认证与权限（REQ-0063/0064） ----------


class User(SQLModel, table=True):
    id: int | None = Field(default=None, primary_key=True)
    username: str = Field(unique=True, index=True)
    password_hash: str
    role: str  # admin/reviewer/expert/publisher
    display_name: str = ""
    active: bool = True
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class ClientAccess(SQLModel, table=True):
    """对象所有权：角色-客户授权（REQ-0063 客户隔离）。"""

    id: int | None = Field(default=None, primary_key=True)
    tenant_id: str = Field(default="demo-tenant", index=True)
    client_id: str = Field(index=True)
    role: str = Field(index=True)  # 授权给哪些角色可见


class AuditEntry(SQLModel, table=True):
    """append-only 审计（REQ-0066）：hash 链使篡改/删除可检测。"""

    id: int | None = Field(default=None, primary_key=True)
    at: str = Field(default_factory=lambda: utcnow().isoformat(), index=True)
    actor: str
    action: str
    entity_type: str
    entity_id: str
    old_ref: str | None = None
    new_ref: str | None = None
    reason: str | None = None
    request_id: str | None = None
    payload_safe: str = Field(default="", sa_column=Column(AutoString))
    prev_hash: str = ""  # 前一条 self_hash（链式）
    self_hash: str = ""  # 本条内容哈希（写入时计算）

    @staticmethod
    def encode_payload(p: dict[str, Any]) -> str:
        return json.dumps(p, ensure_ascii=False, sort_keys=True)


class RevokedToken(SQLModel, table=True):
    """服务端令牌撤销（REQ-0038/0068 G17）：jti 黑名单，登出/停用后旧令牌立即失效。"""

    jti: str = Field(primary_key=True)
    username: str = Field(index=True)
    revoked_at: str = Field(default_factory=lambda: utcnow().isoformat())
    reason: str = ""


class SchemaMigration(SQLModel, table=True):
    """Schema 版本与迁移记录（REQ-0079）。"""

    id: int | None = Field(default=None, primary_key=True)
    version: str = Field(unique=True)
    applied_at: str = Field(default_factory=lambda: utcnow().isoformat())
    success: bool = True
    detail: str = ""


# ---------- 任务/事件（REQ-0067/0071—0074） ----------


class AgentTaskRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    tenant_id: str = Field(default="demo-tenant", index=True)
    client_id: str | None = Field(default=None, index=True)
    scenario: str = "general"  # allocation/alternatives/liquidity/general
    state: str = Field(default="pending", index=True)
    objective: str = ""
    input_hash: str | None = None
    # R05/N01：无客户独立任务按创建者隔离；绑客户的任务按 ClientAccess 对象授权
    created_by: str = Field(default="", index=True)
    idempotency_key: str | None = Field(default=None, index=True)
    # R13 §4（R01/G10）：评测执行格受控绑定——仅受控创建入口（eval ticket）可写；
    # 普通任务 inputs 自报不采信。JSON：{run_id, case_id, case_revision, baseline,
    # run_index, input_hash, binding_hash, ticket_id}
    eval_unit_binding: str = Field(default="", sa_column=Column(AutoString))
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())
    updated_at: str = Field(default_factory=lambda: utcnow().isoformat())
    check_point: str = Field(default="", sa_column=Column(AutoString))  # JSON 快照
    result_ref: str | None = None
    error_code: str | None = None
    error_message: str | None = None
    version_manifest: str = Field(default="", sa_column=Column(AutoString))


class ExecutionTicketRow(SQLModel, table=True):
    """评测执行票（R13 §4 / R01-G10）：执行格身份的一次性受控签发。

    服务端按 Run 冻结快照生成；任务创建时凭票把 unit_binding 写入 AgentTaskRow，
    评分侧逐字段核验。一次性：used_at 非空即作废，不能复用为多格/多次执行。
    """

    ticket_id: str = Field(primary_key=True)
    run_id: str = Field(index=True)
    case_id: str = Field(index=True)
    baseline: str = ""
    run_index: int = 0
    case_revision: int = 1
    input_hash: str = ""  # Run 冻结快照的案例输入 hash
    binding_hash: str = ""  # canonical(tenant, run, case, revision, baseline, index, input_hash)
    ticket_token: str = ""  # hash(binding_hash + nonce)
    issued_by: str = ""
    issued_at: str = Field(default_factory=lambda: utcnow().isoformat())
    used_at: str | None = None  # 一次性：非空=已用
    used_task_id: str | None = None


class HumanInteractionRow(SQLModel, table=True):
    """待答人工交互（FEAT-20261026-46 / R31-HUMAN-WAIT-HANDSHAKE，REQ-0036@r2）。

    需要答复的 interaction 持久化：关联 task/run、问题、待答主体范围、
    版本、状态、截止/失效策略。只有持久化的有效答复或明确取消/失效
    事件能解除 waiting；模型 token/心跳/回放不得解除。

    state: open（待答）→ answered（已答复，答复者+答复+时间留痕）/
    cancelled（等待中取消）/ expired（超期失效，诚实失败不复活）
    version: 幂等/陈旧答复校验基准（答复时必须匹配当前版本）
    """

    interaction_id: str = Field(primary_key=True)
    tenant_id: str = Field(default="demo-tenant", index=True)
    task_id: str = Field(index=True)
    run_id: str = ""
    question: str = ""
    context: str = ""
    options_json: str = "[]"  # 可选处置选项
    state: str = Field(default="open", index=True)
    version: int = 1
    answered_by: str = ""
    answer: str = ""
    answered_at: str | None = None
    expires_at: str | None = None  # 截止（ISO；None=无截止）
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class AgentEventRow(SQLModel, table=True):
    """事件持久化：稳定 ID + 单调序号（REQ-0074）。"""

    event_id: str = Field(primary_key=True)
    task_id: str = Field(index=True)
    seq: int = Field(index=True)
    run_id: str | None = None
    parent_event_id: str | None = None
    agent: str | None = None
    event_type: str = Field(index=True)
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    server_time: str = Field(default_factory=lambda: utcnow().isoformat())
    idempotency_key: str | None = None


# ---------- 业务数据（M1 使用，M0 建表） ----------


class ClientProfileRow(SQLModel, table=True):
    id: str = Field(primary_key=True)  # tenant_id:client_id
    tenant_id: str = Field(index=True)
    client_id: str = Field(index=True)
    display_name: str = ""
    data_mode: str = "mock"
    as_of: str = ""
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    updated_at: str = Field(default_factory=lambda: utcnow().isoformat())


class HoldingRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    tenant_id: str = Field(index=True)
    client_id: str = Field(index=True)
    account_id: str = ""
    asset_id: str = Field(index=True)
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    as_of: str = ""


class CMASetRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    version: str = Field(index=True)
    approved: bool = False
    payload: str = Field(default="{}", sa_column=Column(AutoString))


class AlertRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    tenant_id: str = Field(index=True)
    client_id: str = Field(index=True)
    category: str = ""
    severity: str = ""
    state: str = Field(default="open", index=True)
    data_cutoff: str = ""
    rule_version: str = "1"
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())
    # FEAT-20261028-52 W4（R38/ALERT-ACTION-EVIDENCE-LOSS）：流转证据字段——
    # 分派对象/操作者/时间/行动/验证说明全字段落库（六段状态机 open→closed
    # 的分派与验证证据），读回/审计同源，不再只留在内存/日志。
    assignee: str = Field(default="", sa_column=Column(AutoString))
    assigned_at: str = Field(default="", sa_column=Column(AutoString))
    verification_note: str = Field(default="", sa_column=Column(AutoString))
    verified_at: str = Field(default="", sa_column=Column(AutoString))
    transition_meta: str = Field(default="{}", sa_column=Column(AutoString))
    updated_at: str = Field(default_factory=lambda: utcnow().isoformat())


# ---------- 评测实体（M2 使用，M0 建表） ----------


class EvalCaseRow(SQLModel, table=True):
    case_id: str = Field(primary_key=True)
    case_revision: int = 1
    suite: str = Field(index=True)
    partition: str = Field(default="development", index=True)
    parent_case_id: str | None = None
    truth_status: str = "synthetic_pending_expert"
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class ClosedAccessRow(SQLModel, table=True):
    """闭集分派授权（REQ-0044）：主体被分派后才能读闭集案例 payload/材料/金标。"""

    id: str = Field(primary_key=True)  # grant id
    subject: str = Field(index=True)  # 被分派用户名
    case_id: str = Field(index=True)
    granted_by: str = ""
    granted_at: str = Field(default_factory=lambda: utcnow().isoformat())
    revoked: bool = False
    reason: str = ""


class EvalRunRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    status: str = Field(default="planned", index=True)
    plan_payload: str = Field(default="{}", sa_column=Column(AutoString))
    input_snapshot: str = Field(default="{}", sa_column=Column(AutoString))
    archive: str = Field(default="", sa_column=Column(AutoString))  # 冻结归档（不可被 replace 清空）
    blind_map: str = Field(default="{}", sa_column=Column(AutoString))
    publish_state: str = "draft"
    version_manifest: str = Field(default="{}", sa_column=Column(AutoString))
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())
    updated_at: str = Field(default_factory=lambda: utcnow().isoformat())
    optimistic_version: int = 1


class ExpertReviewRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    pool: str = Field(index=True)  # definition_pool / artifact_pool
    case_id: str | None = Field(default=None, index=True)
    run_id: str | None = Field(default=None, index=True)
    reviewer: str = Field(index=True)
    decision: str = ""  # correct/partial/wrong/insufficient_info/second_review/reject
    blinded: bool = True
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class PilotPairRow(SQLModel, table=True):
    pair_id: str = Field(primary_key=True)
    client_mapping_ref: str = ""
    task_binding: str = Field(default="{}", sa_column=Column(AutoString))
    info_cutoff: str = ""
    collector: str = ""
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    target_run_id: str | None = Field(default=None, index=True)
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class PairRevisionRow(SQLModel, table=True):
    """Pair 修订（REQ-0050）：内容 hash 固定；新修订裁决状态独立，不沿用旧裁决。"""

    id: str = Field(primary_key=True)  # pair_id@r{n}
    pair_id: str = Field(index=True)
    revision: int
    content_hash: str = ""
    content: str = Field(default="{}", sa_column=Column(AutoString))  # PairContent JSON
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class PairAdjudicationRow(SQLModel, table=True):
    """append-only 独立裁决（REQ-0050）：无 update/delete；正反/争议保留。"""

    id: str = Field(primary_key=True)
    pair_id: str = Field(index=True)
    pair_revision: int
    adjudicator: str
    decision: str
    reason: str = Field(default="", sa_column=Column(AutoString))
    role: str = ""
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class ProtocolEventRow(SQLModel, table=True):
    """协议审批/撤销 append-only 事件（REQ-0056）。"""

    id: str = Field(primary_key=True)
    protocol_id: str = Field(index=True)
    revision: int
    event_type: str  # approved / revoked
    actor: str
    at: str = Field(default_factory=lambda: utcnow().isoformat())
    note: str = ""


class ProtocolRow(SQLModel, table=True):
    """复合主键 (protocol_id, revision)：多修订共存（REQ-0056 版本化）。"""

    protocol_id: str = Field(primary_key=True)
    revision: int = Field(primary_key=True)
    canonical_content_hash: str = ""
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    revoked: bool = False
    approved_at: str | None = None
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class AnalysisRow(SQLModel, table=True):
    analysis_id: str = Field(primary_key=True)
    trial_id: str = Field(index=True)
    protocol_id: str = ""
    protocol_revision: int = 0
    policy_ref: str = Field(default="{}", sa_column=Column(AutoString))  # AnalysisPolicyRef 固定绑定
    status: str = Field(default="not_established", index=True)
    report_payload: str = Field(default="{}", sa_column=Column(AutoString))
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class ReportRow(SQLModel, table=True):
    id: str = Field(primary_key=True)
    report_type: str = "demo"  # demo/tech_eval/pilot/formal
    state: str = Field(default="draft", index=True)
    payload: str = Field(default="{}", sa_column=Column(AutoString))
    payload_hash: str = ""  # 冻结时固化（REQ-0060 冻结后不可原地变更）
    revision: int = 1
    # R05/N01：报告的客户绑定（source=business_review 时服务端解析写入）；无绑定=租户级工件
    client_id: str = Field(default="", index=True)
    frozen_at: str | None = None
    published_at: str | None = None
    retracted_at: str | None = None
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())


class BusinessReviewRow(SQLModel, table=True):
    """业务复核（FEAT-20261020-11，R03/F05）：分析结果 → 专家修订 → 冻结材料。

    与 Agent 评测双池分离：本表承载业务专家对具体客户资产/方案的估值与假设复核；
    材料快照（输入+引擎版本+输出）在创建时固化，冻结时计算 material_hash。
    """

    id: str = Field(primary_key=True)
    tenant_id: str = Field(default="demo-tenant", index=True)
    client_id: str = Field(index=True)
    asset_id: str = ""  # 估值复核指向具体资产；SAA 复核留空
    source_type: str = Field(default="valuation", index=True)  # valuation / saa
    title: str = ""
    state: str = Field(default="pending", index=True)  # pending / revised / frozen / rejected
    material: str = Field(default="{}", sa_column=Column(AutoString))  # 输入+引擎版本+输出快照
    material_hash: str = ""  # 冻结时固化
    created_by: str = ""
    expert: str = ""
    revision_payload: str = Field(default="{}", sa_column=Column(AutoString))  # 专家修订：原值/新值/理由/证据
    # FEAT-20261025-37（R26 §4.1）：用途标签——business（缺省）/ business_demo（合成演示）/
    # technical_test（技术冒烟，默认客户工作台口径排除，管理视图显式包含）。
    # 只做展示/查询隔离，不改写材料内容、冻结 hash 或审计。
    purpose_tag: str = Field(default="business", index=True)
    created_at: str = Field(default_factory=lambda: utcnow().isoformat())
    updated_at: str = Field(default_factory=lambda: utcnow().isoformat())


# ---------- 引擎与装配 ----------

_engine = None


def get_engine():
    global _engine
    if _engine is None:
        url = get_settings().database_url
        _engine = create_engine(
            url, echo=False, connect_args={
                "check_same_thread": False} if url.startswith("sqlite") else {})
    return _engine


def init_db(apply_migrations: bool = True) -> dict[str, Any]:
    """建表 + 版本化 Schema 迁移（REQ-0079，G18）。

    create_all 只补缺失表；对已存在的表执行列级迁移（新增缺失列，不删数据）。
    迁移失败记录失败状态并抛错，readiness 由调用方捕获后报 not_ok，不假就绪。
    """
    engine = get_engine()
    SQLModel.metadata.create_all(engine)
    result: dict[str, Any] = {"schema_version": SCHEMA_VERSION, "tables": len(
        SQLModel.metadata.tables), "applied": False, "columns_added": []}
    # 列级迁移：为已存在的表补齐模型定义中缺失的列（仅新增，不删除/不改类型）
    from sqlalchemy import inspect, text

    insp = inspect(engine)
    if apply_migrations:
        with engine.begin() as conn:
            for table_name, table in SQLModel.metadata.tables.items():
                if not insp.has_table(table_name):
                    continue
                existing_cols = {c["name"] for c in insp.get_columns(table_name)}
                for col in table.columns:
                    if col.name in existing_cols:
                        continue
                    col_type = col.type.compile(engine.dialect)
                    conn.execute(text(f'ALTER TABLE {table_name} ADD COLUMN {col.name} {col_type}'))
                    result["columns_added"].append(f"{table_name}.{col.name}")
                    result["applied"] = True
    with Session(engine) as session:
        existing = session.exec(select(SchemaMigration).where(SchemaMigration.version == SCHEMA_VERSION)).first()
        if existing is None:
            detail = "create_all + column migration: " + \
                (", ".join(result["columns_added"]) if result["columns_added"] else "no column changes")
            session.add(SchemaMigration(version=SCHEMA_VERSION, success=True, detail=detail))
            session.commit()
            result["applied"] = True
        else:
            result["applied"] = False
            if not existing.success:
                raise RuntimeError(f"schema 版本 {SCHEMA_VERSION} 上次迁移失败：{existing.detail}")
    # 迁移后验证：所有模型列必须真实存在，否则报错（不假就绪，G18）
    insp = inspect(engine)
    for table_name, table in SQLModel.metadata.tables.items():
        if not insp.has_table(table_name):
            raise RuntimeError(f"迁移后表 {table_name} 缺失")
        existing_cols = {c["name"] for c in insp.get_columns(table_name)}
        missing = [c.name for c in table.columns if c.name not in existing_cols]
        if missing:
            raise RuntimeError(f"迁移后表 {table_name} 缺列：{missing}")
    return result


def db_session() -> Session:
    return Session(get_engine())
