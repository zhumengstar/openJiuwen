# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Application-wide ASGI middleware."""

from __future__ import annotations

import time
from typing import Optional

from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from starlette.datastructures import Headers, MutableHeaders
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from integration.observability import (
    REQUEST_PHASE,
    get_server_timing_header,
    record_timing,
    request_performance_context,
)
from server_config import MAX_CONTENT_LENGTH


MAX_REQUEST_BODY_BYTES = MAX_CONTENT_LENGTH


class _RequestBodyTooLarge(Exception):
    pass


class _RequestBodyTracker:
    """Track one request while preserving the ASGI message flow."""

    def __init__(
        self,
        receive: Receive,
        send: Send,
        *,
        max_body_bytes: int,
    ) -> None:
        self._receive = receive
        self._send = send
        self._max_body_bytes = max_body_bytes
        self._received = 0
        self.response_started = False

    async def receive_message(self) -> Message:
        message = await self._receive()
        if message["type"] == "http.request":
            self._received += len(message.get("body", b""))
            if self._received > self._max_body_bytes:
                raise _RequestBodyTooLarge
        return message

    async def send_message(self, message: Message) -> None:
        if message["type"] == "http.response.start":
            self.response_started = True
        await self._send(message)


def _parse_content_length(value: Optional[str]) -> Optional[int]:
    try:
        return int(value) if value is not None else None
    except (TypeError, ValueError):
        return None


def _too_large_response() -> JSONResponse:
    return JSONResponse(
        {"detail": "Request body exceeds the configured size limit"},
        status_code=413,
    )


class RequestBodyLimitMiddleware:
    """Reject oversized bodies before a route consumes them."""

    def __init__(self, app: ASGIApp, *, max_body_bytes: int) -> None:
        if max_body_bytes <= 0:
            raise ValueError("max_body_bytes must be positive")
        self.app = app
        self.max_body_bytes = int(max_body_bytes)

    async def __call__(
        self,
        scope: Scope,
        receive: Receive,
        send: Send,
    ) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        declared = _parse_content_length(Headers(scope=scope).get("content-length"))
        if declared is not None and declared > self.max_body_bytes:
            await _too_large_response()(scope, receive, send)
            return

        tracker = _RequestBodyTracker(
            receive,
            send,
            max_body_bytes=self.max_body_bytes,
        )

        try:
            await self.app(scope, tracker.receive_message, tracker.send_message)
        except _RequestBodyTooLarge:
            if tracker.response_started:
                raise
            await _too_large_response()(scope, receive, send)


class ServerTimingMiddleware:
    """Expose phases completed before response start as Server-Timing.

    Streaming-body work happens after HTTP headers are committed. Those late
    phases remain observable through metrics and are intentionally not buffered
    just to delay the response start.
    """

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(
        self,
        scope: Scope,
        receive: Receive,
        send: Send,
    ) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        started = time.perf_counter()
        with request_performance_context():
            async def timing_send(message: Message) -> None:
                if message["type"] == "http.response.start":
                    record_timing(REQUEST_PHASE, (time.perf_counter() - started) * 1000)
                    timing_value = get_server_timing_header()
                    if timing_value:
                        headers = MutableHeaders(scope=message)
                        existing = str(headers.get("server-timing") or "").strip()
                        headers["server-timing"] = (
                            "{}, {}".format(existing, timing_value)
                            if existing
                            else timing_value
                        )
                await send(message)

            await self.app(scope, receive, timing_send)


def install_http_middleware(app) -> None:
    app.add_middleware(
        RequestBodyLimitMiddleware,
        max_body_bytes=MAX_REQUEST_BODY_BYTES,
    )
    app.add_middleware(
        CORSMiddleware,
        allow_origins=[],
        allow_origin_regex=r".*",
        # Authentication cookies are same-origin only. Cross-origin callers
        # may use public APIs, but cannot ask the browser to attach the refresh
        # cookie.
        allow_credentials=False,
        allow_methods=["*"],
        allow_headers=[
            "Content-Type",
            "Authorization",
            "X-Workspace-Id",
            "Idempotency-Key",
            "Last-Event-ID",
            "traceparent",
        ],
    )
    app.add_middleware(ServerTimingMiddleware)
