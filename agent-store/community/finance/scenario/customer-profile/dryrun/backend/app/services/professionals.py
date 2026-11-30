"""专业协作方治理与转介包准备。

核心合同：
- 协作方状态值及合法迁移冻结（pending→admitted→suspended/expired）；
- 转介包是受控披露工件：准入/资质/用途/案件/同意满足、冲突按政策处理
  才可准备；任何一项不满足 → 保留 missing_items 逐项可见，不出包；
- 输出最小必要字段 + 可验证引用/水印/到期；
- MVP 仅准备/预览，不自动发专家（外部交付另授权）；
- 无证据不让管理员一键通过（admission 需要 qualification_refs 非空）。
"""

from __future__ import annotations

import secrets
from datetime import UTC, datetime, timedelta

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import parse_iso, to_utc
from app.core.errors import ConflictError, ForbiddenError, NotFoundError, UnprocessableEntityError
from app.core.ids import new_id
from app.db import models as m
from app.security.authz import check_customer_access
from app.security.principal import ROLE_ADMIN, ROLE_LEAD, ROLE_RM, PrincipalContext
from app.services.audit import audit

# 协作方准入状态机（冻结）
ADMISSION_TRANSITIONS: dict[str, set[str]] = {
    "pending": {"admitted", "rejected"},
    "admitted": {"suspended"},
    "suspended": {"admitted"},
    "rejected": set(),
    "expired": set(),
}

PACK_TTL_HOURS = 72


def _valid_qualification_refs(refs: list[dict] | None) -> list[dict]:
    """资质引用必须含可核验 ID/名称与来源——
    [{}] / [{"valid_to": "..."}] 等无标识引用不构成证据（数组非空≠有引用）。"""
    out: list[dict] = []
    for q in refs or []:
        if not isinstance(q, dict):
            continue
        ident = str(q.get("ref_id") or q.get("name") or q.get("id") or "").strip()
        if not ident:
            continue
        out.append(q)
    return out


def _case_scope_matches(case_scope: str, case_ref: str) -> bool:
    """案件范围精确匹配——批准 CASE-100 不放行 CASE-10
    （子串包含不是案件 ID 匹配）。case_scope 为逗号/分号分隔的精确 ID 列表；
    空表示不限。"""
    if not case_scope:
        return True
    for token in case_scope.replace(";", ",").split(","):
        if token.strip() == case_ref:
            return True
    return False


# 用途 → 合法视图映射（遵循 VIEW_PURPOSE_MATRIX，不绕过用途限定）
_PURPOSE_TO_VIEW: dict[str, str] = {
    "family_governance": "family",
    "customer_service": "customer_service",
    "enterprise_service": "enterprise",
    "kyc_ubo": "kyc",
    "risk": "risk",
}


def _view_for_purpose(purpose: str) -> str:
    view = _PURPOSE_TO_VIEW.get(purpose or "customer_service")
    if view is None:
        raise UnprocessableEntityError(f"purpose not allowed for referral pack: {purpose}")
    return view


def _require_business_role(principal: PrincipalContext) -> None:
    roles = set(principal.roles)
    if not (roles & {ROLE_RM, ROLE_LEAD, ROLE_ADMIN}):
        raise ForbiddenError("role cannot manage professional parties")


def _require_admin_or_lead(principal: PrincipalContext) -> None:
    roles = set(principal.roles)
    if not (roles & {ROLE_LEAD, ROLE_ADMIN}):
        raise ForbiddenError("admission decision requires lead or admin")


def _load_party(session: Session, party_id: str) -> m.ProfessionalParty:
    row = session.execute(
        select(m.ProfessionalParty).where(m.ProfessionalParty.party_id == party_id)
    ).scalar_one_or_none()
    if row is None:
        raise NotFoundError()
    return row


# ---- 协作方治理 -------------------------------------------------------------- #


def create_party(
    session: Session,
    *,
    principal: PrincipalContext,
    name: str,
    profession: str,
    qualification_refs: list[dict] | None,
    case_scope: str,
    purpose: str,
    now: datetime,
) -> m.ProfessionalParty:
    now = to_utc(now)
    _require_business_role(principal)
    if not name or not profession:
        raise UnprocessableEntityError("name and profession required")
    party_id = f"pp_{secrets.token_hex(6)}"
    row = m.ProfessionalParty(
        id=new_id("pp"),
        party_id=party_id,
        name=name,
        profession=profession,
        qualification_refs=list(qualification_refs or []),
        admission_status="pending",
        conflict_status="none",
        case_scope=case_scope,
        purpose=purpose,
        revision=1,
        created_at=now,
        updated_at=now,
    )
    session.add(row)
    audit(session, at=now, actor=principal.actor_id, action="party.create", target=row.party_id, reason=profession)
    session.flush()
    return row


