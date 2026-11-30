"""关系治理、场景图谱与财富口径隔离。"""

from __future__ import annotations

from datetime import datetime, timedelta
from decimal import Decimal

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.errors import ConflictError, ForbiddenError, NotFoundError, UnprocessableEntityError
from app.core.ids import new_id
from app.db import models as m
from app.domain.enums import ClaimStatus, InformationClass
from app.security.authz import SENSITIVE_FIELDS, check_customer_access, redact_sensitive
from app.security.principal import ROLE_AUDITOR, PrincipalContext
from app.services.audit import audit

VERIFIER_ROLES = {"lead", "compliance_verifier", "admin"}
_GRAPH_VIEWS = {"customer_service", "kyc", "family", "enterprise", "risk"}
# 图谱层级与节点上限（可配置上限的硬约束）
MAX_GRAPH_DEPTH = 4
MAX_GRAPH_NODES = 500

# 对象连接谓词的方向性端点约束——
# 对象端必须是对应对象类型（主体端=人/组织角色）。集合成员判定不区分方向：
# PERSON→PERSON 的 owns_account 也能通过集合约束（对象端不是 ACCOUNT，
# 关系语义错误）。以谓词→对象端类型白名单表达方向性，反例 422。
_OBJECT_PREDICATE_END_TYPES: dict[str, tuple[str, ...]] = {
    "owns_account": ("ACCOUNT",),
    "holds_asset": ("ASSET",),
    "party_to_contract": ("CONTRACT",),
    "reachable_at": ("CONTACT_POINT",),
}


def _get_predicate(session: Session, predicate: str) -> m.Predicate:
    row = session.execute(select(m.Predicate).where(m.Predicate.predicate == predicate)).scalar_one_or_none()
    if row is None:
        raise UnprocessableEntityError(f"unknown predicate: {predicate}")
    return row


def _load_predicate_by_id(session: Session, predicate_id: str) -> m.Predicate:
    row = session.execute(select(m.Predicate).where(m.Predicate.id == predicate_id)).scalar_one_or_none()
    if row is None:
        raise NotFoundError()
    return row


