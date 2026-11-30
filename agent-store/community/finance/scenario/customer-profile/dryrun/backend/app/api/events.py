"""事件与纪要接入。"""

from __future__ import annotations

from datetime import UTC, datetime
from decimal import Decimal

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict, Field, field_validator
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.core.errors import UnprocessableEntityError
from app.db import models as m
from app.security.authz import check_customer_access
from app.security.principal import PrincipalContext
from app.services.ingest import ALLOWED_EVENT_TYPES, ingest_event
from app.services.recompute import run_worker

router = APIRouter()

# 金额/产品字段适用的事件类型（结构化交易类）；其他类型静默忽略
AMOUNT_EVENT_TYPES = {"purchase", "redeem", "transfer_in", "transfer_out"}


class EventIn(BaseModel):
    # （SCHEMA-01）：公开输入顶层字段严格——
    # 未声明字段（如安全 scope 类字段）422 拒绝，不静默吞掉。
    model_config = ConfigDict(extra="forbid")
    customer_id: str
    source_namespace: str = Field(min_length=1, max_length=64)
    source_event_id: str | None = None
    event_type: str = Field(default="conversation", max_length=48)
    raw_text: str = Field(default="", max_length=20000)
    payload: dict = Field(default_factory=dict)
    occurred_at: datetime | None = None
    channel: str = ""
    marketing_flag: bool = False
    # 按事件类型匹配的结构化字段——
    # 交易类（purchase/redeem/transfer_in/transfer_out）建议填写；
    # 其他类型静默忽略不报错（向后兼容，旧载荷不受影响）。
    amount: Decimal | None = None
    currency: str = Field(default="", max_length=8)
    product: str = Field(default="", max_length=64)

    @field_validator("amount", mode="before")
    @classmethod
    def _amount_not_bool(cls, v):
        if isinstance(v, bool):
            raise ValueError("amount must be a number, not boolean")
        return v


