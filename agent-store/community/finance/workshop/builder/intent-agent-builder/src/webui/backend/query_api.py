"""编排对话 API：提交、任务控制与事件推送流（L2 §4、FEAT-004/005）。

路由薄层：参数提取、Session 校验与错误映射；提交/取消/消费/分发逻辑全部在
SessionOrchestrator（orchestration.py），Orchestrator 交互在
OrchestratorClient（orchestrator_client.py）。

- ``POST /api/sessions/{id}/query``：提交本轮增量（+ 幂等键），SSE 响应
  推送本轮事件直至终态；消费任务与浏览器连接解耦（§5.1.1）；
- ``POST /api/sessions/{id}/control``：任务控制（§8）——``cancel`` 意图经
  OrchestratorClient 转发（断连触发取消级联）；确认状态经事件流
  （``kind=control``）回流，本路由不返回伪造终态；
- ``GET /api/sessions/{id}/events/stream?after_seq=``：断线重挂的会话级
  推送流，不向 Orchestrator 提交新输入（§4）。
"""

from __future__ import annotations

import json
from collections.abc import AsyncIterator
from typing import Any

from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import StreamingResponse

from webui.backend.orchestration import (
    QueryConflictError,
    SessionOrchestrator,
)
from webui.backend.sessions import SessionStore, require_session

_SSE_MEDIA_TYPE = "text/event-stream"


def _sse_frame(event: dict[str, Any]) -> str:
    """StoredEvent 形状 → SSE data 帧（前端复用同一渲染路径）。"""
    return f"data: {json.dumps(event, ensure_ascii=False)}\n\n"


def install_query_routes(app: FastAPI, store: SessionStore, orchestration: SessionOrchestrator) -> None:
    """装配编排对话路由（L2 §4）。"""

    def _require_session(session_id: str) -> None:
        """校验 id 形状与会话记录存在（软删会话不允许再提交）。"""
        require_session(store, session_id)

    @app.post("/api/sessions/{session_id}/query")
    async def submit_query(
        session_id: str,
        request: Request,
        client_submit_id: str | None = Query(default=None, max_length=128),
    ) -> StreamingResponse:
        """提交本轮增量并回流本轮事件流（§7.1）。

        请求体：``{"text": "<本轮自然语言增量>"}``；文本为必填非空。
        冲突（活跃消费中）返回 409 可操作错误；Orchestrator 不可用不在此
        处拦截——用户输入先落库，错误事件经流如实呈现（VER-005）。
        """
        _require_session(session_id)
        try:
            body = await request.json()
        except ValueError:
            body = None
        text = ""
        if isinstance(body, dict):
            text = str(body.get("text") or "").strip()
        if not text:
            raise HTTPException(status_code=400, detail="text is required")
        try:
            handle = await orchestration.submit(session_id, text=text, client_submit_id=client_submit_id)
        except QueryConflictError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc

        async def event_stream() -> AsyncIterator[str]:
            async for event in orchestration.stream_turn(session_id, user_seq=handle.user_seq):
                yield _sse_frame(event.model_dump())

        return StreamingResponse(event_stream(), media_type=_SSE_MEDIA_TYPE)

    @app.post("/api/sessions/{session_id}/control")
    async def submit_control(session_id: str, request: Request) -> dict[str, Any]:
        """任务控制（L2 §4/§8、FEAT-005）：转发 ``cancel`` 意图。

        请求体：``{"control": "cancel"}``。响应只描述受理结果，不含会话
        终态：``accepted``（有活跃轮，意图已转发）或 ``no_active_turn``
        （无活跃消费，幂等空操作）。取消确认（``kind=control`` 事件与
        ``cancelled``）由消费任务收尾经事件流回推，前端不本地伪造。
        """
        _require_session(session_id)
        try:
            body = await request.json()
        except ValueError:
            body = None
        action = ""
        if isinstance(body, dict):
            action = str(body.get("control") or "").strip()
        if action != "cancel":
            raise HTTPException(status_code=400, detail="unsupported control action")
        status = await orchestration.cancel(session_id)
        return {"session_id": session_id, "status": status}

    @app.get("/api/sessions/{session_id}/events/stream")
    async def stream_events(
        session_id: str,
        after_seq: int = Query(default=0, ge=0),
    ) -> StreamingResponse:
        """会话级事件推送流（§10.1-2）：补齐 + 增量，不触发新编排。"""
        _require_session(session_id)

        async def event_stream() -> AsyncIterator[str]:
            async for event in orchestration.stream_session(session_id, after_seq=after_seq):
                yield _sse_frame(event.model_dump())

        return StreamingResponse(event_stream(), media_type=_SSE_MEDIA_TYPE)