def require_subject_write_access(session: Session, principal: PrincipalContext, *, subject_id: str) -> m.Subject:
    """关系/证据写入口统一门卫（R-AUTH-CLAIM-*/R-AUTH-EVIDENCE-CREATE）。

    只修了读列表裁剪，写消费者仍可越权：draft/submit/verify/dispute/retract
    与证据创建必须按主体访问范围统一校验；审计角色仅审计视图，业务写一律拒绝
    （缺上下文默认拒绝）。写操作使用 customer_service 视图，不换 audit 出口扩权。
    """
    subj = session.execute(select(m.Subject).where(m.Subject.id == subject_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("subject not found")
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view="customer_service",
        purpose=principal.purpose,
    )
    if not decision.allow:
        raise ForbiddenError(f"no access to customer ({decision.reason_code})")
    return subj


def _require_claim_actor_rights(principal: PrincipalContext, claim: m.RelationshipClaim, *, action: str) -> None:
    """claim 归属/角色校验：草案本人（owner/submitted_by）或治理角色（lead/admin）。"""
    roles = set(principal.roles)
    if roles & {"lead", "admin"}:
        return
    if claim.submitted_by == principal.actor_id or claim.owner in principal.owner_scope:
        return
    raise ForbiddenError(f"only claim owner or governance roles may {action} this claim")


def _require_claim_write_access(
    session: Session, principal: PrincipalContext, claim: m.RelationshipClaim, *, action: str
) -> None:
    """写操作双重校验：主体访问范围（含审计拒写）+ claim 归属/角色。"""
    require_subject_write_access(session, principal, subject_id=claim.subject_id)
    _require_claim_actor_rights(principal, claim, action=action)


def _check_claim_endpoint_types(
    session: Session, pred: m.Predicate, *, subject_id: str, object_id: str
) -> tuple[m.Subject, m.Subject]:
    """谓词两端主体类型组合约束。

    目录 allowed_subject_types 之前仅作为元数据存储/展示，create/verify 均
    不消费——PERSON 对 ORGANIZATION 的 owns_equity_of 也能通过。本函数
    校验关系两端 subject_type 必须落在目录声明的组合内（空目录值=不限制，
    向后兼容既有谓词）；返回两行供调用方复用。

    对象连接谓词方向性约束（见
    _OBJECT_PREDICATE_END_TYPES）——对象端必须是对应对象类型。
    """
    subj = session.execute(select(m.Subject).where(m.Subject.id == subject_id)).scalar_one_or_none()
    obj = session.execute(select(m.Subject).where(m.Subject.id == object_id)).scalar_one_or_none()
    if subj is None or obj is None:
        raise UnprocessableEntityError("relation endpoint subject not found")
    allowed = pred.allowed_subject_types or []
    if allowed:
        bad = {t for t in (subj.subject_type, obj.subject_type) if t not in allowed}
        if bad:
            raise UnprocessableEntityError(
                f"subject_type not allowed for predicate {pred.predicate}: {sorted(bad)} (allowed={sorted(allowed)})"
            )
    required_object_types = _OBJECT_PREDICATE_END_TYPES.get(pred.predicate)
    if required_object_types and obj.subject_type not in required_object_types:
        raise UnprocessableEntityError(
            f"predicate {pred.predicate} requires object endpoint of type {sorted(required_object_types)}, "
            f"got {obj.subject_type} (object predicates are directed: person/organization -> object)"
        )
    return subj, obj


def create_claim(
    session: Session,
    *,
    principal: PrincipalContext,
    subject_id: str,
    predicate: str,
    object_id: str,
    qualifiers: dict | None = None,
    evidence_id: str | None = None,
    information_class: str = InformationClass.FACT.value,
    valid_from: datetime | None = None,
    valid_to: datetime | None = None,
    detail: str = "",
    now: datetime,
) -> m.RelationshipClaim:
    now = to_utc(now)
    pred = _get_predicate(session, predicate)
    # 目录生命周期约束——candidate/retired 谓词
    # 不再接受新主张；只有 active 目录项是可用的关系契约。
    if pred.status != "active":
        raise UnprocessableEntityError(f"predicate not active: {predicate} (status={pred.status})")
    # 写入口统一门卫，
    # 关系两端主体都必须在访问范围内，防止借他人 book 主体建主张。
    require_subject_write_access(session, principal, subject_id=subject_id)
    require_subject_write_access(session, principal, subject_id=object_id)
    # 两端类型组合约束（先校验范围，不借类型错误
    # 探测范围外主体的存在）。
    _check_claim_endpoint_types(session, pred, subject_id=subject_id, object_id=object_id)
    qualifiers = qualifiers or {}
    bad = set(qualifiers) - set(pred.allowed_fields or [])
    if bad:
        raise UnprocessableEntityError(f"qualifiers not in catalog schema: {sorted(bad)}")
    if pred.requires_evidence and not evidence_id:
        # 允许先建草案，但提交核验前必须有证据
        pass
    # 目录 TTL 落到主张有效期——未显式给定 valid_to 的主张按目录
    # ttl_hours 起算过期（claim_readiness 的 expired 口径自然裁决）。
    if pred.ttl_hours and valid_to is None:
        valid_to = to_utc(valid_from) if valid_from else now
        valid_to = valid_to + timedelta(hours=pred.ttl_hours)

    claim = m.RelationshipClaim(
        id=new_id("clm"),
        subject_id=subject_id,
        predicate=predicate,
        object_id=object_id,
        qualifiers=qualifiers,
        information_class=information_class,
        status=ClaimStatus.DRAFT.value,
        evidence_id=evidence_id,
        submitted_by=principal.actor_id,
        owner=next(iter(principal.owner_scope), principal.actor_id),
        share_with=[],
        sensitivity=pred.sensitivity,
        valid_from=to_utc(valid_from) if valid_from else None,
        valid_to=to_utc(valid_to) if valid_to else None,
        known_from=now,
        detail=detail,
        created_at=now,
        updated_at=now,
    )
    session.add(claim)
    audit(session, at=now, actor=principal.actor_id, action="claim.create", target=claim.id, reason="draft")
    session.flush()
    return claim


def submit_claim(session: Session, *, principal: PrincipalContext, claim_id: str, now: datetime) -> m.RelationshipClaim:
    claim = _load_claim(session, claim_id)
    # 提交前校验主体范围与归属。
    _require_claim_write_access(session, principal, claim, action="submit")
    if claim.status != ClaimStatus.DRAFT.value:
        raise ConflictError(f"illegal transition from {claim.status}", retry_safe=False)
    claim.status = ClaimStatus.PENDING_VERIFICATION.value
    claim.updated_at = to_utc(now)
    audit(session, at=to_utc(now), actor=principal.actor_id, action="claim.submit", target=claim.id)
    session.flush()
    return claim


def verify_claim(
    session: Session, *, principal: PrincipalContext, claim_id: str, approve: bool, reason: str, now: datetime
) -> m.RelationshipClaim:
    now = to_utc(now)
    claim = _load_claim(session, claim_id)
    # 核验者必须对主体有访问权；
    # 高敏谓词的 VERIFIER_ROLES 检查保留在下方 approve 分支。
    require_subject_write_access(session, principal, subject_id=claim.subject_id)
    if claim.status != ClaimStatus.PENDING_VERIFICATION.value:
        raise ConflictError(f"illegal transition from {claim.status}", retry_safe=False)
    pred = _get_predicate(session, claim.predicate)
    # 核验同样消费两端类型组合约束——存量 DRAFT 主张
    # 在目录类型收紧后不能继续核验为 ACTIVE。
    _check_claim_endpoint_types(session, pred, subject_id=claim.subject_id, object_id=claim.object_id)

    if approve:
        # 高敏关系由有权核验者且证据/窗口/用途齐备才能 ACTIVE
        roles = set(principal.roles)
        if pred.requires_verification and not (roles & VERIFIER_ROLES):
            raise ForbiddenError("relation requires authorized verifier")
        if pred.requires_evidence:
            # 证据必须真实存在
            # 且归属本关系主体之一——不存在的 evidence_id 不得核验为 ACTIVE。
            if not claim.evidence_id:
                raise UnprocessableEntityError("active relation requires evidence")
            ev = session.execute(select(m.Evidence).where(m.Evidence.id == claim.evidence_id)).scalar_one_or_none()
            if ev is None:
                raise UnprocessableEntityError("evidence not found for relation verification")
            if ev.customer_id and ev.customer_id not in {claim.subject_id, claim.object_id}:
                raise UnprocessableEntityError("evidence does not belong to relation subjects")
        if claim.valid_from is not None and claim.valid_to is not None and claim.valid_from >= claim.valid_to:
            raise UnprocessableEntityError("invalid relation window")
        claim.status = ClaimStatus.ACTIVE.value
        claim.verified_by = principal.actor_id
        claim.verified_at = now
    else:
        claim.status = ClaimStatus.REJECTED.value
        claim.verified_by = principal.actor_id
        claim.verified_at = now
    claim.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="claim.verify",
        target=claim.id,
        reason=reason or ("approved" if approve else "rejected"),
        version=f"v{claim.id}",
        evidence_ref=claim.evidence_id or "",
    )
    session.flush()
    return claim


