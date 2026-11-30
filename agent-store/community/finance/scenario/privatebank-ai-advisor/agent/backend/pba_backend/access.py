# -*- coding: utf-8 -*-
"""客户对象级授权守卫（REQ-0063/0070，G04）。

统一服务端守卫：认证主体访问客户及其派生产物（任务/事件/预警/报告/分析）前，
必须通过 ClientAccess 对象授权。admin 为演示超集；其他角色需要显式
ClientAccess(tenant_id, client_id, role) 记录。未授权返回 403（已知对象）
或 404（未知对象），不静默切全库。
"""
from __future__ import annotations

from sqlmodel import Session

from .auth import Principal
from .db import ClientAccess, ClientProfileRow
from .errors import ForbiddenError, NotFoundError


def has_client_access(session: Session, principal: Principal, client_id: str, tenant_id: str = "demo-tenant") -> bool:
    """对象授权检查：admin 超集；其他角色需 ClientAccess 记录（G04）。"""
    if principal.role == "admin":
        return True
    row = (
        session.query(ClientAccess)
        .filter(
            ClientAccess.tenant_id == tenant_id,
            ClientAccess.client_id == client_id,
            ClientAccess.role == principal.role,
        )
        .first()
    )
    return row is not None


def check_client_access(session: Session, principal: Principal, client_id: str, tenant_id: str = "demo-tenant") -> None:
    """守卫入口：客户不存在 → 404；存在但未授权 → 403。"""
    exists = (
        session.query(ClientProfileRow)
        .filter(ClientProfileRow.tenant_id == tenant_id, ClientProfileRow.client_id == client_id)
        .first()
        is not None
    )
    if not exists:
        raise NotFoundError(f"客户 {client_id} 不存在")
    if not has_client_access(session, principal, client_id, tenant_id):
        raise ForbiddenError(f"无客户 {client_id} 的对象级访问授权")


def filter_accessible_clients(session: Session, principal: Principal, tenant_id: str = "demo-tenant") -> list[str]:
    """返回主体可见的 client_id 列表（admin=全量）。"""
    rows = session.query(ClientProfileRow.client_id).filter(ClientProfileRow.tenant_id == tenant_id).all()
    if principal.role == "admin":
        return [r[0] for r in rows]
    granted = (
        session.query(ClientAccess)
        .filter(ClientAccess.tenant_id == tenant_id, ClientAccess.role == principal.role)
        .all()
    )
    access = {r.client_id for r in granted}
    return [r[0] for r in rows if r[0] in access]


def grant_client_access(session: Session, tenant_id: str, client_id: str, role: str, granted_by: str = "") -> None:
    """授予角色-客户对象访问（幂等）。"""
    existing = (
        session.query(ClientAccess)
        .filter(
            ClientAccess.tenant_id == tenant_id,
            ClientAccess.client_id == client_id,
            ClientAccess.role == role,
        )
        .first()
    )
    if existing is None:
        session.add(ClientAccess(tenant_id=tenant_id, client_id=client_id, role=role, granted_by=granted_by))


def revoke_client_access(session: Session, tenant_id: str, client_id: str, role: str) -> int:
    """撤销角色-客户对象访问（立即生效，派生出口同样被拒）。"""
    rows = (
        session.query(ClientAccess)
        .filter(
            ClientAccess.tenant_id == tenant_id,
            ClientAccess.client_id == client_id,
            ClientAccess.role == role,
        )
        .all()
    )
    for r in rows:
        session.delete(r)
    return len(rows)
