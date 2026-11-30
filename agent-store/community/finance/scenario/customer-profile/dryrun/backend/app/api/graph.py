"""图谱、关系、证据、Consent、主体与身份合并。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.core.errors import UnprocessableEntityError
from app.db import models as m
from app.domain.enums import ConsentStatus
from app.security.authz import check_customer_access
from app.security.consent import evaluate_consent
from app.security.principal import ROLE_AUDITOR, PrincipalContext
from app.services.audit import audit
from app.services.relations import (
    approve_predicate,
    assign_claim,
    claim_queue_stats,
    claim_readiness,
    create_claim,
    dispute_claim,
    graph_view,
    register_predicate,
    require_subject_write_access,
    retire_predicate,
    retract_claim,
    sla_scan_claims,
    submit_claim,
    supersede_claim,
    verify_claim,
    wealth_metrics,
)

router = APIRouter()


class SubjectIn(BaseModel):
    # subject_type 受控值域——
    # 受控值外的字符串（如 UNKNOWN_CONTROL_TYPE）422 拒绝，不落库。
    # 扩展 ACCOUNT/ASSET/CONTRACT/CONTACT_POINT 四类对象主体
    # （连接到人/组织角色，不参与 OneID 合并——合并入口 person 类才允许）。
    subject_type: str = Field(
        pattern="^(PERSON|HOUSEHOLD|LEGAL_ENTITY|LEGAL_ARRANGEMENT|ORGANIZATION|ACCOUNT|ASSET|CONTRACT|CONTACT_POINT)$"
    )
    display_name: str = Field(min_length=1)
    owner: str = ""
    org: str = "branch_hd"
    tenant: str = "default"


@router.post("/api/v2/subjects")
def create_subject(
    body: SubjectIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    now = datetime.now(UTC)
    # 主体新增入口四角色门卫——
    # 1. 审计角色不写经营主体（只读审计视图）；
    # 2. owner/org/tenant 从可信 Principal 上下文校验，不接受 body 越范围
    #    归属提交（rm 不能提交 other_tenant/other_org/rm_demo_2 归属主体）；
    # 3. RM 仅能以本人 owner 归属创建（body.owner 空缺时默认本人）；
    #    lead/admin 须在 owner_scope/同机构内。合法本人/团队管理正例保留。
    from app.core.errors import ForbiddenError
    from app.core.ids import new_id

    roles = set(principal.roles)
    if "auditor" in roles and not (roles & {"rm", "lead", "admin"}):
        raise ForbiddenError("auditor cannot create business subjects")

    owner = body.owner.strip() or principal.actor_id
    if "rm" in roles and "lead" not in roles and "admin" not in roles:
        if owner != principal.actor_id:
            raise ForbiddenError("rm can only create subjects owned by self")
    if "lead" in roles and "admin" not in roles:
        if owner not in principal.owner_scope and owner != principal.actor_id:
            raise ForbiddenError("lead owner outside owner_scope")
    # 归属机构/租户必须与可信上下文一致（admin 治理动作除外，仍不跨租户）
    if body.tenant != principal.tenant:
        raise ForbiddenError("subject tenant must match principal tenant")
    if "admin" not in roles and body.org != principal.org:
        raise ForbiddenError("subject org must match principal org")

    subj = m.Subject(
        id=new_id("sub"),
        subject_type=body.subject_type,
        display_name=body.display_name,
        name_lower=body.display_name.lower(),
        tenant=body.tenant,
        org=body.org,
        owner=owner,
        status="active",
        version=1,
        created_at=now,
        updated_at=now,
    )
    session.add(subj)
    audit(session, at=now, actor=principal.actor_id, action="subject.create", target=subj.id)
    session.flush()
    # 写端点在响应前显式提交——FastAPI yield 依赖的
    # teardown commit 在响应发送之后执行，仅 flush 的 200 响应会让紧随的
    # 下一个请求读不到行（瞬时 422 后行又存在的观察，已定位根因）。
    session.commit()
    return {"id": subj.id, "display_name": subj.display_name, "subject_type": subj.subject_type}


@router.get("/api/v2/subjects")
def list_subjects(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    # 主体目录按 book 范围过滤——RM 只见本人归属主体，
    # lead 按团队范围，审计走 audit 视图（admin 可全量）。不能 22 主体全量下放。
    roles = set(principal.roles)
    q = select(m.Subject).limit(300)
    if "auditor" in roles and not (roles & {"rm", "lead", "admin"}):
        q = q.where(m.Subject.org == principal.org)  # 审计：本机构内可核目录元数据
    elif "lead" in roles or "admin" in roles:
        if principal.owner_scope:
            q = q.where(m.Subject.owner.in_(list(principal.owner_scope)) | (m.Subject.org == principal.org))
    elif "rm" in roles:
        q = q.where(m.Subject.owner.in_(list(principal.owner_scope)))
    rows = session.execute(q).scalars().all()
    return {"items": [{"id": s.id, "type": s.subject_type, "name": s.display_name, "owner": s.owner} for s in rows]}


@router.get("/api/v2/predicates")
def predicates(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    rows = session.execute(select(m.Predicate)).scalars().all()
    return {
        "items": [
            {
                "id": p.id,
                "predicate": p.predicate,
                "label_cn": p.label_cn,
                "direction": p.direction,
                "inverse": p.inverse,
                "allowed_subject_types": p.allowed_subject_types,
                "allowed_fields": p.allowed_fields,
                "sensitivity": p.sensitivity,
                "requires_evidence": p.requires_evidence,
                "requires_verification": p.requires_verification,
                "version": p.version,
                # 目录生命周期字段（页面“未登记/在用/退役”口径统一）
                "status": p.status,
                "owner": p.owner,
                "ttl_hours": p.ttl_hours,
                "approved_by": p.approved_by,
            }
            for p in rows
        ]
    }


class PredicateRegisterIn(BaseModel):
    predicate: str
    label_cn: str = ""
    direction: str = "directed"
    inverse: str | None = None
    allowed_subject_types: list[str] = Field(default_factory=list)
    allowed_fields: list[str] = Field(default_factory=list)
    sensitivity: str = "low"
    requires_evidence: bool = True
    requires_verification: bool = False
    owner: str = ""
    ttl_hours: int | None = None


@router.post("/api/v2/predicates")
def register_predicate_api(
    body: PredicateRegisterIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """目录注册——登记 candidate，审批后才可用。"""
    row = register_predicate(
        session,
        principal=principal,
        predicate=body.predicate,
        label_cn=body.label_cn,
        direction=body.direction,
        inverse=body.inverse,
        allowed_subject_types=body.allowed_subject_types,
        allowed_fields=body.allowed_fields,
        sensitivity=body.sensitivity,
        requires_evidence=body.requires_evidence,
        requires_verification=body.requires_verification,
        owner=body.owner,
        ttl_hours=body.ttl_hours,
        now=datetime.now(UTC),
    )
    return {"id": row.id, "predicate": row.predicate, "status": row.status, "owner": row.owner}


@router.post("/api/v2/predicates/{predicate_id}/approve")
def approve_predicate_api(
    predicate_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """目录审批——candidate → active，记录审批人。"""
    row = approve_predicate(session, principal=principal, predicate_id=predicate_id, now=datetime.now(UTC))
    return {"id": row.id, "predicate": row.predicate, "status": row.status, "approved_by": row.approved_by}


class RetireIn(BaseModel):
    force: bool = False


@router.post("/api/v2/predicates/{predicate_id}/retire")
def retire_predicate_api(
    predicate_id: str,
    body: RetireIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """目录退役——在用 ACTIVE claim 影响分析，不静默删除存量。"""
    return retire_predicate(
        session, principal=principal, predicate_id=predicate_id, force=body.force, now=datetime.now(UTC)
    )


class ClaimIn(BaseModel):
    subject_id: str
    predicate: str
    object_id: str
    qualifiers: dict = Field(default_factory=dict)
    evidence_id: str | None = None
    information_class: str = "fact"
    valid_from: datetime | None = None
    valid_to: datetime | None = None
    detail: str = ""


@router.post("/api/v2/relationship-claims")
def create_relationship_claim(
    body: ClaimIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    claim = create_claim(
        session,
        principal=principal,
        subject_id=body.subject_id,
        predicate=body.predicate,
        object_id=body.object_id,
        qualifiers=body.qualifiers,
        evidence_id=body.evidence_id,
        information_class=body.information_class,
        valid_from=body.valid_from,
        valid_to=body.valid_to,
        detail=body.detail,
        now=datetime.now(UTC),
    )
    # 响应前显式提交（同 subject.create 根因修复）。
    session.commit()
    return {"id": claim.id, "status": claim.status}


@router.get("/api/v2/relationship-claims")
def list_relationship_claims(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    status: str | None = None,
) -> dict:
    q = select(m.RelationshipClaim).order_by(m.RelationshipClaim.created_at.desc()).limit(200)
    if status:
        q = q.where(m.RelationshipClaim.status == status)
    rows = session.execute(q).scalars().all()
    # 关系主张列表按主体访问范围裁剪——
    # 每条 claim 的 subject_id 对应主体必须通过统一门卫，范围外主体不返回。

    roles = set(principal.roles)
    view = "audit" if "auditor" in roles and not (roles & {"rm", "lead", "admin"}) else "customer_service"
    subj_cache: dict[str, m.Subject | None] = {}
    visible: list[m.RelationshipClaim] = []
    for c in rows:
        if c.subject_id not in subj_cache:
            subj_cache[c.subject_id] = session.execute(
                select(m.Subject).where(m.Subject.id == c.subject_id)
            ).scalar_one_or_none()
        subj = subj_cache[c.subject_id]
        if subj is None:
            continue
        decision = check_customer_access(
            principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
        )
        if decision.allow:
            visible.append(c)
    rows = visible
    predicates_map = {p.predicate: p for p in session.execute(select(m.Predicate)).scalars().all()}
    now = datetime.now(UTC)
    items = []
    for c in rows:
        pred = predicates_map.get(c.predicate)
        readiness = claim_readiness(c, pred, at=now, purpose=principal.purpose) if pred else {"ready": False}
        items.append(
            {
                "id": c.id,
                "subject_id": c.subject_id,
                "predicate": c.predicate,
                "object_id": c.object_id,
                "status": c.status,
                "information_class": c.information_class,
                "sensitivity": c.sensitivity,
                "readiness": readiness,
                "evidence_id": c.evidence_id,
                # 治理中心分派/取代
                # 接线需要展示主张归属与取代链
                "owner": c.owner,
                "supersedes_id": c.supersedes_id,
                "known_from": c.known_from.isoformat(),
                "valid_from": c.valid_from.isoformat() if c.valid_from else None,
                "valid_to": c.valid_to.isoformat() if c.valid_to else None,
            }
        )
    return {"items": items}


@router.post("/api/v2/relationship-claims/{claim_id}/submit")
def claim_submit(
    claim_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    claim = submit_claim(session, principal=principal, claim_id=claim_id, now=datetime.now(UTC))
    # 响应前显式提交——评审观察"关系创建后立即 submit
    # 一次瞬时 422"即本端点响应先于 teardown commit 到达所致。
    session.commit()
    return {"id": claim.id, "status": claim.status}


class VerifyIn(BaseModel):
    approve: bool = True
    reason: str = ""


@router.post("/api/v2/relationship-claims/{claim_id}/verify")
def claim_verify(
    claim_id: str,
    body: VerifyIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    claim = verify_claim(
        session, principal=principal, claim_id=claim_id, approve=body.approve, reason=body.reason, now=datetime.now(UTC)
    )
    return {"id": claim.id, "status": claim.status, "verified_by": claim.verified_by}


@router.post("/api/v2/relationship-claims/{claim_id}/dispute")
def claim_dispute(
    claim_id: str,
    body: VerifyIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    claim = dispute_claim(session, principal=principal, claim_id=claim_id, reason=body.reason, now=datetime.now(UTC))
    return {"id": claim.id, "status": claim.status}


@router.post("/api/v2/relationship-claims/{claim_id}/retract")
def claim_retract(
    claim_id: str,
    body: VerifyIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    claim = retract_claim(session, principal=principal, claim_id=claim_id, reason=body.reason, now=datetime.now(UTC))
    return {"id": claim.id, "status": claim.status}


class SupersedeIn(BaseModel):
    superseded_by: str
    reason: str = ""


@router.post("/api/v2/relationship-claims/{claim_id}/supersede")
def claim_supersede(
    claim_id: str,
    body: SupersedeIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """关系纠错/取代公开写链——旧主张
    ACTIVE、新主张同 (subject, predicate) 已核验；SUPERSEDED+known_to
    关闭认知历史，新主张留 supersedes_id 链；审计 claim.supersede。
    """
    claim = supersede_claim(
        session,
        principal=principal,
        claim_id=claim_id,
        superseded_by=body.superseded_by,
        reason=body.reason,
        now=datetime.now(UTC),
    )
    return {
        "id": claim.id,
        "status": claim.status,
        "known_to": claim.known_to.isoformat() if claim.known_to else None,
        "superseded_by": body.superseded_by,
    }


class AssignIn(BaseModel):
    owner: str


@router.post("/api/v2/relationship-claims/{claim_id}/assign")
def claim_assign(
    claim_id: str,
    body: AssignIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """治理主张分派——lead/admin，范围校验，终态拒绝。"""
    claim = assign_claim(session, principal=principal, claim_id=claim_id, owner=body.owner, now=datetime.now(UTC))
    return {"id": claim.id, "status": claim.status, "owner": claim.owner}


class AssignBatchIn(BaseModel):
    # 主张队列批量分派——与行动
    # 批量分派同构：逐条结果合同（assigned/error）、独立事务提交、单条
    # 失败不回滚已成功条目；权限/范围/终态校验复用 assign_claim 单条
    # 门卫，批量不放松任何检查。
    assignments: list[AssignBatchItem] = Field(min_length=1, max_length=100)


class AssignBatchItem(BaseModel):
    claim_id: str
    owner: str


@router.post("/api/v2/relationship-claims/assign-batch")
def claim_assign_batch(
    body: AssignBatchIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    results: list[dict] = []
    assigned = failed = 0
    for item in body.assignments:
        try:
            claim = assign_claim(
                session, principal=principal, claim_id=item.claim_id, owner=item.owner, now=datetime.now(UTC)
            )
            session.commit()
            assigned += 1
            results.append({"claim_id": claim.id, "status": "assigned", "owner": claim.owner})
        except Exception as exc:  # noqa: BLE001 —— 逐条结果合同：单条失败不终止整批
            session.rollback()
            failed += 1
            results.append(
                {"claim_id": item.claim_id, "status": "error", "error": type(exc).__name__, "message": str(exc)[:200]}
            )
    return {"total": len(body.assignments), "assigned": assigned, "failed": failed, "results": results}


@router.post("/api/v2/relationship-claims/sla-scan")
def claim_sla_scan(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:

    """
    lead 只处置范围内主张，admin 全量（与行动 SLA 分开）。
    """
    return sla_scan_claims(session, principal=principal, now=datetime.now(UTC))


@router.get("/api/v2/relationship-claims/queue-stats")
def relationship_claim_queue_stats(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:

    """
    disputed/active；lead 过滤范围外，admin 全量。
    """
    return claim_queue_stats(session, principal=principal, now=datetime.now(UTC))


@router.get("/api/v2/graph")
def graph(
    subject_id: str,
    view: str = "customer_service",
    at: str | None = None,
    known_at: str | None = None,
    # 层级/节点上限/关系类型过滤——前端控件真实传参
    max_depth: int = 2,
    node_limit: int = 200,
    predicate: str = "",
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    moment = None
    if at:
        try:
            moment = datetime.fromisoformat(at.replace("Z", "+00:00"))
        except ValueError as exc:
            raise UnprocessableEntityError("invalid at timestamp") from exc
    # 关系双时态回放——known_at 按系统获知时间裁决（known_from/
    # known_to/verified_at），当前访问范围/撤权仍按当前时点裁决，不被历史
    # 时间绕过。
    known = None
    if known_at:
        try:
            known = datetime.fromisoformat(known_at.replace("Z", "+00:00"))
        except ValueError as exc:
            raise UnprocessableEntityError("invalid known_at timestamp") from exc
    # predicate 逗号分隔多选过滤（空=不过滤）
    pred_filter = [p.strip() for p in predicate.split(",") if p.strip()] if predicate else None
    return graph_view(
        session,
        principal=principal,
        subject_id=subject_id,
        view=view,
        at=moment,
        known_at=known,
        now=datetime.now(UTC),
        mask_sensitive=ROLE_AUDITOR in set(principal.roles) and not (set(principal.roles) & {"rm", "lead", "admin"}),
        max_depth=max_depth,
        node_limit=node_limit,
        predicate_filter=pred_filter,
    )


# ---- 间接股权穿透------------------- #


@router.get("/api/v2/equity/indirect")
def indirect_equity_api(
    subject_id: str,
    max_depth: int = 4,
    at: str | None = None,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """间接股权穿透（BFS：环路检测/深度限制/多路径，三口径分开列示）。

    - 法定股权（legal）：逐路径链乘 ratio，多路径聚合含重复计量提示；
    - 经济权益（economic）：路径去重后最大链值（保守口径）；
    - 有效控制（control）：链上任一 effective_control 即可达（布尔语义）；
    - 授权：check_customer_access enterprise 视图（与图谱同门卫）；
    - 证据：逐路径 claim id / evidence_id 可反查原文。
    """
    from app.services.equity import indirect_equity

    moment = None
    if at:
        try:
            moment = datetime.fromisoformat(at.replace("Z", "+00:00"))
        except ValueError as exc:
            raise UnprocessableEntityError("invalid at timestamp") from exc
    return indirect_equity(
        session,
        principal=principal,
        subject_id=subject_id,
        max_depth=max_depth,
        at=moment or datetime.now(UTC),
    )


class EvidenceIn(BaseModel):
    customer_id: str | None = None
    source_namespace: str = "manual"
    quote_text: str = Field(min_length=1)
    occurred_at: datetime | None = None


@router.post("/api/v2/evidence")
def create_evidence(
    body: EvidenceIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    now = datetime.now(UTC)
    from app.core.ids import new_id, short_hash

    # 证据写入口走统一门卫——
    # 不能凭 body.customer_id 直接为范围外客户写入证据（隔离探针：rm 为
    # cust004 写证据必须被拒）；无客户绑定的证据不涉及客户数据，允许创建。
    if body.customer_id:
        require_subject_write_access(session, principal, subject_id=body.customer_id)
    ev = m.Evidence(
        id=new_id("evd"),
        customer_id=body.customer_id,
        source_namespace=body.source_namespace,
        source_version=1,
        content_hash=short_hash(body.quote_text),
        quote_text=body.quote_text,
        span_start=0,
        span_end=len(body.quote_text),
        occurred_at=body.occurred_at,
        received_at=now,
        owner=next(iter(principal.owner_scope), principal.actor_id),
        purpose=principal.purpose,
        custodian="cdp-app",
        verified=False,
        created_at=now,
    )
    session.add(ev)
    audit(session, at=now, actor=principal.actor_id, action="evidence.create", target=ev.id)
    session.flush()
    return {"id": ev.id, "verified": ev.verified}


class ConsentIn(BaseModel):
    subject_id: str
    recipient: str
    purpose: str
    action_scope: str = "marketing"
    valid_from: datetime | None = None
    valid_to: datetime | None = None
    status: str = ConsentStatus.GRANTED.value
    detail: str = ""


@router.post("/api/v2/consents")
def create_consent(
    body: ConsentIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    now = datetime.now(UTC)
    # Consent 写入口走同一门卫——审计角色不能创建/变更
    # 同意记录（隔离探针：审计角色写 granted Consent 必须被拒）。
    roles = set(principal.roles)
    if "auditor" in roles and not (roles & {"rm", "lead", "admin"}):
        from app.core.errors import ForbiddenError

        raise ForbiddenError("auditor cannot create consent records")
    # 对目标主体补统一客户门卫——
    # RM 不得为范围外客户创建授权记录（隔离探针：rm_demo_1 为 cust004
    # 写 granted Consent 必须被拒，不只在审计角色上拦截）。

    subj = session.execute(select(m.Subject).where(m.Subject.id == body.subject_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("unknown subject")
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view="customer_service", purpose=principal.purpose
    )
    if not decision.allow:
        from app.core.errors import ForbiddenError

        raise ForbiddenError(f"no access to customer ({decision.reason_code})")
    from app.core.ids import new_id

    row = m.Consent(
        id=new_id("cns"),
        subject_id=body.subject_id,
        recipient=body.recipient,
        purpose=body.purpose,
        action_scope=body.action_scope,
        status=body.status,
        valid_from=body.valid_from,
        valid_to=body.valid_to,
        granted_at=now,
        source="api",
        version=1,
        detail=body.detail,
        created_at=now,
    )
    session.add(row)
    audit(session, at=now, actor=principal.actor_id, action="consent.create", target=row.id, reason=body.status)
    session.flush()
    return {"id": row.id, "status": row.status}


@router.get("/api/v2/consents")
def list_consents(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    subject_id: str | None = None,
) -> dict:
    q = select(m.Consent).order_by(m.Consent.created_at.desc()).limit(200)
    if subject_id:
        q = q.where(m.Consent.subject_id == subject_id)
    rows = session.execute(q).scalars().all()
    # Consent 列表按
    # 主体访问范围逐行裁剪；范围外主体（含其他 book）的授权记录不返回。

    roles = set(principal.roles)
    view = "audit" if "auditor" in roles and not (roles & {"rm", "lead", "admin"}) else "customer_service"
    subj_cache: dict[str, m.Subject | None] = {}
    visible: list[m.Consent] = []
    for c in rows:
        if c.subject_id not in subj_cache:
            subj_cache[c.subject_id] = session.execute(
                select(m.Subject).where(m.Subject.id == c.subject_id)
            ).scalar_one_or_none()
        subj = subj_cache[c.subject_id]
        if subj is None:
            continue
        decision = check_customer_access(
            principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
        )
        if decision.allow:
            visible.append(c)
    rows = visible
    return {
        "items": [
            {
                "id": c.id,
                "subject_id": c.subject_id,
                "recipient": c.recipient,
                "purpose": c.purpose,
                "action_scope": c.action_scope,
                "status": c.status,
                "version": c.version,
                "valid_from": c.valid_from.isoformat() if c.valid_from else None,
                "valid_to": c.valid_to.isoformat() if c.valid_to else None,
            }
            for c in rows
        ]
    }


@router.post("/api/v2/consents/{consent_id}/revoke")
def revoke_consent(
    consent_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    now = datetime.now(UTC)
    row = session.execute(select(m.Consent).where(m.Consent.id == consent_id)).scalar_one_or_none()
    if row is None:
        raise UnprocessableEntityError("consent not found")
    # 撤回也走统一客户门卫——审计角色
    # 不得撤回他人 Consent；RM 只能撤回本人 book 范围客户的授权。

    subj = session.execute(select(m.Subject).where(m.Subject.id == row.subject_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("unknown subject")
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view="customer_service", purpose=principal.purpose
    )
    if not decision.allow:
        from app.core.errors import ForbiddenError

        raise ForbiddenError(f"no access to customer ({decision.reason_code})")
    row.status = ConsentStatus.REVOKED.value
    row.revoked_at = now
    row.version += 1
    audit(session, at=now, actor=principal.actor_id, action="consent.revoke", target=row.id)
    session.flush()
    return {"id": row.id, "status": row.status, "version": row.version}


class ConsentEvalIn(BaseModel):
    subject_id: str
    recipient: str
    purpose: str
    action_type: str = "care"
    at: datetime | None = None


@router.post("/api/v2/consents/evaluate")
def evaluate_consent_endpoint(
    body: ConsentEvalIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    # 评估读取目标主体同意记录前先过
    # 统一客户门卫，不向范围外主体暴露其同意状态。

    subj = session.execute(select(m.Subject).where(m.Subject.id == body.subject_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("unknown subject")
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view="customer_service", purpose=principal.purpose
    )
    if not decision.allow:
        from app.core.errors import ForbiddenError

        raise ForbiddenError(f"no access to customer ({decision.reason_code})")
    rows = session.execute(select(m.Consent).where(m.Consent.subject_id == body.subject_id)).scalars().all()
    consent_decision = evaluate_consent(
        rows,
        subject_id=body.subject_id,
        recipient=body.recipient,
        purpose=body.purpose,
        action_type=body.action_type,
        at=body.at or datetime.now(UTC),
    )
    return consent_decision.as_dict()


@router.get("/api/v2/wealth-metrics")
def wealth(
    subject_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    return wealth_metrics(session, principal=principal, subject_id=subject_id)


class IdentityMatchIn(BaseModel):
    """类型化同人证明声明。

    服务端对声明做确定性核验（不要求 LLM 裁决身份合并）：
    - match_result 必须为 matched，且核验方非空；
    - 声明的 (id_type, id_value) 必须真实挂靠在合并两端主体之一的
      IdentityLink 上——任意真实 evidence_id 不再构成同人证明；
    - 冲突检查：两端同类型 confirmed 值不一致（如各持不同证件号）时
      不得合并（配偶/同名/冲突身份不构成同一人）。
    """

    id_type: str
    id_value: str
    match_result: str = "matched"
    verified_by: str = ""
    verified_at: datetime | None = None


class MergeIn(BaseModel):
    from_subject_id: str
    to_subject_id: str
    # 同人证明必填——
    # 有 lead/admin 权限不等于业务条件满足，配偶/同名不能无证据合成同一人。
    evidence_id: str
    # 证据 ID 有效不等于满足合并条件，
    # 类型化同人证明必填——核验所依据的身份类型/值、匹配结果与核验方。
    identity_match: IdentityMatchIn
    reason: str = ""


@router.post("/api/v2/entities/merge")
def merge_entities(
    body: MergeIn, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    now = datetime.now(UTC)
    from app.core.ids import new_id

    if body.from_subject_id == body.to_subject_id:
        raise UnprocessableEntityError("cannot merge a subject into itself (would create self-loop)")
    # 授权先行——先校验
    # 两端主体访问域，通过后才读取/比较敏感身份材料。顺序反置会把
    # 冲突证件号等对方标识泄露给范围外申请人（实证：rm_demo_1 合并无权
    # 客户 422 泄露对方合成证件号）。角色门槛与范围校验全部前置。
    from app.core.errors import ForbiddenError

    src = session.execute(select(m.Subject).where(m.Subject.id == body.from_subject_id)).scalar_one_or_none()
    dst = session.execute(select(m.Subject).where(m.Subject.id == body.to_subject_id)).scalar_one_or_none()
    if src is None or dst is None:
        # 存在性信息按授权遮蔽：范围校验前不区分"哪一端不存在"
        raise UnprocessableEntityError("subject not found")

    roles = set(principal.roles)
    if not (roles & {"lead", "admin"}):
        raise ForbiddenError("identity merge requires lead or admin role")
    for target in (src, dst):
        decision = check_customer_access(
            principal,
            customer_owner=target.owner,
            customer_org=target.org,
            view="customer_service",
            purpose=principal.purpose,
        )
        if not decision.allow:
            # 范围外主体不披露存在性/标识，统一无访问语义
            raise ForbiddenError("no access to customer")

    # 已合并主体不能再次作为合并源（重复边）。
    if src.status == "merged":
        raise UnprocessableEntityError("source subject already merged")

    # 同人证明门槛——evidence_id 必填且必须
    # 真实存在、归属合并主体之一；家庭关系（配偶）不构成同人证明。仅 reason
    # 不再放行（隔离探针：lead 对已知配偶 cust001/cust002 无证据合并必须被拒）。
    if not body.evidence_id:
        raise UnprocessableEntityError("identity merge requires same-person evidence_id")
    # Account/Asset/Contract/ContactPoint 是连接对象
    # 不是 OneID 合并主体——合并两端必须同为 PERSON 类（对象只重挂关系，
    # 不进入身份合并）。类型不符 422，不静默跳过。
    if src.subject_type != "PERSON" or dst.subject_type != "PERSON":
        raise UnprocessableEntityError(
            "identity merge requires both subjects of type PERSON "
            "(ACCOUNT/ASSET/CONTRACT/CONTACT_POINT are connection objects, not OneID subjects)"
        )
    evidence = session.execute(select(m.Evidence).where(m.Evidence.id == body.evidence_id)).scalar_one_or_none()
    if evidence is None:
        raise UnprocessableEntityError("same-person evidence not found")
    if evidence.customer_id and evidence.customer_id not in {src.id, dst.id}:
        raise UnprocessableEntityError("same-person evidence does not belong to merge subjects")

    # “证据 ID 有效”
    # 不等于“满足合并条件”——类型化同人证明确定性核验：
    # 1. match_result 必须为 matched 且核验方非空（mismatched 不得合并）；
    # 2. 声明的 (id_type, id_value) 必须真实挂靠在合并两端主体之一的
    #    IdentityLink 上（关系证明/任意真实证据不再构成同人证明）；
    # 3. 冲突检查：两端同类型 confirmed 值不一致（已知配偶各持不同证件号）
    #    时不得合并。
    im = body.identity_match
    if im.match_result != "matched":
        raise UnprocessableEntityError("identity merge requires match_result=matched")
    if not im.verified_by.strip():
        raise UnprocessableEntityError("identity match requires verified_by")
    all_links = (
        session.execute(select(m.IdentityLink).where(m.IdentityLink.subject_id.in_([src.id, dst.id]))).scalars().all()
    )
    if not any(lnk.id_type == im.id_type and lnk.id_value == im.id_value for lnk in all_links):
        raise UnprocessableEntityError("declared identity value is not attached to merge subjects")
    # （S-ONEID-CROSS-TYPE-CONFLICT）：冲突核验
    # 不限于申请人声明的类型——两端任一标识类型存在不同 confirmed 值
    # （如各持不同证件号）即拒绝合并；客户端不能靠声明单侧另一类型绕开
    # 已知强标识冲突。单侧持有或同值不构成冲突（同人渠道正例保持可用）。
    confirmed_by_type: dict[str, set[str]] = {}
    for lnk in all_links:
        if lnk.confirmed:
            confirmed_by_type.setdefault(lnk.id_type, set()).add(lnk.id_value)
    for id_type, values in sorted(confirmed_by_type.items()):
        if len(values) > 1:
            raise UnprocessableEntityError(f"conflicting confirmed identity values for {id_type}: {sorted(values)}")

    links = session.execute(select(m.IdentityLink).where(m.IdentityLink.subject_id == src.id)).scalars().all()
    # 可审计前后版本（关闭条件）：记录链接明细而不只是 ID 列表
    before = {
        "links": [lnk.id for lnk in links],
        "link_details": [{"id": lnk.id, "id_type": lnk.id_type, "id_value": lnk.id_value} for lnk in links],
        "src_status": src.status,
        "src_version": src.version,
    }
    for link in links:
        link.subject_id = dst.id
    src.status = "merged"
    src.version += 1
    src.updated_at = now
    merge = m.EntityMerge(
        id=new_id("mrg"),
        from_subject_id=src.id,
        to_subject_id=dst.id,
        status="executed",
        evidence_id=body.evidence_id,
        reason=body.reason,
        identity_match=im.model_dump(mode="json"),
        before_snapshot=before,
        after_snapshot={"links": [lnk.id for lnk in links]},
        actor=principal.actor_id,
        created_at=now,
        executed_at=now,
    )
    session.add(merge)
    audit(session, at=now, actor=principal.actor_id, action="identity.merge", target=merge.id, reason=body.reason)
    session.flush()
    return {"merge_id": merge.id, "status": merge.status, "moved_links": len(links)}


@router.post("/api/v2/entities/merge/{merge_id}/revert")
def revert_merge(
    merge_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """受控撤销合并（关闭条件）。

    - 仅 lead/admin 且对两端主体有访问权；
    - 已执行合并才可撤销，幂等拒绝重复撤销；
    - 按 before_snapshot 把 IdentityLink 迁回源主体并恢复其 active 状态。
    """
    now = datetime.now(UTC)
    merge = session.execute(select(m.EntityMerge).where(m.EntityMerge.id == merge_id)).scalar_one_or_none()
    if merge is None:
        raise UnprocessableEntityError("merge not found")
    from app.core.errors import ForbiddenError

    roles = set(principal.roles)
    if not (roles & {"lead", "admin"}):
        raise ForbiddenError("identity merge revert requires lead or admin role")
    if merge.status != "executed":
        raise UnprocessableEntityError(f"merge in status {merge.status} cannot be reverted")
    src = session.execute(select(m.Subject).where(m.Subject.id == merge.from_subject_id)).scalar_one_or_none()
    dst = session.execute(select(m.Subject).where(m.Subject.id == merge.to_subject_id)).scalar_one_or_none()
    if src is None or dst is None:
        raise UnprocessableEntityError("merge subject not found")

    for target in (src, dst):
        decision = check_customer_access(
            principal,
            customer_owner=target.owner,
            customer_org=target.org,
            view="customer_service",
            purpose=principal.purpose,
        )
        if not decision.allow:
            raise ForbiddenError(f"no access to customer ({decision.reason_code})")

    link_ids = list((merge.before_snapshot or {}).get("links", []))
    moved = 0
    if link_ids:
        link_rows = session.execute(select(m.IdentityLink).where(m.IdentityLink.id.in_(link_ids))).scalars().all()
        for link in link_rows:
            if link.subject_id == dst.id:
                link.subject_id = src.id
                moved += 1
    src.status = "active"
    src.version += 1
    src.updated_at = now
    merge.status = "reverted"
    merge.after_snapshot = {**(merge.after_snapshot or {}), "reverted_at": now.isoformat(), "moved_back": moved}
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="identity.merge.revert",
        target=merge.id,
        reason="controlled_revert",
    )
    session.flush()
    return {"merge_id": merge.id, "status": merge.status, "moved_back_links": moved}


@router.post("/api/v2/entities/{entity_id}/resolve")
def resolve_entity(
    entity_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """同名未解析不强绑实体。

    候选集合按当前调用者 book/org/视图实时
    裁剪——范围外同名主体不进候选列表（不因 resolve 出口泄露范围外
    客户身份存在性）；目标实体自身无权访问时 403（缺上下文默认拒绝）。
    """
    rows = session.execute(select(m.Subject).where(m.Subject.subject_type == "PERSON")).scalars().all()
    name = None
    target = session.execute(select(m.Subject).where(m.Subject.id == entity_id)).scalar_one_or_none()
    if target is not None:
        name = target.display_name
    decision = check_customer_access(
        principal,
        customer_owner=target.owner if target else "",
        customer_org=target.org if target else "",
        view="customer_service",
        purpose=principal.purpose,
    )
    if not decision.allow:
        from app.core.errors import ForbiddenError

        raise ForbiddenError(f"no access to entity ({decision.reason_code})")
    candidates = []
    pruned = 0
    for s in rows:
        if not name or s.display_name != name or s.id == entity_id:
            continue
        cand_decision = check_customer_access(
            principal,
            customer_owner=s.owner,
            customer_org=s.org,
            view="customer_service",
            purpose=principal.purpose,
        )
        if not cand_decision.allow:
            pruned += 1
            continue
        candidates.append(s)
    return {
        "entity_id": entity_id,
        "resolved": False,
        "candidates": [{"id": c.id, "name": c.display_name, "note": "同名未证实同一主体"} for c in candidates],
        "pruned_out_of_scope": pruned,
        "note": "同名不自动合并；需确认同一主体并提供证据；范围外同名主体已裁剪",
    }
