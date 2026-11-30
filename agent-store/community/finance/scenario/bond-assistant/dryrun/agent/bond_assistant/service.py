"""bond-assistant HTTP 服务（health / parse / chat / sessions）。"""

from __future__ import annotations

import json
import logging
import uuid
from collections.abc import AsyncGenerator
from contextlib import asynccontextmanager
from typing import Any

from bond_quote.bond_bccp import validate_and_normalize_bccp
from bond_quote.bond_bccp_templates import list_templates_meta, render_template_for_api
from bond_quote.bond_stateless_service import run_stateless_batch
from pydantic import BaseModel

from bond_assistant.config import get_settings


class ChatBody(BaseModel):
    """对话请求体（须在模块顶层定义，否则 FastAPI 在 future annotations 下会误判为 query 参数）。"""

    query: str
    conv_id: str | None = None
    owner: str | None = None
    # UI 侧栏会话 id；多文件子会话可将消息镜像到父会话，默认与 conv_id 相同
    ui_conv_id: str | None = None
    title_hint: str | None = None
    # 写入侧栏历史的用户文案；默认用 query。多文件解析可写短摘要
    user_display: str | None = None
    persist_user: bool = True
    persist_assistant: bool = True


class SessionCreateBody(BaseModel):
    title: str | None = "新对话"
    owner: str | None = None
    conv_id: str | None = None


class SessionRenameBody(BaseModel):
    title: str
    owner: str | None = None


@asynccontextmanager
async def lifespan(fastapi_app):  # type: ignore[no-untyped-def]
    from bond_assistant.agent import initialize_bond_agent

    await initialize_bond_agent()
    yield


def create_app():
    from fastapi import Body, FastAPI, HTTPException, Query
    from fastapi.responses import JSONResponse, StreamingResponse

    application = FastAPI(title="bond-assistant", version="0.3.0", lifespan=lifespan)
    settings = get_settings()

    @application.get("/health")
    def health():
        from bond_assistant.workshop_loader import get_loaded_workshop

        loaded = get_loaded_workshop()
        llm_ok = bool(settings.llm_api_base and settings.llm_model_name)
        workshop_ok = bool(loaded.skills and loaded.mcps)
        return {
            "status": "ok" if workshop_ok else "degraded",
            "agent_id": settings.agent_id,
            "llm_configured": llm_ok,
            "workshop_loaded": workshop_ok,
            "skills": loaded.skills,
            "mcps": loaded.mcps,
            "parse_upstream": settings.parse_upstream,
            "port": settings.port,
            "checkpointer": settings.checkpointer_type,
        }

    @application.get("/api/v1/parse/templates/meta")
    def templates_meta():
        return list_templates_meta()

    @application.get("/api/v1/parse/templates/{fmt}")
    def template(fmt: str, variant: str = "empty"):
        try:
            return render_template_for_api(fmt, variant)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @application.post("/api/v1/parse/validate")
    def parse_validate(body: dict[str, Any]):
        result = validate_and_normalize_bccp(body)
        return {
            "ok": result.ok,
            "normalized": result.normalized if result.ok else None,
            "errors": result.errors,
            "warnings": result.warnings,
        }

    @application.post("/api/v1/parse/batch")
    def parse_batch(body: dict[str, Any]):
        result = validate_and_normalize_bccp(body)
        if not result.ok:
            return JSONResponse(
                status_code=400,
                content={"ok": False, "errors": result.errors, "warnings": result.warnings},
            )
        batch_result = run_stateless_batch(result.normalized)
        batch_result["warnings"] = result.warnings
        return batch_result

    @application.get("/api/v1/chat/sessions")
    def list_sessions(owner: str = Query("admin"), limit: int = Query(100)):
        from bond_assistant import chat_store

        return {"ok": True, "items": chat_store.list_conversations(owner, limit=limit)}

    @application.post("/api/v1/chat/sessions")
    def create_session(payload: SessionCreateBody = Body(...)):
        from bond_assistant import chat_store

        owner = (payload.owner or "admin").strip() or "admin"
        row = chat_store.create_conversation(owner, title=payload.title or "新对话", conv_id=payload.conv_id)
        if not row:
            raise HTTPException(status_code=500, detail="创建会话失败（请检查 MySQL / 是否已执行 init_db）")
        return {"ok": True, "item": row}

    @application.patch("/api/v1/chat/sessions/{conv_id}")
    def rename_session(conv_id: str, payload: SessionRenameBody = Body(...)):
        from bond_assistant import chat_store

        owner = (payload.owner or "admin").strip() or "admin"
        ok = chat_store.rename_conversation(owner, conv_id, payload.title)
        if not ok:
            raise HTTPException(status_code=404, detail="会话不存在或无权修改")
        return {"ok": True}

    @application.delete("/api/v1/chat/sessions/{conv_id}")
    async def delete_session(conv_id: str, owner: str = Query("admin")):
        from bond_assistant import chat_store
        from bond_assistant.agent import clear_agent_session

        owner = (owner or "admin").strip() or "admin"
        ok = chat_store.delete_conversation(owner, conv_id)
        # 清除主会话及多文件子会话（conv_id-f1 …）的 Checkpointer 记忆
        for sid in [conv_id] + [f"{conv_id}-f{i}" for i in range(1, 33)]:
            try:
                await clear_agent_session(sid)
            except Exception as exc:
                logging.getLogger(__name__).debug("clear_agent_session failed sid=%s: %s", sid, exc)
        if not ok:
            raise HTTPException(status_code=404, detail="会话不存在或无权删除")
        return {"ok": True}

    @application.get("/api/v1/chat/sessions/{conv_id}/messages")
    def session_messages(conv_id: str, owner: str = Query("admin"), limit: int = Query(500)):
        from bond_assistant import chat_store

        owner = (owner or "admin").strip() or "admin"
        return {"ok": True, "items": chat_store.list_messages(owner, conv_id, limit=limit)}

    @application.post("/api/v1/chat/stream")
    async def chat_stream(payload: ChatBody = Body(...)):
        from bond_assistant import chat_store
        from bond_assistant.agent import agent_stream

        conv_id = (payload.conv_id or "").strip() or str(uuid.uuid4())
        ui_conv_id = (payload.ui_conv_id or "").strip() or conv_id
        owner = (payload.owner or "admin").strip() or "admin"
        query = payload.query or ""
        title_hint = (payload.title_hint or "").strip() or None

        chat_store.ensure_conversation(owner, ui_conv_id, title=title_hint)
        if payload.persist_user:
            user_text = payload.user_display if payload.user_display is not None else query
            chat_store.append_message(ui_conv_id, "user", user_text, owner=owner)

        async def event_gen() -> AsyncGenerator[bytes, None]:
            final_text = ""
            chunks: list[str] = []
            try:
                async for evt in agent_stream(query, conv_id):
                    if evt.get("type") == "final_answer_chunk" and evt.get("content"):
                        chunks.append(str(evt["content"]))
                    elif evt.get("type") == "final_answer_end":
                        final_text = evt.get("content") or "".join(chunks)
                    yield ("data: " + json.dumps(evt, ensure_ascii=False) + "\n\n").encode("utf-8")
            finally:
                text = final_text or "".join(chunks)
                if payload.persist_assistant and text:
                    chat_store.append_message(ui_conv_id, "assistant", text, owner=owner)
            meta = {"type": "session_meta", "content": ui_conv_id}
            yield ("data: " + json.dumps(meta, ensure_ascii=False) + "\n\n").encode("utf-8")

        return StreamingResponse(event_gen(), media_type="text/event-stream")

    return application


app = create_app()
