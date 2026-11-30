"""渠道触达状态机。

核心合同：
- preview 只生成草稿（draft），UI 不能"生成即发送"；
- prepare 检查客户/用途/同意/action_scope/频控/适当性/内容与状态有效期，
  生成短时确认凭证（绑定 actor/purpose/recipient/action/channel/template_version/
  input_revision/expires_at）；
- confirm 凭证执行端再验证：绑定变化/撤回/到期使旧凭证失效；
- execute 幂等（outbox 去重 + send_key 唯一约束），重试只一次发送；
- 适配器仅模拟：回执显式 synthetic 标记，不伪造真实外部渠道回执；
  成功发送不自动转购买 Outcome。
"""

from __future__ import annotations

import secrets
from datetime import UTC, datetime, timedelta

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.errors import ConflictError, ForbiddenError, NotFoundError, UnprocessableEntityError
from app.core.ids import new_id
from app.db import models as m
from app.security.consent import evaluate_consent
from app.security.principal import PrincipalContext
from app.services.actions import _require_action_governance
from app.services.audit import audit
from app.services.recompute import capture_input_revision

# 合法渠道状态机（冻结，不可扩）
CHANNEL_TRANSITIONS: dict[str, set[str]] = {
    "draft": {"prepared", "cancelled"},
    "prepared": {"confirmed", "cancelled"},
    "confirmed": {"queued", "cancelled"},
    "queued": {"sent", "failed", "cancelled"},
    "sent": set(),
    "failed": set(),
    "cancelled": set(),
}

CHANNELS = {"sms", "app_push"}
CONFIRM_TTL_MINUTES = 10
# 频控：同客户同渠道 24h 内最多 1 条正式消息（模拟策略，可配置化由业务 Owner 批准）
FREQ_WINDOW_HOURS = 24


def _load_message(session: Session, message_id: str) -> m.ChannelMessage:
    row = session.execute(select(m.ChannelMessage).where(m.ChannelMessage.id == message_id)).scalar_one_or_none()
    if row is None:
        raise NotFoundError()
    return row


def _load_action(session: Session, action_id: str) -> m.Action:
    row = session.execute(select(m.Action).where(m.Action.id == action_id)).scalar_one_or_none()
    if row is None:
        raise NotFoundError()
    return row


# ---- preview：只生成草稿 ----------------------------------------------------- #


def preview_draft(
    session: Session,
    *,
    principal: PrincipalContext,
    action_id: str,
    channel: str,
    now: datetime,
) -> m.ChannelMessage:
    """preview 只生成草稿，不发送、不预检放行。"""
    now = to_utc(now)
    if channel not in CHANNELS:
        raise UnprocessableEntityError(f"unknown channel: {channel} (allowed: {sorted(CHANNELS)})")
    action = _load_action(session, action_id)
    _require_action_governance(session, principal, action)
    content = f"【{action.title}】您好，关于{action.product or '您的需求'}，可为您安排一次说明，详询您的客户经理。"
    row = m.ChannelMessage(
        id=new_id("chm"),
        action_id=action_id,
        customer_id=action.customer_id,
        channel=channel,
        template_id="tpl_care_v1",
        template_version=1,
        content=content,
        status="draft",
        purpose=action.purpose,
        recipient=action.recipient,
        send_key="",
        created_by=principal.actor_id,
        created_at=now,
        updated_at=now,
    )
    session.add(row)
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="channel.preview",
        target=row.id,
        reason="draft_only_not_sent",
    )
    session.flush()
    return row


# ---- prepare：预检 + 短时确认凭证 ------------------------------------------- #