@router.post("/api/events")
def create_event(
    body: EventIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    process_now: bool = True,
) -> dict:
    subj = session.execute(select(m.Subject).where(m.Subject.id == body.customer_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("unknown customer")
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view="customer_service", purpose=principal.purpose
    )
    if not decision.allow:
        raise UnprocessableEntityError("no access to customer")

    # 按事件类型匹配的结构化字段并入 payload（交易类才采纳金额/币种；
    # 其他类型静默忽略不报错，向后兼容）。amount 非正数对交易类拒绝。
    payload = dict(body.payload or {})
    if body.event_type in AMOUNT_EVENT_TYPES:
        if body.amount is not None and body.amount <= 0:
            raise UnprocessableEntityError("amount must be positive for transaction events")
        if body.amount is not None:
            payload["amount"] = str(body.amount)
        if body.currency:
            payload["currency"] = body.currency
        if body.product:
            payload["product"] = body.product
    elif body.amount is not None or body.currency or body.product:
        # 非交易类提交了金额/产品字段：说明忽略原因（不报错，可观察）
        payload.setdefault("ignored_structured_fields", True)

    # 事件前 State 快照（结果面板"原 State → 新 State"对照）
    before_states = _current_state_briefs(session, body.customer_id)

    now = datetime.now(UTC)
    result = ingest_event(
        session,
        principal=principal,
        customer_id=body.customer_id,
        source_namespace=body.source_namespace,
        source_event_id=body.source_event_id,
        event_type=body.event_type,
        raw_text=body.raw_text,
        payload=payload,
        occurred_at=body.occurred_at,
        channel=body.channel,
        marketing_flag=body.marketing_flag,
        now=now,
    )
    # 真实入口计数（重复重放不重复计数，仅首次接收计 ingest_ok）
    from app.services.metrics import M_INGEST, incr

    if not result.duplicate:
        incr(session, M_INGEST, now=now)
    session.commit()
    processed: list = []
    if process_now:
        processed = run_worker(session, datetime.now(UTC), limit=5)
        session.expire_all()
    ev = session.execute(select(m.Event).where(m.Event.id == result.event_id)).scalar_one()
    # 返回真实处理结果（发布状态数/裁决数），前端不虚称"画像已刷新"
    outcome = next(
        (cand for cand in processed if cand.job_id and cand.job_id == _job_id_for(session, result.event_id)),
        None,
    )

    # 事件后 State 对照 + 变化说明（accepted/recompute 分离展示）
    after_states = _current_state_briefs(session, body.customer_id)
    state_changes = _state_change_briefs(before_states, after_states, ev.recompute_status, result.duplicate)

    return {
        "event_id": result.event_id,
        "accepted_source_id": result.accepted_source_id,
        "duplicate": result.duplicate,
        "recompute_status": ev.recompute_status,
        "retry_safe": result.retry_safe,
        "published_states": outcome.published_states if outcome else None,
        "decisions": outcome.decisions if outcome else None,
        "state_changes": state_changes,
    }


class EventBatchIn(BaseModel):
    # 受控批量接入——
    # 数量上限（100）+ 逐条结果合同（accepted/duplicate/conflict/error 分列，
    # 不因单条失败吞掉整批或虚称全成功）。每条独立事务提交：失败条目不
    # 回滚已成功条目（逐条结果如实可见）；单条 payload 复用 EventIn 严格
    # schema（extra=forbid、类型/长度校验同单条入口）。
    events: list[EventIn] = Field(min_length=1, max_length=100)


@router.post("/api/events/batch")
def create_event_batch(
    body: EventBatchIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    process_now: bool = True,
) -> dict:
    from app.services.metrics import M_INGEST, incr

    results: list[dict] = []
    accepted = duplicate = failed = 0
    for idx, item in enumerate(body.events):
        try:
            subj = session.execute(select(m.Subject).where(m.Subject.id == item.customer_id)).scalar_one_or_none()
            if subj is None:
                raise UnprocessableEntityError("unknown customer")
            decision = check_customer_access(
                principal,
                customer_owner=subj.owner,
                customer_org=subj.org,
                view="customer_service",
                purpose=principal.purpose,
            )
            if not decision.allow:
                raise UnprocessableEntityError("no access to customer")
            payload = dict(item.payload or {})
            if item.event_type in AMOUNT_EVENT_TYPES:
                if item.amount is not None and item.amount <= 0:
                    raise UnprocessableEntityError("amount must be positive for transaction events")
                if item.amount is not None:
                    payload["amount"] = str(item.amount)
                if item.currency:
                    payload["currency"] = item.currency
                if item.product:
                    payload["product"] = item.product
            now = datetime.now(UTC)
            result = ingest_event(
                session,
                principal=principal,
                customer_id=item.customer_id,
                source_namespace=item.source_namespace,
                source_event_id=item.source_event_id,
                event_type=item.event_type,
                raw_text=item.raw_text,
                payload=payload,
                occurred_at=item.occurred_at,
                channel=item.channel,
                marketing_flag=item.marketing_flag,
                now=now,
            )
            if not result.duplicate:
                incr(session, M_INGEST, now=now)
            session.commit()
            if result.duplicate:
                duplicate += 1
            else:
                accepted += 1
            results.append(
                {
                    "index": idx,
                    "status": "duplicate" if result.duplicate else "accepted",
                    "event_id": result.event_id,
                    "accepted_source_id": result.accepted_source_id,
                    "retry_safe": result.retry_safe,
                }
            )
        except Exception as exc:  # noqa: BLE001 —— 逐条结果合同：单条失败不终止整批
            session.rollback()
            failed += 1
            results.append(
                {
                    "index": idx,
                    "status": "error",
                    "error": type(exc).__name__,
                    "message": str(exc)[:200],
                }
            )
    if process_now and accepted:
        run_worker(session, datetime.now(UTC), limit=min(accepted, 100))
        session.expire_all()
    return {
        "total": len(body.events),
        "accepted": accepted,
        "duplicate": duplicate,
        "failed": failed,
        "results": results,
    }


def _current_state_briefs(session: Session, customer_id: str) -> dict[str, dict]:
    """当前有效 State 概要（state_key → {status, verification, valid_to, revision}）。"""
    rows = (
        session.execute(
            select(m.State).where(m.State.customer_id == customer_id).order_by(m.State.commit_revision.desc())
        )
        .scalars()
        .all()
    )
    latest_by_key: dict[str, m.State] = {}
    for st in rows:
        latest_by_key.setdefault(st.state_key, st)
    briefs: dict[str, dict] = {}
    for key, st in latest_by_key.items():
        briefs[key] = {
            "status": st.status,
            "verification": st.verification,
            "valid_to": st.valid_to.isoformat() if st.valid_to else None,
            "commit_revision": st.commit_revision,
        }
    return briefs


def _state_change_briefs(
    before: dict[str, dict], after: dict[str, dict], recompute_status: str, duplicate: bool
) -> dict:
    """事件前后 State 变化面板：新增/状态变化/未变分开，不改变时给原因。"""
    changes: list[dict] = []
    for key, cur in after.items():
        prev = before.get(key)
        if prev is None:
            changes.append({"state_key": key, "change": "new", "from": None, "to": cur})
        elif (
            prev.get("status") != cur.get("status")
            or prev.get("verification") != cur.get("verification")
            or prev.get("commit_revision") != cur.get("commit_revision")
        ):
            changes.append({"state_key": key, "change": "updated", "from": prev, "to": cur})
    removed = [key for key in before if key not in after]

    if duplicate:
        reason = "重复接收（幂等命中）：State 不重复计算"
    elif recompute_status == "pending":
        reason = "已入重算队列：State 尚未变化"
    elif recompute_status == "failed":
        reason = "重算失败：State 保持事件前版本（可同键安全重试）"
    elif not changes:
        reason = "重算完成：本次事件未改变当前有效 State（新断言未触发裁决或与现状一致）"
    else:
        reason = ""
    return {
        "before_count": len(before),
        "after_count": len(after),
        "changes": changes,
        "removed": removed,
        "unchanged_reason": reason,
    }


def _job_id_for(session: Session, event_id: str) -> str | None:
    row = session.execute(
        select(m.RecomputeJob.id).where(m.RecomputeJob.source_event_id == event_id).limit(1)
    ).scalar_one_or_none()
    return row


@router.get("/api/events")
def list_events(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    customer_id: str | None = None,
    event_type: str | None = None,
    limit: int = 50,
) -> dict:
    # 列表读也走同一门卫——审计角色只能 audit 视图、
    # RM 只看本人 book、lead 看团队范围；范围外客户（如 cust004）必须被拒。
    # 不传 customer_id 时同样按主体范围
    # 逐行裁剪，不能全量下放范围外客户事件。
    # 支持 event_type 过滤（前端会话分区用），白名单限定已知类型。
    if customer_id:
        subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
        if subj is None:
            raise UnprocessableEntityError("unknown customer")
        view = (
            "audit"
            if "auditor" in set(principal.roles) and not (set(principal.roles) & {"rm", "lead", "admin"})
            else "customer_service"
        )
        decision = check_customer_access(
            principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
        )
        if not decision.allow:
            from app.core.errors import ForbiddenError

            raise ForbiddenError(f"no access to customer ({decision.reason_code})")
    q = select(m.Event).order_by(m.Event.received_at.desc()).limit(min(limit, 200))
    if customer_id:
        q = q.where(m.Event.customer_id == customer_id)
    # event_type 白名单过滤（conversation=非结构化会话；其余为结构化行为事件）
    if event_type:
        if event_type not in ALLOWED_EVENT_TYPES:
            raise UnprocessableEntityError("unknown event_type")
        q = q.where(m.Event.event_type == event_type)
    rows = session.execute(q).scalars().all()
    # 无 customer_id 过滤时逐行走统一门卫裁剪，范围外客户事件不返回
    visible: list[m.Event] = []
    subj_cache: dict[str, tuple[str, str]] = {}
    view = (
        "audit"
        if "auditor" in set(principal.roles) and not (set(principal.roles) & {"rm", "lead", "admin"})
        else "customer_service"
    )
    for e in rows:
        if e.customer_id in subj_cache:
            owner, org = subj_cache[e.customer_id]
        else:
            subj = session.execute(select(m.Subject).where(m.Subject.id == e.customer_id)).scalar_one_or_none()
            owner, org = (subj.owner, subj.org) if subj is not None else ("", "")
            subj_cache[e.customer_id] = (owner, org)
        decision = check_customer_access(
            principal, customer_owner=owner, customer_org=org, view=view, purpose=principal.purpose
        )
        if decision.allow:
            visible.append(e)
    rows = visible
    return {
        "items": [
            {
                "id": e.id,
                "customer_id": e.customer_id,
                "source_namespace": e.source_namespace,
                "source_event_id": e.source_event_id,
                "event_type": e.event_type,
                "occurred_at": e.occurred_at.isoformat() if e.occurred_at else None,
                "received_at": e.received_at.isoformat(),
                "recompute_status": e.recompute_status,
                "is_marketing": e.is_marketing,
            }
            for e in rows
        ]
    }


@router.get("/api/events/quarantine")
def quarantine(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    # 隔离区含失败明文：仅 admin/lead（运营范围）可读，RM/审计不放行
    roles = set(principal.roles)
    if not (roles & {"admin", "lead"}):
        from app.core.errors import ForbiddenError

        raise ForbiddenError("quarantine requires admin or lead")
    jobs = (
        session.execute(select(m.RecomputeJob).where(m.RecomputeJob.status.in_(["failed", "dead"])).limit(100))
        .scalars()
        .all()
    )
    return {
        "items": [
            {
                "job_id": j.id,
                "customer_id": j.customer_id,
                "status": j.status,
                "attempt": j.attempt,
                "error": j.error,
                "next_retry_at": j.next_retry_at.isoformat() if j.next_retry_at else None,
            }
            for j in jobs
        ]
    }


@router.post("/api/events/worker/run")
def worker_run(
    session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal), limit: int = 20
) -> dict:
    # 手动驱动队列是运营动作：仅 admin/lead 可执行，RM/审计不放行
    roles = set(principal.roles)
    if not (roles & {"admin", "lead"}):
        from app.core.errors import ForbiddenError

        raise ForbiddenError("worker run requires admin or lead")
    results = run_worker(session, datetime.now(UTC), limit=min(limit, 100))
    return {"processed": len(results), "results": [r.__dict__ for r in results]}


class ConversationIn(BaseModel):
    customer_id: str
    speaker: str = "customer"
    text: str = Field(min_length=1, max_length=20000)
    occurred_at: datetime | None = None
    source_event_id: str | None = None


@router.post("/api/customers/{cid}/conversations")
def add_conversation(
    cid: str,
    body: ConversationIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    body.customer_id = cid
    # speaker 随 payload 保留：assistant/third_party 陈述不归客户本人
    speaker = body.speaker if body.speaker in {"customer", "assistant", "third_party"} else "customer"
    return create_event(
        EventIn(
            customer_id=cid,
            source_namespace="conversation",
            source_event_id=body.source_event_id,
            event_type="conversation",
            raw_text=body.text,
            payload={"speaker": speaker},
            occurred_at=body.occurred_at,
        ),
        session=session,
        principal=principal,
    )
