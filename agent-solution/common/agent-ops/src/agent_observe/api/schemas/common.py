"""通用响应模型：统一错误体与分页容器。"""

from __future__ import annotations

from typing import Any, Generic, TypeVar

from pydantic import BaseModel, ConfigDict, Field

T = TypeVar("T")


class ErrorBody(BaseModel):
    """错误载荷主体，字段与 ObserveError.to_payload() 保持一致。"""

    model_config = ConfigDict(extra="ignore")

    code: int
    name: str
    message: str
    detail: dict[str, Any] = Field(default_factory=dict)
    trace_id: str | None = None


class ErrorResponse(BaseModel):
    """统一错误响应：{"error": {...}}。"""

    error: ErrorBody


class Page(BaseModel, Generic[T]):
    """分页响应：items 为当前页数据，total 为满足条件的总数。"""

    items: list[T]
    total: int = Field(default=0, ge=0)
    limit: int = Field(default=0, ge=0)
    offset: int = Field(default=0, ge=0)