def prepare_message(
    session: Session,
    *,
    principal: PrincipalContext,
    message_id: str,
    now: datetime,
) -> m.ChannelMessage:
    """预检（客户/用途/同意/action_scope/频控/适当性/状态有效期）+ 生成短时确认凭证。

    预检不通过 → 留在 draft 并记录 precheck 结果（不静默放行）。
    cancelled/sent/failed 是终态，prepare 只允许从
    draft 状态发起——取消后的消息不能经 prepare 复活为 prepared。
    """
    now = to_utc(now)
    row = _load_message(session, message_id)
    action = _load_action(session, row.action_id)
    _require_action_governance(session, principal, action)

    # 状态机门卫——仅 draft 可 prepare（cancelled 终态不可复活）
    if row.status != "draft":
        raise ConflictError(f"illegal state {row.status} for prepare (require draft)", retry_safe=False)

    checks: dict = {}
    # 1. 行动状态有效期：已终结的行动不可外发
    checks["action_status_ok"] = action.status in ("pending", "contacted")
    # 2. 同意四维裁决（recipient/purpose/action_scope/时刻）
    consents = session.execute(select(m.Consent).where(m.Consent.subject_id == row.customer_id)).scalars().all()
    consent_decision = evaluate_consent(
        consents,
        subject_id=row.customer_id,
        recipient=row.recipient,
        purpose=row.purpose,
        action_type="marketing" if action.action_type in {"marketing", "outbound_marketing"} else "care",
        at=now,
    )
    checks["consent"] = consent_decision.as_dict()
    # 3. 频控：同客户同渠道 24h 内已有 sent/queued 即拒绝
    recent = (
        session.execute(
            select(m.ChannelMessage).where(
                m.ChannelMessage.customer_id == row.customer_id,
                m.ChannelMessage.channel == row.channel,
                m.ChannelMessage.status.in_(["sent", "queued"]),
                m.ChannelMessage.updated_at > now - timedelta(hours=FREQ_WINDOW_HOURS),
            )
        )
        .scalars()
        .all()
    )
    checks["frequency_ok"] = len(recent) == 0
    # 4. 内容与模板版本
    checks["content_ok"] = bool(row.content)
    checks["template_version"] = row.template_version

    passed = checks["action_status_ok"] and consent_decision.allow and checks["frequency_ok"] and checks["content_ok"]
    row.precheck = {**checks, "passed": passed, "checked_at": now.isoformat()}
    if not passed:
        row.updated_at = now
        audit(
            session,
            at=now,
            actor=principal.actor_id,
            action="channel.prepare_blocked",
            target=row.id,
            reason="precheck_failed",
        )
        session.flush()
        return row

    # 生成短时确认凭证（绑定要素快照）
    token = f"cfm_{secrets.token_urlsafe(24)}"
    row.status = "prepared"
    row.confirm_token = token
    row.confirm_expires_at = now + timedelta(minutes=CONFIRM_TTL_MINUTES)
    row.bound_actor = principal.actor_id
    row.bound_purpose = row.purpose
    row.bound_recipient = row.recipient
    row.bound_input_revision = capture_input_revision(session, row.customer_id)
    row.send_key = f"{row.action_id}:{row.channel}:v{row.template_version}"
    row.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="channel.prepare",
        target=row.id,
        reason="precheck_passed_token_issued",
    )
    session.flush()
    return row


# ---- confirm：凭证执行端再验证 ---------------------------------------------- #


def confirm_message(
    session: Session,
    *,
    principal: PrincipalContext,
    message_id: str,
    token: str,
    now: datetime,
) -> m.ChannelMessage:
    """确认：验证凭证绑定要素（actor/purpose/recipient/输入版本/到期）。"""
    now = to_utc(now)
    row = _load_message(session, message_id)
    action = _load_action(session, row.action_id)
    _require_action_governance(session, principal, action)

    if row.status != "prepared":
        raise ConflictError(f"illegal state {row.status} for confirm", retry_safe=False)
    # 凭证伪造/不匹配 → 拒绝
    if not token or not secrets.compare_digest(token, row.confirm_token):
        raise ForbiddenError("invalid_confirm_token")
    # 到期 → 拒绝
    if row.confirm_expires_at is not None and now >= to_utc(row.confirm_expires_at):
        raise ForbiddenError("confirm_token_expired")
    # 绑定要素变化（actor/purpose/recipient/输入版本）→ 旧凭证失效
    if row.bound_actor != principal.actor_id:
        raise ForbiddenError("token_bound_to_other_actor")
    if row.bound_purpose != row.purpose or row.bound_recipient != row.recipient:
        raise ForbiddenError("binding_changed_token_invalid")
    if row.bound_input_revision != capture_input_revision(session, row.customer_id):
        raise ForbiddenError("input_revision_changed_token_invalid")

    row.status = "confirmed"
    row.confirmed_by = principal.actor_id
    row.confirmed_at = now
    row.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="channel.confirm",
        target=row.id,
        reason="token_verified",
    )
    session.flush()
    return row