def dispute_claim(
    session: Session, *, principal: PrincipalContext, claim_id: str, reason: str, now: datetime
) -> m.RelationshipClaim:
    now = to_utc(now)
    claim = _load_claim(session, claim_id)
    # 争议同样走主体+归属校验。
    _require_claim_write_access(session, principal, claim, action="dispute")
    claim.status = ClaimStatus.DISPUTED.value
    claim.information_class = InformationClass.DISPUTED.value
    claim.updated_at = now
    audit(session, at=now, actor=principal.actor_id, action="claim.dispute", target=claim.id, reason=reason)
    session.flush()
    return claim


def retract_claim(
    session: Session, *, principal: PrincipalContext, claim_id: str, reason: str, now: datetime
) -> m.RelationshipClaim:
    now = to_utc(now)
    claim = _load_claim(session, claim_id)
    # 审计/他人 book 不得撤回主张。
    _require_claim_write_access(session, principal, claim, action="retract")
    claim.status = ClaimStatus.RETRACTED.value
    claim.known_to = now
    claim.updated_at = now
    audit(session, at=now, actor=principal.actor_id, action="claim.retract", target=claim.id, reason=reason)
    session.flush()
    return claim


def supersede_claim(
    session: Session,
    *,
    principal: PrincipalContext,
    claim_id: str,
    superseded_by: str,
    reason: str,
    now: datetime,
) -> m.RelationshipClaim:
    """关系纠错/取代公开写链。

    - 旧主张必须已核验 ACTIVE（DRAFT/PENDING 不是事实，无取代意义）；
    - 新主张必须同 (subject, predicate) 且已核验 ACTIVE——未核验来源
      不得作为事实依据；不同断言主体/谓词不是同一事实的取代；
    - 取代同时修改旧主张与目标主张
      两条记录，写门卫必须分别校验——对目标主张无写权时拒绝，且两条
      记录、版本链及业务副作用均不变（不能借旧主张归属写他人主张）；
    - 旧主张 SUPERSEDED + known_to 关闭认知历史（双时态：known_at 回放
      在取代前可见、取代后不可见，读取层 claim_readiness/known_at 既有
      语义自动传播，不另写分支）；
    - 新主张留 supersedes_id 取代链（可审计来源）；审计 claim.supersede。
    """
    now = to_utc(now)
    claim = _load_claim(session, claim_id)
    _require_claim_write_access(session, principal, claim, action="supersede")
    if claim.status != ClaimStatus.ACTIVE.value:
        raise ConflictError(
            f"claim in status {claim.status} cannot be superseded (only verified ACTIVE)", retry_safe=False
        )
    new_claim = _load_claim(session, superseded_by)
    _require_claim_write_access(session, principal, new_claim, action="supersede")
    if new_claim.status != ClaimStatus.ACTIVE.value:
        raise ConflictError(f"superseding claim in status {new_claim.status} is not verified ACTIVE", retry_safe=False)
    if (new_claim.subject_id, new_claim.predicate) != (claim.subject_id, claim.predicate):
        raise UnprocessableEntityError("superseding claim must share subject and predicate with the superseded claim")
    if new_claim.id == claim.id:
        raise UnprocessableEntityError("claim cannot supersede itself")
    claim.status = ClaimStatus.SUPERSEDED.value
    claim.known_to = now
    claim.updated_at = now
    new_claim.supersedes_id = claim.id
    new_claim.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="claim.supersede",
        target=claim.id,
        reason=reason or "superseded",
        context={"superseded_by": new_claim.id, "superseded_by_object": new_claim.object_id},
    )
    session.flush()
    return claim


