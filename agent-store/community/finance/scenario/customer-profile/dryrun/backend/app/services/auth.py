"""认证：签名会话/token；缺上下文默认拒绝（REQ-0032）。

演示角色选择只用于演示，不替代服务器认证；伪造 X-User/模型身份不生效。
"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta

import jwt
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.config import get_settings
from app.core.errors import AuthError, ForbiddenError
from app.db import models as m
from app.security.principal import PrincipalContext, build_principal

ALGORITHM = "HS256"


def authenticate(username: str, password: str, session: Session) -> PrincipalContext:
    """按数据库中的演示账号认证；账号不存在/停用一律不区分文案。"""
    settings = get_settings()
    account = session.execute(
        select(m.DemoAccount).where(m.DemoAccount.username == username)
    ).scalar_one_or_none()
    if account is None or account.status != "active":
        raise AuthError("invalid credentials")
    if password != settings.demo_password:
        raise AuthError("invalid credentials")
    return build_principal(
        actor_id=account.username,
        roles=tuple(account.roles),
        org=account.org,
        owner_scope=frozenset(account.owner_scope),
        is_demo=True,
    )


def list_accounts(session: Session) -> list[dict]:
    """演示账号列表（来自数据库，按创建顺序）。"""
    rows = (
        session.execute(
            select(m.DemoAccount)
            .where(m.DemoAccount.status == "active")
            .order_by(m.DemoAccount.created_at, m.DemoAccount.username)
        )
        .scalars()
        .all()
    )
    return [
        {"username": a.username, "roles": list(a.roles), "org": a.org, "display": a.display}
        for a in rows
    ]


def issue_token(principal: PrincipalContext) -> tuple[str, datetime]:
    settings = get_settings()
    expires = datetime.now(UTC) + timedelta(seconds=settings.jwt_ttl_seconds)
    payload = {
        "sub": principal.actor_id,
        "roles": list(principal.roles),
        "org": principal.org,
        "owner_scope": sorted(principal.owner_scope),
        "exp": int(expires.timestamp()),
        "iat": int(datetime.now(UTC).timestamp()),
        "iss": "cdp-demo",
    }
    return jwt.encode(payload, settings.jwt_secret, algorithm=ALGORITHM), expires


def principal_from_token(token: str, *, purpose: str | None = None, recipient: str | None = None) -> PrincipalContext:
    settings = get_settings()
    try:
        payload = jwt.decode(token, settings.jwt_secret, algorithms=[ALGORITHM])
    except jwt.ExpiredSignatureError as exc:
        raise AuthError("token expired") from exc
    except jwt.PyJWTError as exc:
        raise AuthError("invalid token") from exc
    actor = payload.get("sub")
    if not actor:
        raise ForbiddenError("missing actor")
    return build_principal(
        actor_id=actor,
        roles=tuple(payload.get("roles", [])),
        org=payload.get("org", ""),
        owner_scope=frozenset(payload.get("owner_scope", [])),
        purpose=purpose or "customer_service",
        recipient=recipient or "",
        is_demo=True,
    )