def decide_admission(
    session: Session,
    *,
    principal: PrincipalContext,
    party_id: str,
    to_status: str,
    valid_months: int = 12,
    reviewer_note: str,
    now: datetime,
) -> m.ProfessionalParty:
    """准入裁决：admitted 必须有资质引用（无证据不让管理员一键通过）。"""
    now = to_utc(now)
    _require_admin_or_lead(principal)
    row = _load_party(session, party_id)
    if to_status not in ADMISSION_TRANSITIONS.get(row.admission_status, set()):
        raise ConflictError(f"illegal admission transition {row.admission_status} -> {to_status}", retry_safe=False)
    if to_status == "admitted":
        # 无证据不让管理员一键通过——资质引用必须含可核验标识，
        # [{}] 空对象不构成证据。
        if not _valid_qualification_refs(row.qualification_refs):
            raise UnprocessableEntityError("admission requires verifiable qualification_refs (no evidence no approval)")
        if not reviewer_note:
            raise UnprocessableEntityError("admission requires reviewer note")
        row.admission_valid_to = now + timedelta(days=max(1, valid_months) * 30)
        row.reviewer = principal.actor_id
    row.admission_status = to_status
    row.revision += 1
    row.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="party.admission",
        target=row.party_id,
        reason=f"{to_status}:{reviewer_note[:160]}",
    )
    session.flush()
    return row


def set_conflict(
    session: Session,
    *,
    principal: PrincipalContext,
    party_id: str,
    conflict_status: str,
    now: datetime,
) -> m.ProfessionalParty:
    now = to_utc(now)
    _require_admin_or_lead(principal)
    if conflict_status not in {"none", "pending_review", "conflicted"}:
        raise UnprocessableEntityError("unknown conflict status")
    row = _load_party(session, party_id)
    row.conflict_status = conflict_status
    row.revision += 1
    row.updated_at = now
    audit(
        session, at=now, actor=principal.actor_id, action="party.conflict", target=row.party_id, reason=conflict_status
    )
    session.flush()
    return row


def list_parties(session: Session, *, principal: PrincipalContext) -> list[m.ProfessionalParty]:
    _require_business_role(principal)
    return list(
        session.execute(select(m.ProfessionalParty).order_by(m.ProfessionalParty.created_at.desc())).scalars().all()
    )


# ---- 转介包准备（受控披露工件） ---------------------------------------------- #