# ---- execute：模拟适配器发送（幂等） ---------------------------------------- #


def execute_message(
    session: Session,
    *,
    principal: PrincipalContext,
    message_id: str,
    now: datetime,
) -> m.ChannelMessage:
    """执行：模拟适配器返回 synthetic 回执；幂等（重复执行只一次发送）。

    无真实外部渠道：回执显式 synthetic=true，不伪造真实网关回执；
    成功发送不自动转购买 Outcome。
    """
    now = to_utc(now)
    row = _load_message(session, message_id)
    action = _load_action(session, row.action_id)
    _require_action_governance(session, principal, action)

    if row.status == "sent":
        # 幂等：已发送直接返回既有回执，不重复发送
        return row
    if row.status != "confirmed":
        raise ConflictError(f"illegal state {row.status} for execute (require confirmed)", retry_safe=False)

    # 确认不是执行时的永久通行证——执行时按当前
    # 事实逐项重验（行动状态/凭证到期/绑定要素/输入版本/频控/同意），
    # 任一变化 → failed 无回执，不生成发送事实。
    def _fail_execute(reason_code: str) -> m.ChannelMessage:
        row.status = "failed"
        row.error_reason = reason_code
        row.updated_at = now
        audit(
            session,
            at=now,
            actor=principal.actor_id,
            action="channel.execute_blocked",
            target=row.id,
            reason=reason_code,
        )
        session.flush()
        return row

    # 1. 行动状态重验：confirmed 之后行动被取消/终结 → 拒绝执行
    if action.status not in ("pending", "contacted"):
        return _fail_execute(f"action_terminal:{action.status}")
    # 2. 凭证到期重验：确认后到期窗口已过 → 拒绝执行
    if row.confirm_expires_at is not None and now >= to_utc(row.confirm_expires_at):
        return _fail_execute("confirm_token_expired")
    # 3. 绑定要素重验（actor/purpose/recipient/输入版本）
    if row.bound_actor != principal.actor_id:
        return _fail_execute("token_bound_to_other_actor")
    if row.bound_purpose != row.purpose or row.bound_recipient != row.recipient:
        return _fail_execute("binding_changed_token_invalid")
    if row.bound_input_revision != capture_input_revision(session, row.customer_id):
        return _fail_execute("input_revision_changed_token_invalid")
    # 4. 频控重验：确认后同客户同渠道已有发送 → 拒绝执行
    recent_send = (
        session.execute(
            select(m.ChannelMessage).where(
                m.ChannelMessage.customer_id == row.customer_id,
                m.ChannelMessage.channel == row.channel,
                m.ChannelMessage.status.in_(["sent", "queued"]),
                m.ChannelMessage.id != row.id,
                m.ChannelMessage.updated_at > now - timedelta(hours=FREQ_WINDOW_HOURS),
            )
        )
        .scalars()
        .all()
    )
    if recent_send:
        return _fail_execute("frequency_window_conflict")

    # outbox 幂等：同 send_key 已发送 → 不重复
    dup = (
        session.execute(
            select(m.ChannelMessage).where(
                m.ChannelMessage.send_key == row.send_key,
                m.ChannelMessage.status == "sent",
                m.ChannelMessage.id != row.id,
            )
        )
        .scalars()
        .all()
    )
    if dup:
        return _fail_execute("duplicate_send_key")

    # 确认后同意被撤回 → 拒绝执行（重新裁决当前同意）
    consents = session.execute(select(m.Consent).where(m.Consent.subject_id == row.customer_id)).scalars().all()
    consent_decision = evaluate_consent(
        consents,
        subject_id=row.customer_id,
        recipient=row.recipient,
        purpose=row.purpose,
        action_type="marketing" if action.action_type in {"marketing", "outbound_marketing"} else "care",
        at=now,
    )
    if not consent_decision.allow:
        row.status = "failed"
        row.error_reason = f"consent_withdrawn:{consent_decision.reason_code}"
        row.updated_at = now
        audit(
            session,
            at=now,
            actor=principal.actor_id,
            action="channel.execute_blocked",
            target=row.id,
            reason=f"consent_{consent_decision.reason_code}",
        )
        session.flush()
        return row

    # 模拟适配器：合成回执（synthetic 显式标记）
    row.status = "sent"
    row.receipt = {
        "synthetic": True,
        "adapter": "simulated",
        "external_id": f"sim_{secrets.token_urlsafe(12)}",
        "idempotency_key": row.send_key,
        "sent_at": now.isoformat(),
        "note": "模拟适配器回执：未接真实外部渠道，非真实发送凭证",
    }
    row.updated_at = now
    session.add(
        m.OutboxEvent(
            id=new_id("obx"),
            aggregate_type="channel_message",
            aggregate_id=row.id,
            event_type="channel.sent",
            payload={"send_key": row.send_key, "synthetic": True},
            status="pending",
            created_at=now,
        )
    )
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="channel.send",
        target=row.id,
        reason="simulated_adapter_synthetic_receipt",
    )
    session.flush()
    return row


