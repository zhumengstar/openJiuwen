"""客户总览与 360。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends, Query
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.core.clock import iso_cn
from app.core.errors import NotFoundError
from app.db import models as m
from app.security.authz import check_customer_access, redact_sensitive
from app.security.principal import PrincipalContext
from app.services.actions import build_nba, list_actions
from app.services.customer_view import build_business_summary, build_timeline, score_explain
from app.services.relations import wealth_metrics
from app.services.state_service import load_customer, query_states

router = APIRouter()


@router.get("/api/customers")
def list_customers(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    q: str | None = Query(default=None),
) -> dict:
    rows = session.execute(select(m.Subject).where(m.Subject.subject_type == "PERSON")).scalars().all()
    items = []
    for subj in rows:
        decision = check_customer_access(
            principal,
            customer_owner=subj.owner,
            customer_org=subj.org,
            view="customer_service",
            purpose=principal.purpose,
        )
        if not decision.allow:
            continue
        if q and q not in subj.display_name and q not in subj.id:
            continue
        entry = {
            "id": subj.id,
            "name": subj.display_name,
            "city": subj.city,
            "tier": subj.official_tier,
            "risk_level": subj.official_risk_level,
            "owner": subj.owner,
            "aum": str(subj.aum) if subj.aum is not None else None,
            "aum_currency": subj.aum_currency,
            "aum_data_date": iso_cn(subj.aum_data_date),
        }
        if decision.pruned_fields:
            entry = redact_sensitive(entry, decision.pruned_fields)
        items.append(entry)
    return {"total": len(items), "items": items, "scope": f"actor={principal.actor_id}"}


@router.get("/api/customers/{cid}")
def customer_360(
    cid: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    as_of: str | None = Query(default=None),
    include_history: bool = Query(default=False),
) -> dict:
    subj = load_customer(session, cid)
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view="customer_service", purpose=principal.purpose
    )
    if not decision.allow:
        raise NotFoundError()

    moment = _parse(as_of)
    states = query_states(
        session,
        principal=principal,
        customer_id=cid,
        view="customer_service",
        as_of=moment,
        include_history=include_history,
        now=datetime.now(UTC),
    )
    metrics = wealth_metrics(session, principal=principal, subject_id=cid)
    nba = build_nba(session, customer_id=cid, now=datetime.now(UTC))
    actions = [_action_brief(a) for a in list_actions(session, principal=principal, customer_id=cid)]
    relations = (
        session.execute(
            select(m.RelationshipClaim).where(
                (m.RelationshipClaim.subject_id == cid) | (m.RelationshipClaim.object_id == cid)
            )
        )
        .scalars()
        .all()
    )
    evidence = (
        session.execute(
            select(m.Evidence).where(m.Evidence.customer_id == cid).order_by(m.Evidence.created_at.desc()).limit(20)
        )
        .scalars()
        .all()
    )

    fact = {
        "id": subj.id,
        "name": subj.display_name,
        "city": subj.city,
        "risk_level": subj.official_risk_level,
        "tier": subj.official_tier,
        "owner": subj.owner,
        "gender": subj.gender,
    }
    if decision.pruned_fields:
        fact = redact_sensitive(fact, decision.pruned_fields)
    return {
        "fact": fact,
        "states": states.model_dump(),
        "relations": [
            {
                "id": r.id,
                "predicate": r.predicate,
                "subject_id": r.subject_id,
                "object_id": r.object_id,
                "status": r.status,
                "information_class": r.information_class,
                "valid_from": r.valid_from.isoformat() if r.valid_from else None,
                "valid_to": r.valid_to.isoformat() if r.valid_to else None,
            }
            for r in relations
        ],
        "metrics": metrics,
        "nba": nba,
        "actions": actions,
        "evidence": [
            {
                "id": e.id,
                "source": e.source_namespace,
                "quote": e.quote_text[:200],
                "occurred_at": e.occurred_at.isoformat() if e.occurred_at else None,
                "verified": e.verified,
            }
            for e in evidence
        ],
        "pruned": sorted(decision.pruned_fields),
    }


@router.get("/api/customers/{cid}/states")
def customer_states(
    cid: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    include_history: bool = Query(default=False),
    as_of: str | None = Query(default=None),
) -> dict:
    result = query_states(
        session,
        principal=principal,
        customer_id=cid,
        as_of=_parse(as_of),
        include_history=include_history,
        now=datetime.now(UTC),
    )
    return result.model_dump()


# ---- 360 业务呈现层投影 ---------------- #


@router.get("/api/customers/{cid}/summary")
def customer_summary(
    cid: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    as_of: str | None = Query(default=None),
) -> dict:
    """确定性业务摘要（summary_text + 逐条断言溯源）。LLM 只润色不生成事实。"""
    return build_business_summary(
        session, principal=principal, customer_id=cid, now=datetime.now(UTC), as_of=_parse(as_of)
    )


@router.get("/api/customers/{cid}/score")
def customer_score(
    cid: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    as_of: str | None = Query(default=None),
) -> dict:
    """评分因子分解（factors/missing_fields/as_of；缺值不默认 0）。"""
    return score_explain(session, principal=principal, customer_id=cid, now=datetime.now(UTC), as_of=_parse(as_of))


@router.get("/api/customers/{cid}/timeline")
def customer_timeline(
    cid: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    limit: int = Query(default=20, ge=1, le=100),
    cursor: str | None = Query(default=None),
) -> dict:
    """行为时间线（三时间保留/未知发生时间单列/游标分页）。"""
    return build_timeline(
        session, principal=principal, customer_id=cid, now=datetime.now(UTC), limit=limit, cursor=cursor
    )


def _action_brief(a: m.Action) -> dict:
    return {
        "id": a.id,
        "title": a.title,
        "status": a.status,
        "owner": a.owner,
        "drill": a.drill,
        "priority": a.priority,
        "due_at": a.due_at.isoformat() if a.due_at else None,
        "review_required": a.review_required,
        "basis_changed": a.basis_changed,
    }


def _parse(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