def assign_claim(
    session: Session,
    *,
    principal: PrincipalContext,
    claim_id: str,
    owner: str,
    now: datetime,
) -> m.RelationshipClaim:
    """治理主张分派——仅 lead/admin；新负责人必须
    在分派者治理范围内（admin 全量）；终态主张不可再分派。
    """
    now = to_utc(now)
    roles = set(principal.roles)
    if not (roles & {"lead", "admin"}):
        raise ForbiddenError("claim assignment requires lead or admin")
    claim = _load_claim(session, claim_id)
    require_subject_write_access(session, principal, subject_id=claim.subject_id)
    # 分派面向待处理工作项：核验完成（ACTIVE）或已关闭（REJECTED/
    # RETRACTED/SUPERSEDED/EXPIRED）的主张无再分派意义。
    open_statuses = {
        ClaimStatus.DRAFT.value,
        ClaimStatus.PENDING_VERIFICATION.value,
        ClaimStatus.DISPUTED.value,
    }
    if claim.status not in open_statuses:
        raise ConflictError(f"claim in status {claim.status} cannot be assigned", retry_safe=False)
    if not owner or not owner.strip():
        raise UnprocessableEntityError("owner required")
    # 范围外负责人拒绝：admin 无 owner_scope 限制（全量治理）
    if "admin" not in roles and principal.owner_scope and owner not in set(principal.owner_scope):
        raise ForbiddenError(f"assignee {owner} outside governance scope")
    claim.owner = owner.strip()
    claim.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="claim.assign",
        target=claim.id,
        reason=f"owner:{claim.owner}",
    )
    session.flush()
    return claim


def _claim_in_governance_scope(session: Session, principal: PrincipalContext, claim: m.RelationshipClaim) -> bool:
    """治理范围过滤：lead 按统一客户门卫实时裁决，admin 全量。"""
    if "admin" in set(principal.roles):
        return True
    subj = session.execute(select(m.Subject).where(m.Subject.id == claim.subject_id)).scalar_one_or_none()
    if subj is None:
        return False
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view="customer_service",
        purpose=principal.purpose,
    )
    return bool(decision.allow)


def sla_scan_claims(session: Session, *, principal: PrincipalContext, now: datetime) -> dict:
    """PENDING_VERIFICATION 滞留超期扫描——
    超过 claim_sla_hours 升级（审计 claim.sla_escalate）并开 claim_sla_overdue
    告警（与行动 SLA 分开）；lead 只处置范围内主张，admin 全量。
    """
    from app.config import get_settings
    from app.services.metrics import open_alert

    roles = set(principal.roles)
    if not (roles & {"lead", "admin"}):
        raise ForbiddenError("claim SLA scan requires lead or admin")
    now = to_utc(now)
    sla_hours = get_settings().claim_sla_hours
    deadline = now - timedelta(hours=sla_hours)
    pending = list(
        session.execute(
            select(m.RelationshipClaim)
            .where(m.RelationshipClaim.status == ClaimStatus.PENDING_VERIFICATION.value)
            .order_by(m.RelationshipClaim.updated_at.asc())
            .limit(500)
        )
        .scalars()
        .all()
    )
    # 先界定授权扫描集合，再给
    # 该集合的计数——scanned 与 claim_queue_stats 口径一致，不把范围外
    # pending 混入普通业务调用者的返回（技术全库量归 admin 全量治理）。
    in_scope: list[m.RelationshipClaim] = []
    for claim in pending:
        if not _claim_in_governance_scope(session, principal, claim):
            continue
        in_scope.append(claim)
    escalated: list[m.RelationshipClaim] = []
    for claim in in_scope:
        if to_utc(claim.updated_at) > deadline:
            continue
        audit(
            session,
            at=now,
            actor=principal.actor_id,
            action="claim.sla_escalate",
            target=claim.id,
            reason=f"pending_verification_overdue_{sla_hours}h",
        )
        escalated.append(claim)
    if escalated:
        open_alert(
            session,
            key="claim_sla_overdue",
            reason=f"{len(escalated)} pending claims exceeded {sla_hours}h SLA",
            now=now,
        )
    session.flush()
    return {
        "sla_hours": sla_hours,
        "scanned": len(in_scope),
        "escalated": len(escalated),
        "escalated_ids": [c.id for c in escalated[:20]],
    }


def claim_queue_stats(session: Session, *, principal: PrincipalContext, now: datetime) -> dict:

    """
    overdue_pending/disputed/active；lead 过滤范围外，admin 全量。
    """
    from app.config import get_settings

    now = to_utc(now)
    sla_hours = get_settings().claim_sla_hours
    deadline = now - timedelta(hours=sla_hours)
    rows = list(
        session.execute(select(m.RelationshipClaim).order_by(m.RelationshipClaim.updated_at.desc()).limit(1000))
        .scalars()
        .all()
    )
    if "admin" not in set(principal.roles):
        rows = [c for c in rows if _claim_in_governance_scope(session, principal, c)]
    stats = {
        "draft": 0,
        "pending_verification": 0,
        "overdue_pending": 0,
        "disputed": 0,
        "active": 0,
    }
    for c in rows:
        if c.status == ClaimStatus.DRAFT.value:
            stats["draft"] += 1
        elif c.status == ClaimStatus.PENDING_VERIFICATION.value:
            stats["pending_verification"] += 1
            if to_utc(c.updated_at) <= deadline:
                stats["overdue_pending"] += 1
        elif c.status == ClaimStatus.DISPUTED.value:
            stats["disputed"] += 1
        elif c.status == ClaimStatus.ACTIVE.value:
            stats["active"] += 1
    stats["sla_hours"] = sla_hours
    return stats


