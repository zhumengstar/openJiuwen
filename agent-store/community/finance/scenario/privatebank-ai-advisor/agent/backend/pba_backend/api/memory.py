# -*- coding: utf-8 -*-
"""FEAT-20261026-42：/api/memory/* 生命周期路由。

授权口径（与 tasks 同）：analysis:read 门槛 + client_id 对象级 ClientAccess；
写操作（POST/PUT/DELETE）加 analysis:run 门槛（记忆属分析派生数据）。
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Request
from pydantic import BaseModel

from ..access import check_client_access
from ..auth import current_principal
from ..db import db_session
from ..memory import service
from ..rbac import check_permission

router = APIRouter()


class CreateMemoryRequest(BaseModel):
    client_id: str
    content: str
    tags: list[str] | None = None
    session: str = ""


class UpdateMemoryRequest(BaseModel):
    content: str | None = None
    tags: list[str] | None = None
    t_invalid: str | None = None  # ISO 时间：过期（不再认为为真）


def _guard(request: Request, client_id: str, *, write: bool) -> None:
    """功能门槛 + 对象级授权（client 不存在 404 / 未授权 403）。"""
    principal = current_principal(request)
    check_permission(principal, "analysis:run" if write else "analysis:read")
    with db_session() as session:
        check_client_access(session, principal, client_id)


def _audit(request: Request, action: str, entity_id: str, client_id: str) -> None:
    from ..auth import audit

    principal = current_principal(request)
    with db_session() as session:
        audit(
            session,
            actor=principal.username,
            action=action,
            entity_type="memory_unit",
            entity_id=entity_id,
            payload_safe={"client_id": client_id},
        )
        session.commit()


@router.post("/api/memory/units")
def create_unit(body: CreateMemoryRequest, request: Request) -> dict[str, Any]:
    _guard(request, body.client_id, write=True)
    unit = service.add(body.client_id, body.content, body.tags, body.session)
    _audit(request, "memory.add", unit.id, body.client_id)
    return {"unit": unit.__dict__}


@router.get("/api/memory/units")
def list_units(request: Request, client_id: str, offset: int = 0, limit: int = 50) -> dict[str, Any]:
    _guard(request, client_id, write=False)
    result = service.list_units(client_id, offset, limit)
    return {
        "client_id": client_id,
        "items": [u.__dict__ for u in result["items"]],
        "count": result["count"],
    }


@router.get("/api/memory/units/{unit_id}")
def get_unit(unit_id: str, request: Request, client_id: str) -> dict[str, Any]:
    _guard(request, client_id, write=False)
    return {"unit": service.get_unit(client_id, unit_id).__dict__}


@router.put("/api/memory/units/{unit_id}")
def update_unit(unit_id: str, body: UpdateMemoryRequest, request: Request, client_id: str) -> dict[str, Any]:
    _guard(request, client_id, write=True)
    unit = service.update_unit(client_id, unit_id, body.content, body.tags, body.t_invalid)
    _audit(request, "memory.update", unit_id, client_id)
    return {"unit": unit.__dict__}


@router.delete("/api/memory/units/{unit_id}")
def delete_unit(unit_id: str, request: Request, client_id: str) -> dict[str, Any]:
    _guard(request, client_id, write=True)
    deleted = service.delete_unit(client_id, unit_id)
    _audit(request, "memory.delete", unit_id, client_id)
    return {"deleted": deleted}


@router.get("/api/memory/search")
def search(request: Request, client_id: str, q: str, top_k: int = 10) -> dict[str, Any]:
    _guard(request, client_id, write=False)
    return service.search(client_id, q, top_k)


@router.get("/api/memory/inspect")
def inspect(request: Request, client_id: str, unit_ids: str) -> dict[str, Any]:
    """治理视图（软删可审计）：逗号分隔 unit_ids；仅 admin（治理面）。"""
    principal = current_principal(request)
    check_permission(principal, "user:admin")
    with db_session() as session:
        check_client_access(session, principal, client_id)
    ids = [u.strip() for u in unit_ids.split(",") if u.strip()]
    return {"units": [u.__dict__ for u in service.inspect_units(client_id, ids)]}