def cancel_message(
    session: Session,
    *,
    principal: PrincipalContext,
    message_id: str,
    reason: str,
    now: datetime,
) -> m.ChannelMessage:
    now = to_utc(now)
    row = _load_message(session, message_id)
    action = _load_action(session, row.action_id)
    _require_action_governance(session, principal, action)
    if "cancelled" not in CHANNEL_TRANSITIONS.get(row.status, set()):
        raise ConflictError(f"illegal state {row.status} for cancel", retry_safe=False)
    if not reason:
        raise UnprocessableEntityError("cancel requires reason")
    row.status = "cancelled"
    row.error_reason = reason[:240]
    row.updated_at = now
    audit(session, at=now, actor=principal.actor_id, action="channel.cancel", target=row.id, reason=reason[:200])
    session.flush()
    return row


def list_messages(
    session: Session,
    *,
    principal: PrincipalContext,
    action_id: str | None = None,
    customer_id: str | None = None,
    now: datetime | None = None,
) -> list[m.ChannelMessage]:
    """列表按行动治理门卫过滤（任务归属 ∩ 客户当前归属）。"""
    now = to_utc(now) if now else datetime.now(UTC)
    q = select(m.ChannelMessage).order_by(m.ChannelMessage.created_at.desc()).limit(200)
    if action_id:
        q = q.where(m.ChannelMessage.action_id == action_id)
    if customer_id:
        q = q.where(m.ChannelMessage.customer_id == customer_id)
    rows = list(session.execute(q).scalars().all())
    out: list[m.ChannelMessage] = []
    for row in rows:
        try:
            action = _load_action(session, row.action_id)
            _require_action_governance(session, principal, action)
        except (NotFoundError, ForbiddenError):
            continue
        out.append(row)
    return out


def message_to_dict(row: m.ChannelMessage) -> dict:
    return {
        "id": row.id,
        "action_id": row.action_id,
        "customer_id": row.customer_id,
        "channel": row.channel,
        "template_id": row.template_id,
        "template_version": row.template_version,
        "content": row.content,
        "status": row.status,
        "purpose": row.purpose,
        "recipient": row.recipient,
        "precheck": row.precheck or {},
        "receipt": row.receipt or {},
        "send_key": row.send_key,
        "error_reason": row.error_reason,
        "confirm_expires_at": row.confirm_expires_at.isoformat() if row.confirm_expires_at else None,
        "confirmed_by": row.confirmed_by,
        "created_at": row.created_at.isoformat() if row.created_at else None,
        "updated_at": row.updated_at.isoformat() if row.updated_at else None,
        # 无真实通道明示"模拟/未启用"
        "adapter_mode": "simulated",
    }
