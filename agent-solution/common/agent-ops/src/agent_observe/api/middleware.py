"""ASGI 中间件：解析租户请求头并绑定 RequestContext。

请求头约定：
- X-Project-Id：租户标识，业务接口必填；
- X-Workspace-Id：工作空间，默认 default；
- X-Operator：操作人，默认 system；
- X-Trace-Id：链路标识，缺省自动生成并回写到响应头。
"""

from __future__ import annotations

import json
from typing import Awaitable, Callable

from starlette.datastructures import Headers, MutableHeaders
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from ..common.context import (
    DEFAULT_WORKSPACE_ID,
    SYSTEM_OPERATOR,
    RequestContext,
    bind,
    new_trace_id,
)
from ..common.errors import ErrorCode, ObserveError

_PUBLIC_PREFIXES = ("/docs", "/redoc", "/openapi.json")
_PUBLIC_SUFFIXES = ("/health", "/readyz")


class RequestContextMiddleware:
    """为每个 HTTP 请求建立租户上下文，并统一处理缺失租户头的 401。"""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    @staticmethod
    def _is_public(path: str) -> bool:
        normalized = path.rstrip("/") or "/"
        return normalized.endswith(_PUBLIC_SUFFIXES) or path.startswith(
            _PUBLIC_PREFIXES
        )

    async def __call__(
        self, scope: Scope, receive: Receive, send: Send
    ) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        headers = Headers(scope=scope)
        trace_id = headers.get("x-trace-id") or new_trace_id()
        project_id = (headers.get("x-project-id") or "").strip()
        path = str(scope.get("path", ""))

        # 供异常处理器读取 trace_id（探针等未绑定上下文的请求）
        state = scope.setdefault("state", {})
        state["trace_id"] = trace_id

        if not project_id and not self._is_public(path):
            await self._reject(send, "缺少 X-Project-Id 请求头", trace_id)
            return

        if not project_id:
            await self.app(scope, receive, self._with_trace_header(send, trace_id))
            return

        ctx = RequestContext(
            project_id=project_id,
            workspace_id=headers.get("x-workspace-id") or DEFAULT_WORKSPACE_ID,
            operator=headers.get("x-operator") or SYSTEM_OPERATOR,
            trace_id=trace_id,
        )
        with bind(ctx):
            await self.app(scope, receive, self._with_trace_header(send, trace_id))

    @staticmethod
    def _with_trace_header(send: Send, trace_id: str) -> Callable[[Message], Awaitable[None]]:
        async def _send(message: Message) -> None:
            if message["type"] == "http.response.start":
                MutableHeaders(scope=message)["X-Trace-Id"] = trace_id
            await send(message)

        return _send

    @staticmethod
    async def _reject(send: Send, message: str, trace_id: str) -> None:
        error = ObserveError(ErrorCode.UNAUTHORIZED, message)
        body = json.dumps(
            error.to_payload(trace_id), ensure_ascii=False
        ).encode("utf-8")
        await send(
            {
                "type": "http.response.start",
                "status": error.http_status,
                "headers": [
                    (b"content-type", b"application/json; charset=utf-8"),
                    (b"x-trace-id", trace_id.encode("utf-8")),
                ],
            }
        )
        await send({"type": "http.response.body", "body": body})


__all__ = ["RequestContextMiddleware"]