def _load_claim(session: Session, claim_id: str) -> m.RelationshipClaim:
    claim = session.execute(select(m.RelationshipClaim).where(m.RelationshipClaim.id == claim_id)).scalar_one_or_none()
    if claim is None:
        raise UnprocessableEntityError("claim not found")
    return claim


def claim_readiness(claim: m.RelationshipClaim, predicate: m.Predicate, *, at: datetime, purpose: str) -> dict:
    """共享判定器：readiness/图谱/State 一致；label ACTIVE 不充分证明可用。"""
    at = to_utc(at)
    reasons: list[str] = []
    if claim.status != ClaimStatus.ACTIVE.value:
        reasons.append("not_active")
    if predicate.requires_evidence and not claim.evidence_id:
        reasons.append("missing_evidence")
    if claim.valid_from is not None and at < to_utc(claim.valid_from):
        reasons.append("not_yet_effective")
    if claim.valid_to is not None and at >= to_utc(claim.valid_to):
        reasons.append("expired")
    if claim.known_to is not None:
        reasons.append("superseded_or_retracted")
    if predicate.sensitivity == "sensitive" and purpose not in {"family_governance", "kyc_ubo", "risk", "all"}:
        reasons.append("purpose_not_allowed")
    return {"ready": not reasons, "reasons": reasons}


def _claim_known_active_at(claim: m.RelationshipClaim, known_at: datetime) -> bool:
    """关系双时态：按系统获知时间裁决主张可见性。

    - known_from 晚于 known_at：当时尚未获知，不显示；
    - known_to 不晚于 known_at：当时已被撤回/遮蔽，不显示；
    - verified_at 晚于 known_at：当时尚未核验生效，不显示；
    - 从未核验且当前非 ACTIVE（如 DRAFT/PENDING）：回放不放大治理状态。
    - （S-GRAPH-REJECTED-KNOWNAT）：REJECTED 主张从未
      生效（区别于 RETRACTED 的生效后撤回）——任何 known_at 时点都不回放，
      不因驳回时间晚于回放时点把被驳回归入可用图谱。
    当前撤权/访问范围始终按当前时点裁决（graph_view 入口门卫），
    历史回放只影响主张数据本身，不回滚权限。
    """
    if claim.status == ClaimStatus.REJECTED.value:
        return False
    if to_utc(claim.known_from) > known_at:
        return False
    if claim.known_to is not None and to_utc(claim.known_to) <= known_at:
        return False
    if claim.verified_at is not None and to_utc(claim.verified_at) > known_at:
        return False
    if claim.verified_at is None and claim.status != ClaimStatus.ACTIVE.value:
        return False
    return True


def claim_privacy_allowed(principal: PrincipalContext, claim: m.RelationshipClaim) -> bool:
    """关系主张（边）级隐私裁决
    （graph_view 与 equity 两个消费者共享同一合同）。

    评审反例（local_boundaries ）：
    根与后代节点都可读，但边 owner=rm_else、share_with=[rm_else]、
    sensitivity=high——graph_view 仍把该私有边返回进 edges。节点可读
    ≠ 关系主张可读；图谱消费者必须与股权消费者同口径按
    claim.owner/share_with/sensitivity 实时裁决。

    裁决口径（与 check_customer_access 的 owner_scope 维度一致）：
    - admin：治理角色全量（治理审计口径）；
    - 主张 owner 在调用者 owner_scope（含本人 book/团队范围）→ 可读；
    - 显式共享：调用者在 share_with 列表 → 可读；
    - 其余（owner 范围外且未共享）：私有主张，高敏/低敏一律拒绝
      （不因端点可读而暴露他人私有主张，也不因角色标签/租户默认值
      扩权——lead 同口径，不按缺失 tenant 字段默认值放行）。
    """
    roles = set(principal.roles)
    if "admin" in roles:
        return True
    owner = str(claim.owner or "")
    share_with = set(claim.share_with or [])
    if owner in principal.owner_scope or owner == principal.actor_id:
        return True
    if principal.actor_id in share_with:
        return True
    return False


