"""轨迹查询接口：分页列表与单条详情，自动按 project_id 隔离。"""

from __future__ import annotations

from typing import Literal

from fastapi import APIRouter, Depends, Path, Query

from ...common.config import Settings
from ...common.errors import ErrorCode, ObserveError
from ...storage.connection import Connection, ConnectionPool
from ...storage.dao.base import BaseDAO, Condition
from ..deps import get_connection, get_pool, get_settings
from ..schemas import TRACE_COLUMNS, Page, TraceOut

router = APIRouter(prefix="/traces", tags=["traces"])


class TraceDAO(BaseDAO):
    table = "traces"


@router.get("", response_model=Page[TraceOut], summary="分页查询轨迹")
def list_traces(
    limit: int = Query(default=50, ge=1, le=200),
    offset: int = Query(default=0, ge=0),
    status: Literal["ok", "error", "running"] | None = Query(default=None),
    agent_id: str | None = Query(default=None, max_length=128),
    conn: Connection = Depends(get_connection),
    pool: ConnectionPool = Depends(get_pool),
    settings: Settings = Depends(get_settings),
) -> Page[TraceOut]:
    conditions: list[Condition] = []
    if status is not None:
        conditions.append(Condition("status", "=", status))
    if agent_id:
        conditions.append(Condition("agent_id", "=", agent_id))

    dao = TraceDAO(conn, pool.dialect, table_prefix=settings.storage.table_prefix)
    total = dao.count(conditions)
    rows = dao.fetch(
        conditions,
        columns=TRACE_COLUMNS,
        order_by="start_time DESC",
        limit=limit,
        offset=offset,
    )
    return Page[TraceOut](
        items=[TraceOut.model_validate(row) for row in rows],
        total=total,
        limit=limit,
        offset=offset,
    )


@router.get("/{trace_id}", response_model=TraceOut, summary="按 trace_id 查询轨迹")
def get_trace(
    trace_id: str = Path(
        min_length=1,
        max_length=128,
        pattern=r"^[A-Za-z0-9_.:-]+$",
    ),
    conn: Connection = Depends(get_connection),
    pool: ConnectionPool = Depends(get_pool),
    settings: Settings = Depends(get_settings),
) -> TraceOut:
    dao = TraceDAO(conn, pool.dialect, table_prefix=settings.storage.table_prefix)
    row = dao.fetch_one(
        [Condition("trace_id", "=", trace_id)],
        columns=TRACE_COLUMNS,
    )
    if row is None:
        raise ObserveError(ErrorCode.NOT_FOUND, f"轨迹不存在: {trace_id}")
    return TraceOut.model_validate(row)


__all__ = ["TraceDAO", "router"]