def prepare_referral_pack(
    session: Session,
    *,
    principal: PrincipalContext,
    party_id: str,
    customer_id: str,
    case_ref: str,
    purpose: str,
    now: datetime,
) -> dict:
    """准备转介包：准入/资质/用途/案件/同意逐项检查；不满足不出包（missing_items 逐项可见）。

    MVP：仅准备/预览，不自动发专家；成功时输出最小必要字段+水印/到期。
    """
    now = to_utc(now)
    _require_business_role(principal)
    party = _load_party(session, party_id)
    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    if subj is None:
        raise NotFoundError()
    # 客户门卫：范围外客户不能出包（视图随用途动态映射，不绕过用途限定）
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view=_view_for_purpose(purpose),
        purpose=purpose,
    )
    if not decision.allow:
        raise ForbiddenError(f"no access to customer ({decision.reason_code})")

    checks: dict = {}
    missing: list[str] = []
    # 1. 准入状态
    checks["admission_ok"] = party.admission_status == "admitted"
    if not checks["admission_ok"]:
        missing.append(f"协作方未准入（当前 {party.admission_status}）")
    # 2. 准入有效期
    checks["admission_valid"] = party.admission_valid_to is not None and now < to_utc(party.admission_valid_to)
    if party.admission_status == "admitted" and not checks["admission_valid"]:
        missing.append("协作方准入已过期")
    # 3. 资质有效期（可核验引用中任一在有效期内；valid_to 为 ISO 字符串）
    # 先过滤无标识引用（[{}] 不构成证据），再验窗口。
    valid_q = [
        q
        for q in _valid_qualification_refs(party.qualification_refs)
        if not q.get("valid_to") or now < parse_iso(str(q["valid_to"]))
    ]
    checks["qualification_valid"] = len(valid_q) > 0
    if not checks["qualification_valid"]:
        missing.append("无有效期内资质引用（引用须含可核验 ref_id/name）")
    # 4. 用途匹配（用途与协作方准入用途不一致 → 不出包）
    checks["purpose_ok"] = (purpose or "") == (party.purpose or purpose)
    if not checks["purpose_ok"]:
        missing.append(f"用途不匹配（协作方准入用途 {party.purpose or '(不限)'}，本次 {purpose}）")
    # 5. 案件范围：精确 ID 匹配，子串包含不放行）
    checks["case_scope_ok"] = _case_scope_matches(party.case_scope or "", case_ref)
    if not checks["case_scope_ok"]:
        missing.append(f"案件 {case_ref} 不在协作方 case_scope 内（精确匹配）")
    # 6. 冲突状态
    checks["conflict_ok"] = party.conflict_status == "none"
    if party.conflict_status == "pending_review":
        missing.append("协作方冲突待澄清")
    elif party.conflict_status == "conflicted":
        missing.append("协作方存在冲突（按政策处理后方可用）")
    # 7. 同意（data_share 范围）
    consents = session.execute(select(m.Consent).where(m.Consent.subject_id == customer_id)).scalars().all()
    from app.security.consent import evaluate_consent

    consent_decision = evaluate_consent(
        consents,
        subject_id=customer_id,
        recipient=party_id,
        purpose=purpose,
        action_type="data_share",
        at=now,
    )
    checks["consent"] = consent_decision.as_dict()
    checks["consent_ok"] = consent_decision.allow
    if not consent_decision.allow:
        missing.append(f"客户数据共享同意未满足（{consent_decision.reason_code}）")

    passed = all(
        [
            checks["admission_ok"],
            checks["admission_valid"],
            checks["qualification_valid"],
            checks["purpose_ok"],
            checks["case_scope_ok"],
            checks["conflict_ok"],
            checks["consent_ok"],
        ]
    )

    if not passed:
        # 不满足不出包：仅记录检查结果与缺项，不生成 pack_content
        row = m.ReferralPack(
            id=new_id("rpk"),
            party_id=party_id,
            customer_id=customer_id,
            case_ref=case_ref,
            purpose=purpose,
            status="prepared",
            pack_content={},
            checks={**checks, "passed": False, "checked_at": now.isoformat()},
            watermark="",
            expires_at=None,
            missing_items=missing,
            created_by=principal.actor_id,
            created_at=now,
            updated_at=now,
        )
        session.add(row)
        audit(
            session,
            at=now,
            actor=principal.actor_id,
            action="referral.prepare_blocked",
            target=row.id,
            reason=";".join(missing)[:200],
        )
        session.flush()
        return {"prepared": False, "missing_items": missing, "checks": checks, "pack_id": row.id}

    # 满足 → 最小必要字段 + 水印/到期
    watermark = f"wm_{secrets.token_hex(8)}"
    expires_at = now + timedelta(hours=PACK_TTL_HOURS)
    # 最小必要字段：不含全量画像、联系方式等，只有转介必需
    pack_content = {
        "customer_display_name": subj.display_name,
        "case_ref": case_ref,
        "purpose": purpose,
        "profession": party.profession,
        "referral_reason_refs": [c["consent_id"] for c in [checks["consent"]] if c.get("consent_id")],
        "note": "最小必要披露：资产规模、评分与意图详情不在包内，详情由客户经理口头沟通",
    }
    row = m.ReferralPack(
        id=new_id("rpk"),
        party_id=party_id,
        customer_id=customer_id,
        case_ref=case_ref,
        purpose=purpose,
        status="prepared",
        pack_content=pack_content,
        checks={**checks, "passed": True, "checked_at": now.isoformat()},
        watermark=watermark,
        expires_at=expires_at,
        missing_items=[],
        created_by=principal.actor_id,
        created_at=now,
        updated_at=now,
    )
    session.add(row)
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="referral.prepare",
        target=row.id,
        reason="checks_passed_preview_only",
    )
    session.flush()
    return {
        "prepared": True,
        "pack_id": row.id,
        "pack_content": pack_content,
        "watermark": watermark,
        "expires_at": expires_at.isoformat(),
        "missing_items": [],
        "checks": checks,
        "note": "MVP 仅准备/预览，不自动发送外部专家（外部交付另授权）",
    }


def party_to_dict(row: m.ProfessionalParty) -> dict:
    return {
        "id": row.id,
        "party_id": row.party_id,
        "name": row.name,
        "profession": row.profession,
        "qualification_refs": row.qualification_refs or [],
        "admission_status": row.admission_status,
        "admission_valid_to": row.admission_valid_to.isoformat() if row.admission_valid_to else None,
        "conflict_status": row.conflict_status,
        "case_scope": row.case_scope,
        "purpose": row.purpose,
        "reviewer": row.reviewer,
        "revision": row.revision,
    }