def graph_view(
    session: Session,
    *,
    principal: PrincipalContext,
    subject_id: str,
    view: str = "customer_service",
    at: datetime | None = None,
    known_at: datetime | None = None,
    now: datetime,
    mask_sensitive: bool = False,
    max_depth: int = 2,
    node_limit: int = 200,
    predicate_filter: list[str] | None = None,
) -> dict:
    at = to_utc(at) if at else to_utc(now)
    known = to_utc(known_at) if known_at else None
    # 层级与节点上限约束（1~MAX_GRAPH_DEPTH 层；节点 1~node_limit 上限）
    max_depth = max(1, min(int(max_depth), MAX_GRAPH_DEPTH))
    node_limit = max(1, min(int(node_limit), MAX_GRAPH_NODES))
    subj = session.execute(select(m.Subject).where(m.Subject.id == subject_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("subject not found")
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
    )
    if not decision.allow:
        raise ForbiddenError("graph access denied")

    predicates = {p.predicate: p for p in session.execute(select(m.Predicate)).scalars().all()}
    pred_filter = {p for p in (predicate_filter or []) if p}
    # 关系类型过滤（目录外类型如实拒绝，不静默吞）
    if pred_filter:
        unknown = pred_filter - set(predicates)
        if unknown:
            raise UnprocessableEntityError(f"unknown predicates in filter: {sorted(unknown)}")

    def _claim_visible(claim: m.RelationshipClaim, pred: m.Predicate) -> bool:
        if known is not None:
            # known_at 回放——按系统获知时间裁决，业务有效期仍在
            # at 口径下裁决；敏感谓词用途门与当前时点一致。
            if not _claim_known_active_at(claim, known):
                return False
            if pred.sensitivity == "sensitive" and principal.purpose not in {
                "family_governance",
                "kyc_ubo",
                "risk",
                "all",
            }:
                return False
            if claim.valid_from is not None and at < to_utc(claim.valid_from):
                return False
            if claim.valid_to is not None and at >= to_utc(claim.valid_to):
                return False
        else:
            readiness = claim_readiness(claim, pred, at=at, purpose=principal.purpose)
            if not readiness["ready"]:
                return False
        return True

    nodes: dict[str, dict] = {}
    edges: list[dict] = []
    # 稳定边身份去重——同一 claim id 从另一端点
    # 再遍历（深度 2 双向可达）不重复入列；counts.edges = 唯一关系数。
    seen_edge_ids: set[str] = set()
    hidden = 0
    truncated = False
    # 按节点计数截断（过滤后集合同源计数）——超出 node_limit 时
    # truncated=True，前端提示"结果已截断，请缩小时点/过滤条件"。
    filtered_total = 0

    def _node(node_id: str, label: str, ntype: str) -> None:
        nodes.setdefault(node_id, {"id": node_id, "label": label, "type": ntype})

    _node(subject_id, subj.display_name, subj.subject_type)

    # BFS 逐层扩展到 max_depth；每层只取上一层新节点的直接关系。
    # 访问裁决与既有语义一致（当前时点授权/撤权不被历史回放绕过）。
    frontier = [subject_id]
    visited_subjects: set[str] = {subject_id}
    for _depth in range(max_depth):
        if not frontier:
            break
        next_frontier: list[str] = []
        claims = (
            session.execute(
                select(m.RelationshipClaim).where(
                    (m.RelationshipClaim.subject_id.in_(frontier)) | (m.RelationshipClaim.object_id.in_(frontier))
                )
            )
            .scalars()
            .all()
        )
        for claim in claims:
            pred = predicates.get(claim.predicate)
            if pred is None:
                continue
            if pred_filter and claim.predicate not in pred_filter:
                continue
            if not _claim_visible(claim, pred):
                continue
            # 边级隐私裁决——与 equity 同口径共享合同，
            # 私有主张（owner 范围外且未共享）不入图不入 frontier（不因
            # 节点可读而暴露他人私有关系主张）。
            if not claim_privacy_allowed(principal, claim):
                hidden += 1
                continue
            if mask_sensitive and pred.sensitivity in {"high", "sensitive"}:
                hidden += 1
                continue
            # 同一条 claim 只计一次（不同深度/端点遍历重复出现时跳过）
            if claim.id in seen_edge_ids:
                continue
            other_id = claim.object_id if claim.subject_id in frontier else claim.subject_id
            other = session.execute(select(m.Subject).where(m.Subject.id == other_id)).scalar_one_or_none()
            if other is None:
                continue
            # 逐跳授权裁剪——BFS 后代节点每跳都按
            # 当前调用者 book/org/视图实时裁决；范围外节点不入图不扩 frontier
            # （不因入口根主体已放行而让穿透后代扩权；hidden 如实计数）。
            hop_decision = check_customer_access(
                principal,
                customer_owner=other.owner,
                customer_org=other.org,
                view=view,
                purpose=principal.purpose,
            )
            if not hop_decision.allow:
                hidden += 1
                continue
            filtered_total += 1
            if len(nodes) >= node_limit:
                truncated = True
                continue
            _node(other.id, other.display_name, other.subject_type)
            seen_edge_ids.add(claim.id)
            edges.append(
                {
                    "id": claim.id,
                    "source": claim.subject_id,
                    "target": claim.object_id,
                    "predicate": claim.predicate,
                    "label": pred.label_cn,
                    "status": claim.status,
                    "information_class": claim.information_class,
                    "valid_from": claim.valid_from.isoformat() if claim.valid_from else None,
                    "valid_to": claim.valid_to.isoformat() if claim.valid_to else None,
                    "known_from": claim.known_from.isoformat(),
                    "supersedes": claim.supersedes_id,
                }
            )
            if other.id not in visited_subjects:
                visited_subjects.add(other.id)
                next_frontier.append(other.id)
        frontier = next_frontier

    return {
        "view": view,
        "as_of": at.isoformat(),
        "known_at": known.isoformat() if known else None,
        "nodes": list(nodes.values()),
        "edges": edges,
        "hidden_restricted": hidden,
        "truncated": truncated,
        "node_limit": node_limit,
        "max_depth": max_depth,
        "counts": {
            "nodes": len(nodes),
            "edges": len(edges),
            "filtered_edges_total": filtered_total,
            "hidden_restricted": hidden,
        },
        "filters": {
            "predicate": sorted(pred_filter) if pred_filter else None,
            "max_depth": max_depth,
            "node_limit": node_limit,
        },
    }


def wealth_metrics(session: Session, *, principal: PrincipalContext, subject_id: str) -> dict:
    """本人 AUM / 授权家庭可视 AUM / 企业权益估值 / 风险敞口 分别展示。

    统一走 check_customer_access 门卫：不换出口扩权）；家庭成员 AUM
    经 evaluate_consent 四维裁决（recipient/purpose/窗口），不再宽松 SQL 筛
    status=granted：最新 revoked/过期遮蔽旧 grant）。
    """
    from datetime import UTC
    from datetime import datetime as _dt

    from app.security.consent import evaluate_consent

    subj = session.execute(select(m.Subject).where(m.Subject.id == subject_id)).scalar_one_or_none()
    if subj is None:
        raise NotFoundError()

    # 所有出口复用同一门卫；视图按访问目的匹配（/D-FAMILY-POSITIVE）：
    # family_governance→family、kyc_ubo→kyc、risk→risk，其余默认 customer_service；
    # 审计角色仍使用 audit 视图。修复合法家庭治理目的查询被 view-purpose 不匹配误拒。
    if "audit" in principal.roles and not (set(principal.roles) & {"rm", "lead", "admin"}):
        view = "audit"
    else:
        view = {
            "family_governance": "family",
            "kyc_ubo": "kyc",
            "risk": "risk",
        }.get(principal.purpose, "customer_service")
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view=view,
        purpose=principal.purpose,
    )
    if not decision.allow:
        raise ForbiddenError("wealth access denied")

    own = {
        "amount": str(subj.aum) if subj.aum is not None else None,
        "currency": subj.aum_currency,
        "data_date": subj.aum_data_date.isoformat() if subj.aum_data_date else None,
        "basis": "本人 AUM",
        "dedupe": True,
    }

    # 家庭可视 AUM：仅累计经授权的家庭成员，撤回立即退出汇总
    family_total: Decimal | None = Decimal(0)
    family_members: list[dict] = []
    family_claims = (
        session.execute(
            select(m.RelationshipClaim).where(
                m.RelationshipClaim.subject_id == subject_id,
                m.RelationshipClaim.predicate.in_(["spouse_of", "child_of", "father_of"]),
                m.RelationshipClaim.status == ClaimStatus.ACTIVE.value,
            )
        )
        .scalars()
        .all()
    )
    now = _dt.now(UTC)
    for claim in family_claims:
        member = session.execute(select(m.Subject).where(m.Subject.id == claim.object_id)).scalar_one_or_none()
        if member is None:
            continue
        # data_share/all 同意经共享裁决器（不是 SQL 筛 granted 行）。
        # 接收方=当前访问者，用途=访问者当前用途，四维+窗口由 evaluate_consent 统一判定。
        consents = session.execute(select(m.Consent).where(m.Consent.subject_id == claim.object_id)).scalars().all()
        consent_decision = evaluate_consent(
            consents,
            subject_id=claim.object_id,
            recipient=principal.actor_id,
            purpose=principal.purpose,
            # 家庭数据共享按 data_share 裁决，
            # care/marketing 授权不替代 data_share，营销撤回也不误伤家庭可视
            action_type="data_share",
            at=now,
        )
        if not consent_decision.allow:
            continue
        if member.aum is not None:
            family_total = (family_total or Decimal(0)) + member.aum
        family_members.append(
            {
                "subject_id": member.id,
                "name": member.display_name,
                "amount": str(member.aum) if member.aum is not None else None,
                "currency": member.aum_currency,
                "data_date": member.aum_data_date.isoformat() if member.aum_data_date else None,
                "consent_state": consent_decision.decision_state,
            }
        )
    if not family_members:
        family_total = None

    # 企业权益估值：注册资本不折算个人财富；未知估值不捏造
    equity = (
        session.execute(
            select(m.RelationshipClaim).where(
                m.RelationshipClaim.subject_id == subject_id,
                m.RelationshipClaim.predicate == "owns_equity_of",
                m.RelationshipClaim.status == ClaimStatus.ACTIVE.value,
            )
        )
        .scalars()
        .all()
    )
    holdings = [
        {
            "entity_id": c.object_id,
            "ratio": (c.qualifiers or {}).get("ratio"),
            "valuation": (c.qualifiers or {}).get("valuation"),
            "note": "企业权益估值与个人财富分开；未知显示 —",
        }
        for c in equity
    ]

    # 机会信号：当前有效意图（最新版本裁决，revoked 遮蔽）
    from app.services.actions import active_topics

    opp_topics = active_topics(session, subject_id, now)
    result = {
        "own_aum": own,
        "family_authorized_aum": {
            "amount": str(family_total) if family_total is not None else None,
            "currency": "CNY" if family_total is not None else None,
            "members": family_members,
            "basis": "经授权的家庭成员汇总",
        },
        "enterprise_equity": holdings,
        "risk_exposure": {
            "official_risk_level": subj.official_risk_level,
            "note": "风险敞口与财富口径分离",
        },
        "opportunity_signals": [{"topic": t, "has_currency_unit": False} for t in sorted(opp_topics)],
    }
    if decision.pruned_fields:
        result = redact_sensitive(result, decision.pruned_fields)
    elif ROLE_AUDITOR in set(principal.roles) and not (set(principal.roles) & {"rm", "lead", "admin"}):
        result = redact_sensitive(result, SENSITIVE_FIELDS)
    return result


