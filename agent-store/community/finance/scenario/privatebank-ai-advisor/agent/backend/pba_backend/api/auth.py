# -*- coding: utf-8 -*-
"""认证 API（REQ-0038/0066/0068）。M2-C：审计链完整性校验端点。"""
from __future__ import annotations

import datetime as dt

from fastapi import APIRouter, Request
from pydantic import BaseModel

from ..auth import Principal, audit, current_principal, issue_token, revoke_token, verify_password, verify_audit_chain
from ..db import User, db_session
from ..errors import UnauthorizedError
from ..rbac import check_permission

router = APIRouter()


class LoginRequest(BaseModel):
    username: str
    password: str


def _session_with_user(username: str):
    with db_session() as session:
        return session.query(User).filter(User.username == username, User.active == True).first()  # noqa: E712


@router.post("/api/auth/login")
def login(body: LoginRequest, request: Request) -> dict:
    user = _session_with_user(body.username)
    if user is None or not verify_password(body.password, user.password_hash):
        # 统一错误，不区分"用户不存在/密码错误"以避免枚举
        raise UnauthorizedError("用户名或密码错误")
    principal = Principal(username=user.username, role=user.role, display_name=user.display_name)
    token = issue_token(principal)
    with db_session() as session:
        audit(
            session,
            actor=user.username,
            action="login",
            entity_type="user",
            entity_id=user.username,
            request_id=request.headers.get("x-request-id"),
        )
        session.commit()
    return {"token": token, "principal": principal.model_dump(), "expires_at": (
        dt.datetime.now(dt.timezone.utc).timestamp() + 8 * 3600)}


@router.get("/api/auth/me")
def me(request: Request) -> dict:
    principal = current_principal(request)
    return {"principal": principal.model_dump()}


@router.post("/api/auth/logout")
def logout(request: Request) -> dict:
    # G17/REQ-0038：服务端撤销 jti，登出后旧令牌立即失效；客户端删令牌仅是补充。
    principal = current_principal(request)
    token = request.headers.get("authorization", "")[7:].strip()
    if token:
        revoke_token(token, reason="logout")
    with db_session() as session:
        audit(session, actor=principal.username, action="logout", entity_type="user", entity_id=principal.username)
        session.commit()
    return {"ok": True}


@router.get("/api/audit/verify")
def verify_audit(request: Request) -> dict:
    """审计链完整性校验（REQ-0066）：只读；篡改/删除/重排可检测并定位。

    admin/reviewer 可调用；结果不写审计（校验自身不能成为副作用源）。
    """
    principal = current_principal(request)
    check_permission(principal, "closed-set:manage")  # 治理类权限点：admin/reviewer
    with db_session() as session:
        result = verify_audit_chain(session)
        return result