def pack_to_dict(row: m.ReferralPack) -> dict:
    return {
        "id": row.id,
        "party_id": row.party_id,
        "customer_id": row.customer_id,
        "case_ref": row.case_ref,
        "purpose": row.purpose,
        "status": row.status,
        "pack_content": row.pack_content or {},
        "checks": row.checks or {},
        "watermark": row.watermark,
        "expires_at": row.expires_at.isoformat() if row.expires_at else None,
        "missing_items": row.missing_items or [],
        "created_at": row.created_at.isoformat() if row.created_at else None,
    }


def _recheck_pack_now(session: Session, *, row: m.ReferralPack, now: datetime) -> tuple[bool, list[str]]:
    """旧包读取重验——列表/预览出口不返回已失效
    包内容。按当前准入、冲突、用途/案件、同意与有效期逐项重验：
    任一失效 → invalid（历史行保留审计身份，pack_content 不再作为可披露
    工件返回）。"""
    invalid_reasons: list[str] = []
    # 自身到期
    if row.expires_at is not None and now >= to_utc(row.expires_at):
        invalid_reasons.append("pack_expired")
    # 本就是未通过预检的包（无内容可披露）
    if not (row.checks or {}).get("passed"):
        invalid_reasons.append("precheck_not_passed")
    party = session.execute(
        select(m.ProfessionalParty).where(m.ProfessionalParty.party_id == row.party_id)
    ).scalar_one_or_none()
    if party is None:
        invalid_reasons.append("party_not_found")
        return (len(invalid_reasons) == 0), invalid_reasons
    # 当前准入与窗口
    if party.admission_status != "admitted":
        invalid_reasons.append(f"admission_{party.admission_status}")
    elif party.admission_valid_to is None or now >= to_utc(party.admission_valid_to):
        invalid_reasons.append("admission_expired")
    # 当前冲突
    if party.conflict_status != "none":
        invalid_reasons.append(f"conflict_{party.conflict_status}")
    # 当前资质（可核验引用仍有效）
    valid_q = [
        q
        for q in _valid_qualification_refs(party.qualification_refs)
        if not q.get("valid_to") or now < parse_iso(str(q["valid_to"]))
    ]
    if not valid_q:
        invalid_reasons.append("qualification_invalid")
    # 案件范围仍精确匹配
    if not _case_scope_matches(party.case_scope or "", row.case_ref):
        invalid_reasons.append("case_out_of_scope")
    # 当前 data_share 同意
    from app.security.consent import evaluate_consent

    consents = session.execute(select(m.Consent).where(m.Consent.subject_id == row.customer_id)).scalars().all()
    decision = evaluate_consent(
        consents,
        subject_id=row.customer_id,
        recipient=row.party_id,
        purpose=row.purpose,
        action_type="data_share",
        at=now,
    )
    if not decision.allow:
        invalid_reasons.append(f"consent_{decision.reason_code}")
    return (len(invalid_reasons) == 0), invalid_reasons


def _pack_to_dict_rechecked(session: Session, row: m.ReferralPack, *, now: datetime) -> dict:
    """列表出口投影：失效包脱敏（只保留审计身份，不返回 pack_content）。"""
    ok, reasons = _recheck_pack_now(session, row=row, now=now)
    out = pack_to_dict(row)
    if ok:
        out["still_valid"] = True
        out["recheck"] = {"passed": True, "checked_at": now.isoformat()}
        return out
    out["still_valid"] = False
    out["status"] = "invalidated"
    out["pack_content"] = {}
    out["watermark"] = ""
    out["recheck"] = {"passed": False, "reasons": reasons, "checked_at": now.isoformat()}
    return out


def list_packs(session: Session, *, principal: PrincipalContext, customer_id: str | None = None) -> list[dict]:
    """列表按当前授权过滤后，每包重验当前准入/冲突/用途/案件/同意/
    有效期；失效包脱敏返回（历史审计身份保留，内容不再披露）。
    """
    now = to_utc(datetime.now(UTC))
    _require_business_role(principal)
    q = select(m.ReferralPack).order_by(m.ReferralPack.created_at.desc()).limit(200)
    if customer_id:
        q = q.where(m.ReferralPack.customer_id == customer_id)
    rows = list(session.execute(q).scalars().all())
    # 客户门卫逐行过滤：范围外客户的包不可见
    out: list[dict] = []
    for row in rows:
        subj = session.execute(select(m.Subject).where(m.Subject.id == row.customer_id)).scalar_one_or_none()
        if subj is None:
            continue
        decision = check_customer_access(
            principal,
            customer_owner=subj.owner,
            customer_org=subj.org,
            view=_view_for_purpose(row.purpose),
            purpose=row.purpose,
        )
        if decision.allow:
            out.append(_pack_to_dict_rechecked(session, row, now=now))
    return out
