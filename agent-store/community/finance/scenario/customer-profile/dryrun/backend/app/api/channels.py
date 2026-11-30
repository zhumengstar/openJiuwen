"""渠道触达 API。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.security.principal import PrincipalContext
from app.services.channels import (
    cancel_message,
    confirm_message,
    execute_message,
    list_messages,
    message_to_dict,
    prepare_message,
    preview_draft,
)

router = APIRouter()


class PreviewIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    action_id: str
    channel: str = "sms"  # sms/app_push


class ConfirmIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    token: str


class CancelIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    reason: str


@router.post("/api/channels/preview")
def post_preview(
    body: PreviewIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """preview 只生成草稿，不发送（UI 不能"生成即发送"）。"""
    row = preview_draft(
        session, principal=principal, action_id=body.action_id, channel=body.channel, now=datetime.now(UTC)
    )
    return message_to_dict(row)


@router.post("/api/channels/{message_id}/prepare")
def post_prepare(
    message_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """预检 + 短时确认凭证（不通过留在 draft 并返回 precheck 结果）。"""
    row = prepare_message(session, principal=principal, message_id=message_id, now=datetime.now(UTC))
    out = message_to_dict(row)
    # 凭证不回传完整 token 给非确认入口调用方以外用途——prepare 返回给确认人本人
    out["confirm_token"] = row.confirm_token
    return out


@router.post("/api/channels/{message_id}/confirm")
def post_confirm(
    message_id: str,
    body: ConfirmIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    row = confirm_message(session, principal=principal, message_id=message_id, token=body.token, now=datetime.now(UTC))
    return message_to_dict(row)


@router.post("/api/channels/{message_id}/execute")
def post_execute(
    message_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """模拟适配器执行（synthetic 回执；幂等重试只一次发送）。"""
    row = execute_message(session, principal=principal, message_id=message_id, now=datetime.now(UTC))
    return message_to_dict(row)


@router.post("/api/channels/{message_id}/cancel")
def post_cancel(
    message_id: str,
    body: CancelIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    row = cancel_message(session, principal=principal, message_id=message_id, reason=body.reason, now=datetime.now(UTC))
    return message_to_dict(row)


@router.get("/api/channels")
def get_messages(
    action_id: str | None = None,
    customer_id: str | None = None,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    rows = list_messages(
        session, principal=principal, action_id=action_id, customer_id=customer_id, now=datetime.now(UTC)
    )
    return {"items": [message_to_dict(r) for r in rows]}
