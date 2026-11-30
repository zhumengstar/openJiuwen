"""quant-factor-mining HTTP 服务（health / chat）。"""

from __future__ import annotations

import json
import uuid
from collections.abc import AsyncGenerator
from contextlib import asynccontextmanager
from typing import Any

from pydantic import BaseModel


class ChatBody(BaseModel):
    """对话请求体（须在模块顶层定义，否则 FastAPI 在 future annotations 下会误判为 query 参数）。"""

    query: str
    conv_id: str | None = None
    demo: bool | None = None
    context: dict[str, Any] | None = None


@asynccontextmanager
async def lifespan(fastapi_app):  # type: ignore[no-untyped-def]
    from quant_factor_mining.agent import initialize_quant_factor_agent

    await initialize_quant_factor_agent()
    yield


def create_app():
    from fastapi import Body, FastAPI
    from fastapi.responses import StreamingResponse

    from quant_factor_mining.config import get_settings

    application = FastAPI(title="quant-factor-mining", version="0.2.0", lifespan=lifespan)
    settings = get_settings()

    @application.get("/health")
    def health():
        from quant_factor_mining.workshop_loader import get_loaded_workshop

        loaded = get_loaded_workshop()
        llm_ok = bool(settings.llm_api_base and settings.llm_model_name)
        workshop_ok = bool(loaded.skills)
        return {
            "status": "ok" if workshop_ok else "degraded",
            "agent_id": settings.agent_id,
            "llm_configured": llm_ok,
            "workshop_loaded": workshop_ok,
            "skills": loaded.skills,
            "skill_sources": getattr(loaded, "skill_sources", []),
            "demo_mode": settings.demo_mode,
            "port": settings.port,
        }

    @application.post("/api/v1/chat/stream")
    async def chat_stream(payload: ChatBody = Body(...)):
        from quant_factor_mining.agent import agent_stream

        conv_id = payload.conv_id or str(uuid.uuid4())
        ctx = dict(payload.context or {})
        if payload.demo is not None:
            ctx["demo"] = bool(payload.demo)

        async def event_gen() -> AsyncGenerator[bytes, None]:
            async for evt in agent_stream(payload.query, conv_id, context=ctx):
                yield ("data: " + json.dumps(evt, ensure_ascii=False) + "\n\n").encode("utf-8")

        return StreamingResponse(event_gen(), media_type="text/event-stream")

    return application


app = create_app()
