"""API 依赖：认证主体提取（缺上下文默认拒绝）。"""

from __future__ import annotations

from collections.abc import Iterator

from fastapi import Depends, Header, Query
from sqlalchemy.orm import Session

from app.core.errors import AuthError
from app.db.base import get_session_factory
from app.security.principal import PrincipalContext
from app.services.auth import principal_from_token


def get_db() -> Iterator[Session]:
    session = get_session_factory()()
    try:
        yield session
        session.commit()
    except Exception:
        session.rollback()
        raise
    finally:
        session.close()


def get_principal(
    authorization: str | None = Header(default=None),
    x_user: str | None = Header(default=None),  # 伪造 X-User 不生效
    x_purpose: str | None = Header(default=None),
    x_recipient: str | None = Header(default=None),
) -> PrincipalContext:
    if not authorization or not authorization.lower().startswith("bearer "):
        raise AuthError("missing bearer token")
    token = authorization.split(" ", 1)[1].strip()
    return principal_from_token(token, purpose=x_purpose, recipient=x_recipient)


def as_of_param(as_of: str | None = Query(default=None)) -> str | None:
    return as_of


DbSession = Depends(get_db)
Principal = Depends(get_principal)