# --- 谓词目录生命周期（注册 → 审批 → 退役） --------------- #


def register_predicate(
    session: Session,
    *,
    principal: PrincipalContext,
    predicate: str,
    label_cn: str,
    direction: str,
    inverse: str | None,
    allowed_subject_types: list[str],
    allowed_fields: list[str],
    sensitivity: str,
    requires_evidence: bool,
    requires_verification: bool,
    owner: str,
    ttl_hours: int | None,
    now: datetime,
) -> m.Predicate:
    """目录注册：登记为 candidate，不直接进入可用契约（审批后才生效）。"""
    roles = set(principal.roles)
    if not (roles & {"rm", "lead", "admin"}):
        raise ForbiddenError("predicate registration requires rm/lead/admin")
    predicate = (predicate or "").strip()
    if not predicate:
        raise UnprocessableEntityError("predicate name required")
    if sensitivity not in {"low", "medium", "high", "sensitive"}:
        raise UnprocessableEntityError("invalid sensitivity")
    if ttl_hours is not None and ttl_hours <= 0:
        raise UnprocessableEntityError("ttl_hours must be positive")
    existing = session.execute(select(m.Predicate).where(m.Predicate.predicate == predicate)).scalar_one_or_none()
    if existing is not None:
        raise ConflictError(f"predicate already registered: {predicate} (status={existing.status})", retry_safe=False)
    row = m.Predicate(
        id=new_id("pred"),
        predicate=predicate,
        label_cn=label_cn,
        direction=direction or "directed",
        inverse=inverse,
        allowed_subject_types=list(allowed_subject_types or []),
        allowed_fields=list(allowed_fields or []),
        sensitivity=sensitivity,
        requires_evidence=bool(requires_evidence),
        requires_verification=bool(requires_verification),
        version=1,
        status="candidate",
        owner=owner or principal.actor_id,
        ttl_hours=ttl_hours,
        approved_by="",
        created_at=to_utc(now),
    )
    session.add(row)
    audit(
        session, at=to_utc(now), actor=principal.actor_id, action="predicate.register", target=row.id, reason=predicate
    )
    session.flush()
    return row


