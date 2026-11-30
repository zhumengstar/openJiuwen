"""行动中心入口。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.core.clock import to_utc
from app.core.errors import UnprocessableEntityError
from app.db import models as m
from app.schemas.dto import ActionCreate
from app.security.principal import PrincipalContext
from app.services.actions import (
    action_funnel_by_type,
    action_stats,
    assign_action,
    assist_action,
    build_nba,
    create_action,
    list_actions,
    record_outcome,
    sla_scan,
    transition_action,
)

router = APIRouter()


def _require_customer_access(session: Session, principal: PrincipalContext, customer_id: str) -> None:
    """行动域客户级出口（NBA/资格预检/结果回看）
    统一走 check_customer_access 门卫——先校验访问范围，再构建数据。"""
    from app.core.errors import ForbiddenError
    from app.security.authz import check_customer_access

    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    if subj is None:
        from app.core.errors import NotFoundError

        raise NotFoundError()
    roles = set(principal.roles)
    view = "audit" if "auditor" in roles and not (roles & {"rm", "lead", "admin"}) else "customer_service"
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
    )
    if not decision.allow:
        raise ForbiddenError(f"no access to customer ({decision.reason_code})")


@router.get("/api/actions")
def get_actions(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    status: str | None = None,
    owner: str | None = None,
    customer_id: str | None = None,
    overdue: bool | None = None,
) -> dict:
    now = datetime.now(UTC)
    rows = list_actions(
        session,
        principal=principal,
        status=status,
        owner=owner,
        customer_id=customer_id,
        overdue=overdue,
        now=now,
    )
    # 同意已撤回的待办行动在列表即给出可理解
    # 禁用原因——前端渲染前即可禁用"→已触达"等执行按钮；后端 transition
    # 时仍执行门禁重验（不因前端禁用放宽）。依据/资格/同意三类原因分开。
    from app.security.consent import evaluate_consent
    from app.services.actions import _basis_state_check

    items = []
    for a in rows:
        blocked_reason = ""
        if a.status == "pending":
            basis_ok, _ = _basis_state_check(session, a.customer_id, a.basis, now)
            consents = session.execute(select(m.Consent).where(m.Consent.subject_id == a.customer_id)).scalars().all()
            consent_decision = evaluate_consent(
                consents,
                subject_id=a.customer_id,
                recipient=a.recipient,
                purpose=a.purpose,
                action_type="marketing" if a.action_type in {"marketing", "outbound_marketing"} else "care",
                at=now,
            )
            if not basis_ok:
                blocked_reason = "依据已变化：行动依据的意图已撤回/过期，不能继续执行"
            elif not consent_decision.allow:
                blocked_reason = f"同意已撤回或不存在（{consent_decision.reason_code}）：恢复同意后才能触达"
        items.append(
            {
                "id": a.id,
                "customer_id": a.customer_id,
                "title": a.title,
                "action_type": a.action_type,
                "status": a.status,
                "owner": a.owner,
                "priority": a.priority,
                "drill": a.drill,
                "required": a.required,
                "alternatives": a.alternatives,
                "basis": a.basis,
                "product": a.product,
                "target_product": a.target_product,
                "policy_id": a.policy_id,
                "policy_version": a.policy_version,
                "threshold": str(a.threshold) if a.threshold is not None else None,
                "due_at": a.due_at.isoformat() if a.due_at else None,
                "sla_hours": a.sla_hours,
                # 超期标记——未终结且 due_at 已过（列表即时口径）
                "overdue": a.due_at is not None and a.status in ("pending", "contacted") and to_utc(a.due_at) < now,
                "review_required": a.review_required,
                "basis_changed": a.basis_changed,
                "revision": a.revision,
                # 可理解禁用原因（空=可正常执行）
                "blocked_reason": blocked_reason,
            }
        )
    return {"items": items}


@router.post("/api/actions/qualify")
def qualify(
    body: ActionCreate, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    """资格预检（不落库）。同一合同，公开入口一致。"""
    from decimal import Decimal

    from app.domain.policies import score_policy_from_row, select_active_policy
    from app.domain.qualification import evaluate_action_qualification
    from app.services.actions import active_topics, current_score

    now = datetime.now(UTC)
    # 预检也是客户状态出口，先过客户门卫再做资格判定。
    _require_customer_access(session, principal, body.customer_id)
    topics = active_topics(session, body.customer_id, now)
    sp = score_policy_from_row(
        select_active_policy(
            session.execute(select(m.RulePolicy).where(m.RulePolicy.kind == "score_gate")).scalars().all(), now
        )
    )
    observed = None
    for item in body.basis or []:
        if item.get("kind") == "metric" and item.get("observed_score") is not None:
            observed = Decimal(str(item["observed_score"]))
    result = evaluate_action_qualification(
        required=body.required,
        alternatives=body.alternatives,
        active_topics=topics,
        product=body.product,
        action_product=body.target_product or body.product,
        observed_score=observed,
        current_score=current_score(session, body.customer_id),
        threshold=Decimal(str(sp.threshold)),
        metric_required=any(item.get("kind") == "metric" for item in (body.basis or [])),
    )
    return result.as_dict()


@router.post("/api/actions")
def post_action(
    body: ActionCreate, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    action, qual = create_action(session, principal=principal, payload=body, now=datetime.now(UTC))
    return {"id": action.id, "status": action.status, "qualification": qual}


class AssignIn(BaseModel):
    owner: str


@router.post("/api/actions/{action_id}/assign")
def post_assign(
    action_id: str,
    body: AssignIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """行动分派——lead 在范围内改派负责人。"""
    action = assign_action(
        session, principal=principal, action_id=action_id, new_owner=body.owner, now=datetime.now(UTC)
    )
    return {"id": action.id, "owner": action.owner, "revision": action.revision}


@router.post("/api/actions/sla-scan")
def post_sla_scan(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    """SLA 升级扫描——超期未终结任务标记 review_required 并审计。"""
    return sla_scan(session, principal=principal, now=datetime.now(UTC))


class AssignBatchIn(BaseModel):
    # 治理队列批量分派——
    # 逐条结果合同（assigned/error 分列），每条独立事务提交，单条失败
    # 不回滚已成功条目；权限/范围/终态校验与单条分派完全同权（复用
    # assign_action 服务门卫，不因批量放松任何检查）。
    assignments: list[AssignBatchItem] = Field(min_length=1, max_length=100)


class AssignBatchItem(BaseModel):
    action_id: str
    owner: str


@router.post("/api/actions/assign-batch")
def post_assign_batch(
    body: AssignBatchIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    results: list[dict] = []
    assigned = failed = 0
    for item in body.assignments:
        try:
            action = assign_action(
                session, principal=principal, action_id=item.action_id, new_owner=item.owner, now=datetime.now(UTC)
            )
            session.commit()
            assigned += 1
            results.append({"action_id": action.id, "status": "assigned", "owner": action.owner})
        except Exception as exc:  # noqa: BLE001 —— 逐条结果合同：单条失败不终止整批
            session.rollback()
            failed += 1
            results.append(
                {"action_id": item.action_id, "status": "error", "error": type(exc).__name__, "message": str(exc)[:200]}
            )
    return {"total": len(body.assignments), "assigned": assigned, "failed": failed, "results": results}


@router.post("/api/actions/{action_id}/assist")
def post_assist(
    action_id: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    return assist_action(session, principal=principal, action_id=action_id, now=datetime.now(UTC))


class TransitionIn(BaseModel):
    to_status: str
    cancel_reason: str = ""
    # 乐观并发控制——携带读取时 revision，不匹配 409。
    expected_revision: int | None = None


@router.post("/api/actions/{action_id}/transition")
def post_transition(
    action_id: str,
    body: TransitionIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    action = transition_action(
        session,
        principal=principal,
        action_id=action_id,
        to_status=body.to_status,
        cancel_reason=body.cancel_reason,
        now=datetime.now(UTC),
        expected_revision=body.expected_revision,
    )
    return {"id": action.id, "status": action.status, "revision": action.revision}


class OutcomeIn(BaseModel):
    outcome_type: str
    idempotency_key: str
    source: str = "manual"
    occurred_at: datetime | None = None
    manual: bool = True
    evidence: dict = {}


@router.post("/api/actions/{action_id}/outcomes")
def post_outcome(
    action_id: str,
    body: OutcomeIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    outcome, created = record_outcome(
        session,
        principal=principal,
        action_id=action_id,
        outcome_type=body.outcome_type,
        idempotency_key=body.idempotency_key,
        source=body.source,
        occurred_at=body.occurred_at,
        manual=body.manual,
        evidence=body.evidence,
        now=datetime.now(UTC),
    )
    return {
        "outcome_id": outcome.id,
        "created": created,
        "duplicate": not created,
        "outcome_type": outcome.outcome_type,
        "manual": outcome.manual,
    }


@router.get("/api/actions/{action_id}/outcomes")
def get_outcomes(
    action_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """行动结果回看链——outcome 与状态迁移历史可追溯，不只"记录转化"单点。"""
    # 结果回看执行与 assist/
    # transition 相同的统一授权门卫（任务归属 ∩ 客户当前归属实时重验）。
    from app.services.actions import _require_action_governance

    action = session.execute(select(m.Action).where(m.Action.id == action_id)).scalar_one_or_none()
    if action is None:
        from app.core.errors import NotFoundError

        raise NotFoundError()
    _require_action_governance(session, principal, action)
    rows = (
        session.execute(select(m.Outcome).where(m.Outcome.action_id == action_id).order_by(m.Outcome.created_at.desc()))
        .scalars()
        .all()
    )
    return {
        "items": [
            {
                "id": row.id,
                "outcome_type": row.outcome_type,
                "source": row.source,
                "manual": row.manual,
                "occurred_at": row.occurred_at.isoformat() if row.occurred_at else None,
                "created_at": row.created_at.isoformat() if row.created_at else None,
                "idempotency_key": row.idempotency_key,
                # 反馈证据引用——
                # 回看"为什么这么记录"，不只 converted 字样
                "evidence": row.evidence or {},
            }
            for row in rows
        ]
    }


@router.get("/api/actions/{action_id}/history")
def get_action_history(
    action_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """行动迁移历史回读——
    create/assist/transition/assign/outcome.record 审计链（谁做、为什么、
    发生了什么）；权限与结果回看同一统一门卫。
    """
    from sqlalchemy import or_

    from app.core.errors import NotFoundError
    from app.services.actions import _require_action_governance

    action = session.execute(select(m.Action).where(m.Action.id == action_id)).scalar_one_or_none()
    if action is None:
        raise NotFoundError()
    _require_action_governance(session, principal, action)
    outcome_ids = [
        row for row in session.execute(select(m.Outcome.id).where(m.Outcome.action_id == action_id)).scalars().all()
    ]
    targets = [action_id, *outcome_ids]
    rows = (
        session.execute(
            select(m.AuditLog).where(or_(m.AuditLog.target.in_(targets))).order_by(m.AuditLog.at, m.AuditLog.id)
        )
        .scalars()
        .all()
    )
    return {
        "action_id": action_id,
        "items": [
            {
                "at": r.at.isoformat() if r.at else None,
                "actor": r.actor,
                "action": r.action,
                "target": r.target,
                "reason": r.reason,
                "version": r.version,
            }
            for r in rows
        ],
    }


@router.get("/api/actions/stats")
def stats(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal), drill: bool | None = None
) -> dict:
    return action_stats(session, drill=drill)


@router.get("/api/actions/funnel-by-type")
def funnel_by_type(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    drill: bool | None = None,
    window_days: int = 30,
    outcome_origin: str | None = None,
) -> dict:
    """按行动类型分组漏斗（窗口参数化；小样本隐藏比率）。

    outcome_origin 为第二独立维度（real/synthetic/unknown）——
    与 drill（正式/演练流程）正交，分别可筛选；非法值 400。
    """
    if outcome_origin is not None and outcome_origin not in {"real", "synthetic", "unknown"}:
        raise UnprocessableEntityError(f"outcome_origin must be one of real/synthetic/unknown, got {outcome_origin!r}")
    return action_funnel_by_type(
        session,
        principal=principal,
        drill=drill,
        window_days=window_days,
        now=datetime.now(UTC),
        outcome_origin=outcome_origin,
    )


@router.get("/api/customers/{cid}/nba")
def customer_nba(
    cid: str, session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)
) -> dict:
    # NBA 是客户级推荐出口，先过客户门卫再构建。
    _require_customer_access(session, principal, cid)
    return {"items": build_nba(session, customer_id=cid, now=datetime.now(UTC))}
