"""治理中心与监控。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.core.errors import ConflictError, ForbiddenError, NotFoundError, UnprocessableEntityError
from app.core.ids import short_hash
from app.db import models as m
from app.domain.enums import StateStatus
from app.security.principal import ROLE_ADMIN, ROLE_AUDITOR, ROLE_LEAD, PrincipalContext
from app.services.audit import audit, verify_chain
from app.services.metrics import metrics_summary

router = APIRouter()

MANAGER_ROLES = {ROLE_ADMIN, ROLE_LEAD}


# ---- 标签治理注册表（继承缺口）---------------- #


class TagRegisterIn(BaseModel):
    """标签注册（candidate）——审批激活后才算登记在用。"""

    tag: str = Field(min_length=3, max_length=80)
    label_cn: str = Field(default="", max_length=80)
    definition: str = Field(default="", max_length=2000)
    owner: str = Field(default="", max_length=64)
    ttl_hours: int | None = Field(default=None, ge=1)
    requires_evidence: bool = True
    requires_verification: bool = False


class TagMergeIn(BaseModel):
    """并入目标标签（留痕不删除，原标签退役）。"""

    target_id: str = Field(min_length=1, max_length=64)


class TagRetireIn(BaseModel):
    """退役：在用影响分析，force 才可越过在用引用。"""

    force: bool = False


def _load_tag(session: Session, tag_id: str) -> m.TagDefinition:
    row = session.execute(select(m.TagDefinition).where(m.TagDefinition.id == tag_id)).scalar_one_or_none()
    if row is None:
        raise NotFoundError()
    return row


def _tag_dict(row: m.TagDefinition) -> dict:
    return {
        "id": row.id,
        "tag": row.tag,
        "kind": row.kind,
        "label_cn": row.label_cn,
        "definition": row.definition,
        "owner": row.owner,
        "ttl_hours": row.ttl_hours,
        "requires_evidence": row.requires_evidence,
        "requires_verification": row.requires_verification,
        "status": row.status,
        "merged_into": row.merged_into,
        "version": row.version,
        "approved_by": row.approved_by,
        "created_at": row.created_at.isoformat(),
        "updated_at": row.updated_at.isoformat(),
    }


def _require_tag_manager(principal: PrincipalContext) -> None:
    roles = set(principal.roles)
    if not (roles & MANAGER_ROLES):
        raise ForbiddenError("tag governance requires lead or admin")


@router.get("/api/v2/tags")
def list_tags(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    rows = session.execute(select(m.TagDefinition).order_by(m.TagDefinition.tag)).scalars().all()
    return {"items": [_tag_dict(r) for r in rows]}


@router.post("/api/v2/tags")
def register_tag(
    body: TagRegisterIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """注册标签定义（candidate）；审批激活后才算登记在用。"""
    roles = set(principal.roles)
    if not (roles & {ROLE_ADMIN, ROLE_LEAD, "rm"}):
        raise ForbiddenError("role cannot register tags")
    tag = body.tag.strip()
    if ":" not in tag:
        raise UnprocessableEntityError("tag key must be namespaced (e.g. intent:education_fund)")
    existing = session.execute(select(m.TagDefinition).where(m.TagDefinition.tag == tag)).scalar_one_or_none()
    if existing is not None:
        raise ConflictError("tag already registered", retry_safe=False)
    now = datetime.now(UTC)
    row = m.TagDefinition(
        id=f"tag_{tag.replace(':', '_').replace(' ', '_')}",
        tag=tag,
        kind=tag.split(":", 1)[0],
        label_cn=body.label_cn,
        definition=body.definition,
        owner=body.owner,
        ttl_hours=body.ttl_hours,
        requires_evidence=body.requires_evidence,
        requires_verification=body.requires_verification,
        status="candidate",
        version=1,
        created_at=now,
        updated_at=now,
    )
    session.add(row)
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="tag.register",
        target=row.id,
        reason="candidate",
        context={"tag": tag, "owner": body.owner},
    )
    session.flush()
    return _tag_dict(row)


@router.post("/api/v2/tags/{tag_id}/activate")
def activate_tag(
    tag_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    _require_tag_manager(principal)
    row = _load_tag(session, tag_id)
    if row.status == "retired" and row.merged_into:
        raise ConflictError("merged tag cannot be reactivated; register a new tag instead", retry_safe=False)
    now = datetime.now(UTC)
    row.status = "active"
    row.approved_by = principal.actor_id
    row.version += 1
    row.updated_at = now
    audit(session, at=now, actor=principal.actor_id, action="tag.activate", target=row.id, reason="active")
    session.flush()
    return _tag_dict(row)


@router.post("/api/v2/tags/{tag_id}/retire")
def retire_tag(
    tag_id: str,
    body: TagRetireIn | None = None,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """在用 active State 引用无 force
    拒绝并返回影响面；force 退役后存量 State 保留可读（不静默删除）；
    新事件归约仍可用该键（治理注册表退役不追溯既有事实）。
    """
    _require_tag_manager(principal)
    row = _load_tag(session, tag_id)
    if row.status != "active":
        raise ConflictError(f"tag in state {row.status} cannot retire", retry_safe=False)
    force = bool(body.force) if body is not None else False
    active_states = list(
        session.execute(
            select(m.State).where(m.State.state_key == row.tag, m.State.status == StateStatus.ACTIVE.value).limit(50)
        )
        .scalars()
        .all()
    )
    impact = {
        "active_states": len(active_states),
        "state_keys": [s.state_key for s in active_states[:20]],
        "customers": sorted({s.customer_id for s in active_states})[:20],
    }
    if active_states and not force:
        raise ConflictError(
            f"tag {row.tag} has {len(active_states)} active states; retire requires force=true after impact review",
            retry_safe=False,
        )
    now = datetime.now(UTC)
    row.status = "retired"
    row.version += 1
    row.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="tag.retire",
        target=row.id,
        reason="retired",
        context=impact,
    )
    session.flush()
    return _tag_dict(row)


@router.post("/api/v2/tags/{tag_id}/merge")
def merge_tag(
    tag_id: str,
    body: TagMergeIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """并入：原标签退役并留 merged_into；目标必须是在用标签。"""
    _require_tag_manager(principal)
    row = _load_tag(session, tag_id)
    target = _load_tag(session, body.target_id)
    if target.id == row.id:
        raise UnprocessableEntityError("cannot merge a tag into itself")
    if target.status != "active":
        raise ConflictError(f"merge target in state {target.status} is not active", retry_safe=False)
    if row.status == "retired":
        raise ConflictError(f"tag in state {row.status} cannot merge", retry_safe=False)
    now = datetime.now(UTC)
    row.status = "retired"
    row.merged_into = target.tag
    row.version += 1
    row.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="tag.merge",
        target=row.id,
        reason=f"merged_into:{target.tag}",
        context={"from_tag": row.tag, "to_tag": target.tag},
    )
    session.flush()
    return _tag_dict(row)


@router.get("/api/catalog")
def catalog(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    # 标签目录以治理注册表为真源——
    # 注册表条目 + State 中在用但未注册的 intent 键；unregistered_tags
    # 真实计数，不再硬编码 0。
    # 命中数按当前权限过滤（check_customer_access 先于计数）；
    # 命中数在当前权限内，审计/越册不借目录统计推断客户。
    from app.security.authz import check_customer_access

    registry = {row.tag: row for row in session.execute(select(m.TagDefinition)).scalars().all()}
    scoped_ids: set[str] | None = None
    if not (set(principal.roles) & {ROLE_ADMIN}):
        # 非 admin：按访问范围圈定客户集合，计数只在该集合内
        subjects = session.execute(select(m.Subject).where(m.Subject.subject_type == "PERSON")).scalars().all()
        scoped_ids = set()
        for subj in subjects:
            decision = check_customer_access(
                principal,
                customer_owner=subj.owner,
                customer_org=subj.org,
                view="customer_service",
                purpose=principal.purpose,
            )
            if decision.allow:
                scoped_ids.add(subj.id)
    state_rows = (
        session.execute(
            select(
                m.State.state_key,
                m.State.customer_id,
            ).where(m.State.state_type == "intent", m.State.status == StateStatus.ACTIVE.value)
        )
        .unique()
        .all()
    )
    usage: dict[str, int] = {}
    for key, cust_id in state_rows:
        if scoped_ids is not None and cust_id not in scoped_ids:
            continue
        usage[key] = usage.get(key, 0) + 1
    live_keys = {key for key in usage if key.startswith("intent:")}
    tags = []
    for key in sorted(set(registry) | live_keys):
        row = registry.get(key)
        # 业务说明字段（命名空间/置信含义/计算口径）
        namespace = key.split(":", 1)[0] if ":" in key else ""
        confidence_note = (
            "verified=证据已核验；inferred_valid=推断且窗口内有效；unverified=未核验（不作当前建议依据）"
            if namespace == "intent"
            else "规则引擎归约，按事件窗口聚合"
        )
        calc_note = (
            "由 LLM 意图萃取流水线生成（证据原文 → 意图 State）"
            if namespace == "intent"
            else "由规则引擎按结构化事件归约"
        )
        if row is not None:
            tags.append(
                {
                    # （R14-TAG-CATALOG-ROW-IDENTITY）：注册表行必须带 id——
                    # 页面审批/退役/并入按钮依赖统一治理身份；缺 id 时前端只能显示
                    # "注册"，candidate 无法从页面审批。
                    "id": row.id,
                    "tag": row.tag,
                    "kind": row.kind,
                    "namespace": namespace,
                    "registered": row.status == "active",
                    "pending_review": row.status == "candidate",
                    "status": row.status,
                    "definition": row.definition,
                    "owner": row.owner,
                    "ttl_hours": row.ttl_hours,
                    "version": row.version,
                    "merged_into": row.merged_into,
                    "label_cn": row.label_cn,
                    "customers": usage.get(row.tag, 0),
                    "requires_evidence": row.requires_evidence,
                    "requires_verification": row.requires_verification,
                    "confidence_note": confidence_note,
                    "calc_note": calc_note,
                }
            )
        else:
            tags.append(
                {
                    "tag": key,
                    "kind": "intent",
                    "namespace": namespace,
                    "registered": False,
                    "pending_review": False,
                    "status": "unregistered",
                    "definition": "",
                    "owner": "",
                    "ttl_hours": None,
                    "version": 0,
                    "merged_into": None,
                    "label_cn": "",
                    "customers": usage.get(key, 0),
                    "requires_evidence": True,
                    "requires_verification": False,
                    "confidence_note": confidence_note,
                    "calc_note": calc_note,
                }
            )
    unresolved = session.execute(select(m.RecomputeJob).where(m.RecomputeJob.status == "dead")).scalars().all()
    claims_due = (
        session.execute(select(m.RelationshipClaim).where(m.RelationshipClaim.status == "PENDING_VERIFICATION"))
        .scalars()
        .all()
    )
    disputes = (
        session.execute(select(m.RelationshipClaim).where(m.RelationshipClaim.status == "DISPUTED")).scalars().all()
    )
    return {
        "tags": tags,
        "counts": {
            # 定义分开，不混为一个“积压”
            "unregistered_tags": sum(1 for t in tags if t["status"] == "unregistered"),
            "pending_approval": len([t for t in tags if t["pending_review"]]),
            "claims_pending_verification": len(claims_due),
            "claims_disputed": len(disputes),
            "dead_jobs": len(unresolved),
        },
        # 计数口径说明（命中数在当前权限内）
        "counting_note": (
            "命中数为当前访问权限内 active 意图 State 的客户数（每客户同键只计一次）；"
            "未登记/待审/有效/过期分别按 status 口径统计，不混计。"
        ),
        "note": "标签未登记/待审批/主张超期/违约分别计数",
    }


@router.get("/api/rules")
def list_rules(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    rows = session.execute(select(m.RulePolicy).order_by(m.RulePolicy.policy_id, m.RulePolicy.version)).scalars().all()
    return {
        "items": [
            {
                "id": r.id,
                "policy_id": r.policy_id,
                "version": r.version,
                "name": r.name,
                "kind": r.kind,
                "params": r.params,
                "status": r.status,
                "owner": r.owner,
                "approved_by": r.approved_by,
                "content_hash": r.content_hash,
                "effective_from": r.effective_from.isoformat() if r.effective_from else None,
                "effective_to": r.effective_to.isoformat() if r.effective_to else None,
            }
            for r in rows
        ]
    }


class RuleIn(BaseModel):
    policy_id: str
    name: str = ""
    kind: str = "score_gate"
    params: dict = {}
    version: int | None = None


class RuleRetireIn(BaseModel):
    """规则退役：在用影响面分析，force 才可越过。"""

    force: bool = False


def _rule_dict(row: m.RulePolicy) -> dict:
    return {
        "id": row.id,
        "policy_id": row.policy_id,
        "version": row.version,
        "name": row.name,
        "kind": row.kind,
        "params": row.params,
        "status": row.status,
        "owner": row.owner,
        "approved_by": row.approved_by,
        "content_hash": row.content_hash,
        "effective_from": row.effective_from.isoformat() if row.effective_from else None,
        "effective_to": row.effective_to.isoformat() if row.effective_to else None,
    }


def _load_rule(session: Session, rule_id: str) -> m.RulePolicy:
    row = session.execute(select(m.RulePolicy).where(m.RulePolicy.id == rule_id)).scalar_one_or_none()
    if row is None:
        raise NotFoundError()
    return row


@router.post("/api/rules")
def create_rule(
    body: RuleIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """发布规则版本提案（candidate）——审批激活前不参与归约/资格判定。

    （评审 "规则审批、启停、历史仍是开发已承认
    的规格差距"）：与谓词/标签目录同构的生命周期——RM/lead/admin 可提案
    candidate，lead/admin activate 审批后才 active 生效（select_active_policy
    只取 active），retire 后归约回退到此前仍 active 的版本，历史版本
    list 永远可见（不删除）。旧行为（发布即 active）退役。
    """
    if not (set(principal.roles) & {ROLE_ADMIN, ROLE_LEAD, "rm"}):
        raise ForbiddenError("role cannot propose rules")
    # （R14-RULE-PARAMETER-SCHEMA-GATE）：已知政策按类型化 schema 校验，
    # 非法类型/边界/kind 不一致参数在提案即拒绝——人工批准不能替代参数合法性
    # 校验，拒绝不改变现行政策与业务状态。
    from app.domain.policies import validate_rule_params

    try:
        validate_rule_params(body.kind, body.params or {})
    except ValueError as exc:
        raise UnprocessableEntityError(str(exc)) from exc
    now = datetime.now(UTC)
    version = body.version or (
        (
            session.execute(
                select(m.RulePolicy.version)
                .where(m.RulePolicy.policy_id == body.policy_id)
                .order_by(m.RulePolicy.version.desc())
                .limit(1)
            ).scalar()
            or 0
        )
        + 1
    )
    # 同 policy_id+version 已存在 → 拒绝（唯一约束口径），不静默复写政策内容
    dup = session.execute(
        select(m.RulePolicy.id)
        .where(m.RulePolicy.policy_id == body.policy_id, m.RulePolicy.version == version)
        .limit(1)
    ).scalar_one_or_none()
    if dup is not None:
        raise ConflictError(
            f"policy {body.policy_id} v{version} already published; publish a new version instead",
            retry_safe=False,
        )
    row = m.RulePolicy(
        id=f"pol_{body.policy_id}_v{version}",
        policy_id=body.policy_id,
        version=version,
        name=body.name,
        kind=body.kind,
        params=body.params,
        status="candidate",
        owner=principal.actor_id,
        content_hash=short_hash(f"{body.policy_id}:{version}:{body.params}"),
        created_at=now,
    )
    session.add(row)
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="rule.propose",
        target=row.id,
        reason="candidate",
        context={"policy_id": body.policy_id, "version": version, "kind": body.kind},
    )
    session.flush()
    return {**_rule_dict(row), "note": "candidate：需 lead/admin 审批激活后生效"}


@router.post("/api/rules/{rule_id}/activate")
def activate_rule(
    rule_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """审批激活规则版本（lead/admin）：candidate → active，生效窗口自审批时刻起。

    （R14-RULE-REACTIVATION-WINDOW）：retired 版本重激活时必须清除旧
    effective_to 并重建窗口（effective_from=审批时刻），否则新 effective_from
    晚于残留 effective_to，select_active_policy 按窗口判定永远选不到该版本——
    目录 active 与实际消费相反的假成功。同 policy_id 旧 active 版本在重激活
    时刻关闭窗口（effective_to=now），保证同 kind 不双开消费窗口。
    """
    if not (set(principal.roles) & MANAGER_ROLES):
        raise ForbiddenError("only lead/admin may approve rules")
    row = _load_rule(session, rule_id)
    if row.status not in {"candidate", "retired"}:
        raise ConflictError(f"rule in state {row.status} cannot activate", retry_safe=False)

    # （R15-LEGACY-CANDIDATE-APPROVAL-GATE）：activate 与 create 是
    # 进入 active 的双入口，都必须执行参数校验——前落库的旧候选
    # （如 ttl_days="not-a-number"）没有经过提案校验，若不在此拦截，
    # 激活后正常事件重算会 failed（ValueError），Event 卡 pending。
    # 拒绝不改变候选内容与现行政策；审批前拦截等价于 create 处 422。
    from app.domain.policies import validate_rule_params

    try:
        validate_rule_params(row.kind, row.params or {})
    except ValueError as exc:
        raise ConflictError(
            f"rule {row.id} params invalid, cannot activate (legacy candidate rejected): {exc}",
            retry_safe=False,
        ) from exc

    now = datetime.now(UTC)
    # 重激活：关闭同 policy_id 其他仍 active 版本的窗口（窗口不重叠）
    if row.status == "retired":
        siblings = (
            session.execute(
                select(m.RulePolicy).where(
                    m.RulePolicy.policy_id == row.policy_id,
                    m.RulePolicy.status == "active",
                    m.RulePolicy.id != row.id,
                )
            )
            .scalars()
            .all()
        )
        for sib in siblings:
            sib.status = "retired"
            sib.effective_to = now
        # 清除本版本旧 effective_to：窗口自本次审批时刻重新开启
        row.effective_to = None
    row.status = "active"
    row.approved_by = principal.actor_id
    row.effective_from = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="rule.activate",
        target=row.id,
        reason="active",
        context={"policy_id": row.policy_id, "version": row.version},
    )
    session.flush()
    return _rule_dict(row)


@router.post("/api/rules/{rule_id}/retire")
def retire_rule(
    rule_id: str,
    body: RuleRetireIn | None = None,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """退役规则版本（lead/admin）：设 effective_to 关闭窗口（历史可查）。

    （R14-RULE-RETIRE-EFFECTIVE-FALLBACK）：在用影响面按"当前适用
    政策"判定（select_active_policy 同一口径：status=active 且窗口覆盖 now），
    未来生效/已到期版本不冒充当前回退。退役后消费仍能选出同 kind 当前适用
    版本时不阻塞（previous_active）；无当前可用回退时给出内置默认影响提示，
    force 才可退役——退役后归约走内置默认参数（不崩溃、不静默换值不提示）。
    """
    from app.domain.policies import select_active_policy

    if not (set(principal.roles) & MANAGER_ROLES):
        raise ForbiddenError("only lead/admin may retire rules")
    row = _load_rule(session, rule_id)
    if row.status != "active":
        raise ConflictError(f"rule in state {row.status} cannot retire", retry_safe=False)
    now = datetime.now(UTC)
    # 同 kind 其他版本中"当前实际可消费"（窗口覆盖 now）的版本——与消费者
    # select_active_policy 同一判定，status=active 但未来生效的版本不计入。
    siblings = (
        session.execute(
            select(m.RulePolicy).where(
                m.RulePolicy.kind == row.kind,
                m.RulePolicy.status == "active",
                m.RulePolicy.id != row.id,
            )
        )
        .scalars()
        .all()
    )
    fallback = select_active_policy(list(siblings), now)
    sibling_active = sum(1 for s in siblings if s.status == "active")
    impact = {
        "policy_id": row.policy_id,
        "version": row.version,
        "kind": row.kind,
        "sibling_active_versions": sibling_active,
        "currently_effective_fallback": (
            {"policy_id": fallback.policy_id, "version": fallback.version} if fallback is not None else None
        ),
        "fallback": "previous_active" if fallback is not None else "builtin_defaults",
    }
    if fallback is None and not (body.force if body is not None else False):
        raise ConflictError(
            f"rule {row.policy_id} v{row.version} has no currently effective {row.kind} fallback "
            "(future-window siblings do not count); retire requires force=true "
            "(computation falls back to builtin defaults)",
            retry_safe=False,
        )
    row.status = "retired"
    row.effective_to = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="rule.retire",
        target=row.id,
        reason="retired",
        context=impact,
    )
    session.flush()
    return {**_rule_dict(row), "impact": impact}


@router.get("/api/metrics")
def get_metrics(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal), hours: int = 24
) -> dict:
    return metrics_summary(session, now=datetime.now(UTC), hours=hours)


@router.get("/api/alerts")
def get_alerts(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    rows = session.execute(select(m.Alert).order_by(m.Alert.last_seen_at.desc()).limit(100)).scalars().all()
    return {
        "items": [
            {
                "key": a.key,
                "status": a.status,
                "severity": a.severity,
                "reason": a.reason,
                "count": a.count,
                "opened_at": a.opened_at.isoformat(),
                "resolved_at": a.resolved_at.isoformat() if a.resolved_at else None,
            }
            for a in rows
        ]
    }


@router.get("/api/audit")
def get_audit(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal), limit: int = 100
) -> dict:
    roles = set(principal.roles)
    if not (roles & {ROLE_AUDITOR, ROLE_ADMIN, ROLE_LEAD}):
        raise ForbiddenError("audit requires authorized role")
    rows = session.execute(select(m.AuditLog).order_by(m.AuditLog.id.desc()).limit(min(limit, 500))).scalars().all()
    # lead 不再全量读审计——
    # 行级按 actor 在 owner_scope 内裁剪（与主体目录/行动列表同构的
    # book 范围口径）；auditor/admin 保持全量（审计独立性与治理需要）。
    if ROLE_LEAD in roles and ROLE_ADMIN not in roles:
        scope = set(principal.owner_scope) | {principal.actor_id}
        rows = [r for r in rows if r.actor in scope]
    return {
        "items": [
            {
                "id": r.id,
                "at": r.at.isoformat(),
                "actor": r.actor,
                "action": r.action,
                "target": r.target,
                "reason": r.reason,
                "entry_hash": r.entry_hash,
            }
            for r in rows
        ]
    }


@router.get("/api/audit/verify")
def audit_verify(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    if not (set(principal.roles) & {ROLE_AUDITOR, ROLE_ADMIN}):
        raise ForbiddenError("audit verify requires authorized role")
    return verify_chain(session)


@router.get("/api/v2/domain-events")
def domain_events(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal), limit: int = 50
) -> dict:
    rows = (
        session.execute(select(m.OutboxEvent).order_by(m.OutboxEvent.created_at.desc()).limit(min(limit, 200)))
        .scalars()
        .all()
    )
    return {
        "items": [
            {
                "id": row.id,
                "type": row.event_type,
                "aggregate": f"{row.aggregate_type}:{row.aggregate_id}",
                "status": row.status,
                "created_at": row.created_at.isoformat(),
            }
            for row in rows
        ]
    }


@router.get("/api/v2/events/outbox")
def outbox(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal), status: str | None = None
) -> dict:
    q = select(m.OutboxEvent).order_by(m.OutboxEvent.created_at.desc()).limit(200)
    if status:
        q = q.where(m.OutboxEvent.status == status)
    rows = session.execute(q).scalars().all()
    return {
        "items": [
            {"id": row.id, "event_type": row.event_type, "status": row.status, "attempts": row.attempts}
            for row in rows
        ]
    }


@router.get("/api/identity/merges")
def identity_merges(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    """身份合并历史：逐行校验两端主体当前访问
    权限——合并的两端主体当前都在调用者授权范围内才返回该记录（不因
    合并历史出口泄露其他机构/book 的主体身份与合并事实）。
    """
    from app.security.authz import check_customer_access

    rows = session.execute(select(m.EntityMerge).order_by(m.EntityMerge.created_at.desc()).limit(100)).scalars().all()
    items: list[dict] = []
    pruned = 0
    for r in rows:
        subjects = (
            session.execute(select(m.Subject).where(m.Subject.id.in_([r.from_subject_id, r.to_subject_id])))
            .scalars()
            .all()
        )
        by_id = {s.id: s for s in subjects}
        ends = [by_id.get(r.from_subject_id), by_id.get(r.to_subject_id)]
        allowed = True
        for end in ends:
            if end is None:
                # 端点主体缺失：无法确认归属 → 默认拒绝（缺上下文不放大范围）
                allowed = False
                break
            decision = check_customer_access(
                principal,
                customer_owner=end.owner,
                customer_org=end.org,
                view="customer_service",
                purpose=principal.purpose,
            )
            if not decision.allow:
                allowed = False
                break
        if not allowed:
            pruned += 1
            continue
        items.append(
            {
                "id": r.id,
                "from": r.from_subject_id,
                "to": r.to_subject_id,
                "status": r.status,
                "actor": r.actor,
                "created_at": r.created_at.isoformat(),
            }
        )
    return {"items": items, "pruned_out_of_scope": pruned}


# ---- 保留/清除政策扫描与执行------- #


class RetentionScanIn(BaseModel):
    """到期扫描/执行入口：dry-run 默认，commit 限 lead/admin。"""

    category: str = Field(pattern="^(evidence|audit|memory)$")
    execute: bool = False


@router.get("/api/v2/retention/status")
def retention_status(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    """保留政策当前状态（三类各列：政策/期限/到期计数预览）。"""
    from app.services.retention import RETENTION_CATEGORIES, scan_retention

    out: dict = {}
    for category in sorted(RETENTION_CATEGORIES):
        preview = scan_retention(session, category=category, now=datetime.now(UTC), execute=False, principal=principal)
        out[category] = {
            "status": preview.get("status"),
            "policy": preview.get("policy"),
            "counts": preview.get("counts"),
            "note": preview.get("note"),
        }
    return {
        "categories": out,
        "note": (
            "未配置类别诚实报 not_configured（不默认任何年限、不执行任何清除）；"
            "执行走 POST /api/v2/retention/scan（execute=true 需 lead/admin，留审计留痕）"
        ),
    }


@router.post("/api/v2/retention/scan")
def retention_scan(
    body: RetentionScanIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """到期扫描（dry-run 默认）/执行（execute=true）。

    - dry-run：所有登录角色可预览（只读不落标记）；
    - execute=true：限 lead/admin（审批责任，裁决——不得在未定
      政策下执行清除，也不得擅自删除审批角色）；执行留审计留痕，
      撤权不无痕删除历史（审计行保留，仅证据原文清空）。
    """
    from app.services.retention import scan_retention

    if body.execute and not (set(principal.roles) & MANAGER_ROLES):
        raise ForbiddenError("retention execution requires lead or admin")
    result = scan_retention(
        session, category=body.category, now=datetime.now(UTC), execute=body.execute, principal=principal
    )
    audit(
        session,
        at=datetime.now(UTC),
        actor=principal.actor_id,
        action="retention.scan",
        target=f"retention:{body.category}",
        reason="executed" if body.execute else "dry_run",
        context={"category": body.category, "execute": body.execute, "counts": result.get("counts")},
    )
    session.flush()
    return result


# ---- RFM/生命周期计算入口--------------- #


@router.get("/api/v2/customers/{customer_id}/rfm")
def customer_rfm(
    customer_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    as_of: str | None = None,
    family_scope: str | None = None,
) -> dict:
    """单客户 RFM/生命周期计算（确定性规则，不交模型）。

    - as_of 缺省=当前时刻（UTC）；显式传入走 ISO 解析（可手算复核）；
    - family_scope 传入覆盖政策口径（family 需家庭授权，撤回即退出）；
    - 未配置政策 → not_configured（诚实报，不默认 0/不发布假生命周期）。
    """
    from app.security.authz import check_customer_access
    from app.services.rfm import compute_rfm

    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    if subj is None:
        raise NotFoundError()
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view="customer_service",
        purpose=principal.purpose,
    )
    if not decision.allow:
        raise ForbiddenError("rfm access denied")
    if as_of:
        try:
            at = datetime.fromisoformat(as_of)
        except ValueError as exc:
            raise UnprocessableEntityError("as_of must be ISO 8601") from exc
    else:
        at = datetime.now(UTC)
    if family_scope is not None:
        # 显式非法 family_scope 拒绝（422）——不静默
        # 退回 self（政策口径失效不可探测）也不静默按 family 扩权。
        if family_scope not in {"self", "family"}:
            raise UnprocessableEntityError(f"family_scope must be 'self' or 'family', got: {family_scope}")
    return compute_rfm(session, customer_id=customer_id, as_of=at, family_scope=family_scope, principal=principal)


# ---- 可选链路追踪状态-------------------- #


@router.get("/api/v2/tracing/status")
def tracing_status_api(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """tracing 状态摘要：noop 明示 / local 捕获统计（不出域）。"""
    from app.services.tracing import tracing_status

    return tracing_status()


# ---- 词典元数据与退役影响---------------- #


@router.get("/api/v2/dictionary")
def dictionary_api(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    """固定安全值域词项治理元数据（中文名/ID/版本/Owner/定义/TTL/批准）。

    - 值域由代码强校验，不开放运行时新增（安全用途/动作不任意开放）；
    - 动态可运营词项（标签/谓词/规则）走 DB 治理生命周期，不在本目录；
    - usage=true 附带运行时引用计数（退役影响分析对账口径）。
    """
    from app.services.dictionary import dictionary_metadata, dictionary_usage

    out = dictionary_metadata()
    # usage 取内层计数表（dictionary_usage 返回 {batch, usage, note}
    # 包装；直接整包嵌入会让消费方多套一层才能拿到 subject.subject_type 等键）
    out["usage"] = dictionary_usage(session)["usage"]
    return out
