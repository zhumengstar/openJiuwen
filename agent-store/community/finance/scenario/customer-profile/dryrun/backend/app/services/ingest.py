"""事件与纪要接入：稳定来源幂等 + 接收与重算可恢复分离。"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime

from sqlalchemy import select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.errors import ConflictError, UnprocessableEntityError
from app.core.ids import canonical_json, new_id, short_hash
from app.db import models as m
from app.security.principal import PrincipalContext
from app.services.audit import audit

BLANK_KEY_POLICY = "reject"  # reject | unprovided

# 事件类型受控枚举：类型是任意字符串不可接受）
ALLOWED_EVENT_TYPES = {
    "conversation",  # 对话/纪要（非结构化）
    "browse",  # 行为事件
    "purchase",
    "redeem",
    "login",
    "transfer_in",
    "transfer_out",
}
# 安全字段白名单：payload 之外不接受：安全字段静默忽略不可接受）
RESERVED_EVENT_FIELDS = {"is_marketing", "verified", "owner", "purpose", "accepted_source_id"}


def classify_marketing(event_type: str, channel: str, payload: dict, client_flag: bool) -> bool:
    """服务器政策判定营销分类：客户端 flag 只作参考，不作决定。

    营销触达类渠道/载荷特征 → 营销；其余非营销。政策可演进，此处集中一处。
    """
    if event_type in {"push", "sms_marketing", "campaign"}:
        return True
    if channel in {"push", "sms_marketing", "campaign"}:
        return True
    if str(payload.get("campaign_id", "")).strip():
        return True
    # 客户端显式声明营销且渠道为触达类 → 采纳（否则仅作参考，忽略）
    if client_flag and channel in {"sms", "push"}:
        return True
    return False


@dataclass
class IngestResult:
    event_id: str
    accepted_source_id: str
    duplicate: bool
    recompute_status: str
    retry_safe: bool
    conflict: bool = False


def normalize_source_key(raw: str | None, *, policy: str = BLANK_KEY_POLICY) -> str:
    if raw is None or not raw.strip():
        if policy == "reject":
            raise UnprocessableEntityError("source_event_id must not be blank")
        return ""
    return raw.strip()


def ingest_event(
    session: Session,
    *,
    principal: PrincipalContext,
    customer_id: str,
    source_namespace: str,
    source_event_id: str | None,
    event_type: str,
    raw_text: str = "",
    payload: dict | None = None,
    occurred_at: datetime | None = None,
    channel: str = "",
    marketing_flag: bool = False,
    now: datetime,
    blank_key_policy: str = BLANK_KEY_POLICY,
) -> IngestResult:
    """来源幂等作用域冻结为 客户+命名空间+外部稳定键。

    content_hash 覆盖所有影响语义的字段（主体/类型/正文/载荷/发生时间/渠道/说话者）：
    同键同内容 → 幂等返回；同键不同内容（含改 occurred_at）→ 冲突拒绝，不吞修改。
    """
    now = to_utc(now)
    payload = payload or {}
    # 严格 schema：事件类型受控枚举；保留安全字段出现在 payload → 拒绝不静默忽略
    if event_type not in ALLOWED_EVENT_TYPES:
        raise UnprocessableEntityError(f"unsupported event_type: {event_type}")
    hit_reserved = RESERVED_EVENT_FIELDS & set(payload.keys())
    if hit_reserved:
        raise UnprocessableEntityError(f"reserved fields rejected in payload: {sorted(hit_reserved)}")
    key = normalize_source_key(source_event_id, policy=blank_key_policy)
    # 服务器政策判定营销分类，不采信客户端 flag
    is_marketing = classify_marketing(event_type, channel, payload, marketing_flag)
    occurred_utc = to_utc(occurred_at) if occurred_at else None
    content_hash = short_hash(
        canonical_json(
            {
                "event_type": event_type,
                "raw_text": raw_text,
                "payload": payload,
                "occurred_at": occurred_utc.isoformat() if occurred_utc else "",
                "channel": channel,
            }
        )
    )

    existing = session.execute(
        select(m.Event).where(
            m.Event.customer_id == customer_id,
            m.Event.source_namespace == source_namespace,
            m.Event.source_event_id == key,
        )
    ).scalar_one_or_none()

    if existing is not None:
        if existing.content_hash == content_hash:
            # 同键同内容重试：返回既有接收身份，不重复入库/投影/副作用
            return IngestResult(
                event_id=existing.id,
                accepted_source_id=existing.accepted_source_id,
                duplicate=True,
                recompute_status=existing.recompute_status,
                retry_safe=True,
            )
        # 同键不同内容：冲突，不吞修改
        raise ConflictError(
            "source_event_id already used with different content",
            retry_safe=False,
            accepted_source_id=existing.accepted_source_id,
        )

    # 并发同键同内容
    # 幂等接收——原实现 audit() 查询在 session.flush() 之前触发 autoflush，
    # IntegrityError 兜底实际收不到并发冲突（4 并发 3 个 500）。改为先
    # flush 插入行捕获唯一约束冲突，命中后在同一事务内回读既有行：同键
    # 同内容返回同一接收身份（幂等重试语义），同键异内容保持 409 冲突。
    event_id = new_id("evt")
    accepted_source_id = new_id("src")
    evidence = m.Evidence(
        id=new_id("evd"),
        customer_id=customer_id,
        source_namespace=source_namespace,
        source_version=1,
        content_hash=content_hash,
        quote_text=raw_text,
        span_start=0,
        span_end=len(raw_text),
        occurred_at=to_utc(occurred_at) if occurred_at else None,
        received_at=now,
        owner=principal.owner_scope and next(iter(principal.owner_scope)) or principal.actor_id,
        purpose=principal.purpose,
        custodian="cdp-app",
        verified=False,
        created_at=now,
    )
    session.add(evidence)

    event = m.Event(
        id=event_id,
        customer_id=customer_id,
        source_namespace=source_namespace,
        source_event_id=key,
        event_type=event_type,
        channel=channel,
        payload=payload,
        raw_text=raw_text,
        content_hash=content_hash,
        occurred_at=occurred_utc,
        received_at=now,
        is_marketing=is_marketing,
        evidence_id=evidence.id,
        recompute_status="pending",
        accepted_source_id=accepted_source_id,
        created_at=now,
    )
    session.add(event)

    try:
        session.flush()
    except IntegrityError:
        # 并发同键：回滚本事务插入的未决行（audit 尚未写入），回读既有
        # 事件行做内容比对——同内容返回既有接收身份，异内容 409。
        session.rollback()
        existing = session.execute(
            select(m.Event).where(
                m.Event.customer_id == customer_id,
                m.Event.source_namespace == source_namespace,
                m.Event.source_event_id == key,
            )
        ).scalar_one_or_none()
        if existing is None:
            # 非来源键唯一冲突的插入失败：按冲突语义拒绝，不静默 500
            raise ConflictError("concurrent duplicate source key", retry_safe=True) from None
        if existing.content_hash == content_hash:
            return IngestResult(
                event_id=existing.id,
                accepted_source_id=existing.accepted_source_id,
                duplicate=True,
                recompute_status=existing.recompute_status,
                retry_safe=True,
            )
        raise ConflictError(
            "source_event_id already used with different content",
            retry_safe=False,
            accepted_source_id=existing.accepted_source_id,
        ) from None

    job = m.RecomputeJob(
        id=new_id("job"),
        customer_id=customer_id,
        dedupe_key=f"event:{event_id}",
        kind="recompute",
        source_event_id=event_id,
        input_revision="",
        status="pending",
        attempt=0,
        created_at=now,
        updated_at=now,
    )
    session.add(job)

    session.add(
        m.OutboxEvent(
            id=new_id("obx"),
            aggregate_type="event",
            aggregate_id=event_id,
            event_type="event.accepted",
            payload={"event_id": event_id, "customer_id": customer_id, "source_namespace": source_namespace},
            status="pending",
            created_at=now,
        )
    )

    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="event.ingest",
        target=event_id,
        reason="accepted",
        version=source_namespace,
        evidence_ref=evidence.id,
        trace_id=principal.request_id,
        context={"customer_id": customer_id, "is_marketing": is_marketing},
    )

    session.flush()

    return IngestResult(
        event_id=event_id,
        accepted_source_id=accepted_source_id,
        duplicate=False,
        recompute_status="pending",
        retry_safe=True,
    )