def approve_predicate(
    session: Session, *, principal: PrincipalContext, predicate_id: str, now: datetime
) -> m.Predicate:
    """审批激活：candidate → active，记录审批人；仅 lead/admin。"""
    roles = set(principal.roles)
    if not (roles & {"lead", "admin"}):
        raise ForbiddenError("predicate approval requires lead or admin")
    row = _load_predicate_by_id(session, predicate_id)
    if row.status != "candidate":
        raise ConflictError(f"predicate in status {row.status} cannot be approved", retry_safe=False)
    row.status = "active"
    row.approved_by = principal.actor_id
    row.version += 1
    audit(
        session,
        at=to_utc(now),
        actor=principal.actor_id,
        action="predicate.approve",
        target=row.id,
        reason=row.predicate,
    )
    session.flush()
    return row


def retire_predicate(
    session: Session, *, principal: PrincipalContext, predicate_id: str, force: bool, now: datetime
) -> dict:
    """退役：active → retired，先做在用影响分析。

    存量 ACTIVE claim 不静默删除：无 force 时拒绝并返回影响面；
    force=True 退役后存量主张保留可读，但新主张被 create_claim 拒绝。
    """
    roles = set(principal.roles)
    if not (roles & {"lead", "admin"}):
        raise ForbiddenError("predicate retire requires lead or admin")
    row = _load_predicate_by_id(session, predicate_id)
    if row.status != "active":
        raise ConflictError(f"predicate in status {row.status} cannot be retired", retry_safe=False)
    active_claims = list(
        session.execute(
            select(m.RelationshipClaim).where(
                m.RelationshipClaim.predicate == row.predicate,
                m.RelationshipClaim.status == ClaimStatus.ACTIVE.value,
            )
        )
        .scalars()
        .all()
    )
    impact = {
        "active_claims": len(active_claims),
        "claim_ids": [c.id for c in active_claims][:20],
    }
    if active_claims and not force:
        raise ConflictError(
            f"predicate {row.predicate} has {len(active_claims)} active claims; "
            "retire requires force=true after impact review",
            retry_safe=False,
        )
    row.status = "retired"
    row.version += 1
    audit(
        session,
        at=to_utc(now),
        actor=principal.actor_id,
        action="predicate.retire",
        target=row.id,
        reason=row.predicate,
        context=impact,
    )
    session.flush()
    return {"predicate": row.predicate, "status": row.status, "impact": impact}
