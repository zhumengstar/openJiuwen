"""请求上下文：以 contextvars 隔离 project / workspace / operator / trace。"""

from __future__ import annotations

import uuid
from contextlib import contextmanager
from contextvars import ContextVar, Token
from dataclasses import dataclass, field, replace
from typing import Iterator

from .errors import ErrorCode, ObserveError

SYSTEM_PROJECT_ID = "system"
DEFAULT_WORKSPACE_ID = "default"
SYSTEM_OPERATOR = "system"


def new_trace_id() -> str:
    return uuid.uuid4().hex


def new_span_id() -> str:
    return uuid.uuid4().hex[:16]


@dataclass(frozen=True, slots=True)
class RequestContext:
    """一次请求（或一次任务）内固定不变的租户与追踪信息。"""

    project_id: str
    workspace_id: str = DEFAULT_WORKSPACE_ID
    operator: str = SYSTEM_OPERATOR
    trace_id: str = field(default_factory=new_trace_id)

    def __post_init__(self) -> None:
        if not self.project_id or not self.project_id.strip():
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, "project_id 不能为空")
        if not self.workspace_id or not self.workspace_id.strip():
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, "workspace_id 不能为空")
        if not self.operator or not self.operator.strip():
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, "operator 不能为空")
        if not self.trace_id or not self.trace_id.strip():
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, "trace_id 不能为空")

    @property
    def is_system(self) -> bool:
        return self.project_id == SYSTEM_PROJECT_ID

    def replace(self, **changes: object) -> "RequestContext":
        return replace(self, **changes)

    def to_dict(self) -> dict[str, str]:
        return {
            "project_id": self.project_id,
            "workspace_id": self.workspace_id,
            "operator": self.operator,
            "trace_id": self.trace_id,
        }


_current: ContextVar[RequestContext | None] = ContextVar("agent_observe_context", default=None)


def try_current() -> RequestContext | None:
    return _current.get()


def current() -> RequestContext:
    ctx = _current.get()
    if ctx is None:
        raise ObserveError(
            ErrorCode.CONTEXT_MISSING,
            "请求上下文未绑定，无法确定 project_id",
        )
    return ctx


@contextmanager
def bind(ctx: RequestContext | None = None, **overrides: object) -> Iterator[RequestContext]:
    """绑定上下文；未传 ctx 时基于父上下文派生（无父上下文则要求给出 project_id）。"""

    if ctx is None:
        parent = _current.get()
        if parent is not None:
            ctx = parent.replace(**overrides)
        else:
            if "project_id" not in overrides:
                raise ObserveError(
                    ErrorCode.CONTEXT_MISSING,
                    "首次绑定上下文必须提供 project_id",
                )
            ctx = RequestContext(**overrides)  # type: ignore[arg-type]
    elif overrides:
        ctx = ctx.replace(**overrides)

    token: Token[RequestContext | None] = _current.set(ctx)
    try:
        yield ctx
    finally:
        _current.reset(token)


__all__ = [
    "DEFAULT_WORKSPACE_ID",
    "SYSTEM_OPERATOR",
    "SYSTEM_PROJECT_ID",
    "RequestContext",
    "bind",
    "current",
    "new_span_id",
    "new_trace_id",
    "try_current",
]
