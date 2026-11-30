"""工作台名单 API（首组）。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.security.principal import PrincipalContext
from app.services.prospects import query_plans, search_customers, tag_stats

router = APIRouter()


@router.get("/api/prospects/search")
def prospects_search(
    q: str = "",
    city: str = "",
    tier: str = "",
    limit: int = 50,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """客户检索（授权过滤先于返回；审计角色拒绝）。"""
    return search_customers(session, principal=principal, q=q, city=city, tier=tier, limit=limit)


class PlanFilter(BaseModel):
    model_config = ConfigDict(extra="forbid")
    field: str
    op: str
    value: str | int | float | list[str]


class QueryPlanIn(BaseModel):
    """类型化圈选计划（服务端字段/运算符白名单校验；禁自由 SQL）。"""

    model_config = ConfigDict(extra="forbid")
    filters: list[PlanFilter] = Field(min_length=1)
    sort: str = "aum_desc"
    limit: int = 50
    purpose: str = "customer_service"
    as_of: str | None = None


@router.post("/api/prospects/query-plans")
def prospects_query_plans(
    body: QueryPlanIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    return query_plans(
        session,
        principal=principal,
        plan=body.model_dump(),
        now=datetime.now(UTC),
    )


@router.get("/api/prospects/tag-stats")
def prospects_tag_stats(
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    return tag_stats(session, principal=principal, now=datetime.now(UTC))
