"""bond-assistant HTTP 服务（health / parse / chat）。"""

from __future__ import annotations

import json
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


@asynccontextmanager
async def lifespan(fastapi_app):  # type: ignore[no-untyped-def]
    from bond_assistant.agent import initialize_bond_agent

    await initialize_bond_agent()
    yield


def create_app():
    from fastapi import Body, FastAPI, HTTPException
    from fastapi.responses import JSONResponse, StreamingResponse

    application = FastAPI(title="bond-assistant", version="0.2.0", lifespan=lifespan)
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
            "skill_sources": getattr(loaded, "skill_sources", []),
            "mcp_sources": getattr(loaded, "mcp_sources", []),
            "parse_upstream": settings.parse_upstream or None,
            "port": settings.port,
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

    @application.post("/api/v1/chat/stream")
    async def chat_stream(payload: ChatBody = Body(...)):
        from bond_assistant.agent import agent_stream

        conv_id = payload.conv_id or str(uuid.uuid4())

        async def event_gen() -> AsyncGenerator[bytes, None]:
            async for evt in agent_stream(payload.query, conv_id):
                yield ("data: " + json.dumps(evt, ensure_ascii=False) + "\n\n").encode("utf-8")

        return StreamingResponse(event_gen(), media_type="text/event-stream")

    return application


app = create_app()
