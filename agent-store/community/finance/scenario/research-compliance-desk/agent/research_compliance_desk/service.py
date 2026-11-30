import json
import uuid
from collections.abc import AsyncGenerator
from contextlib import asynccontextmanager
from typing import Any

from pydantic import BaseModel


class ChatBody(BaseModel):
    query: str = ""
    conv_id: str | None = None
    attachments: list[dict[str, Any]] | None = None


@asynccontextmanager
async def lifespan(_app):
    from research_compliance_desk.agent import initialize_agent

    await initialize_agent()
    yield


def create_app():
    from fastapi import Body, FastAPI, File, UploadFile
    from fastapi.responses import FileResponse, StreamingResponse
    from fastapi.staticfiles import StaticFiles

    from research_compliance_desk.attachment_io import build_query_with_attachments, extract_bytes
    from research_compliance_desk.config import assistant_root, get_settings
    from research_compliance_desk.skill_labels import catalog_from_dirs

    settings = get_settings()
    root = assistant_root()
    frontend = root / "frontend"
    mount_ui = bool(settings.serve_frontend and frontend.is_dir())
    application = FastAPI(title="research-compliance-desk", version="0.1.0", lifespan=lifespan)

    @application.get("/health")
    def health():
        from research_compliance_desk.workshop_loader import get_loaded_workshop

        loaded = get_loaded_workshop()
        catalog = (
            catalog_from_dirs(list(loaded.skill_dirs))
            if loaded.skill_dirs
            else [{"id": s, "title_zh": s} for s in loaded.skills]
        )
        return {
            "status": "ok" if loaded.skills else "degraded",
            "agent_id": settings.agent_id,
            "agent_name_zh": settings.agent_name,
            "demo_mode": settings.demo_mode,
            "skills": loaded.skills,
            "skill_catalog": catalog,
            "port": settings.port,
            "serve_frontend": mount_ui,
        }

    @application.get("/api/v1/skills")
    def skills_api():
        from research_compliance_desk.workshop_loader import get_loaded_workshop

        loaded = get_loaded_workshop()
        return {"skills": loaded.skills, "skill_catalog": catalog_from_dirs(list(loaded.skill_dirs))}

    @application.post("/api/v1/upload")
    async def upload(files: list[UploadFile] = File(...)):
        items = []
        errors = []
        for f in files:
            raw = await f.read()
            item = extract_bytes(f.filename or "upload", raw)
            if not item.get("text") and item.get("note"):
                errors.append(f"{item['filename']}: {item['note']}")
            items.append(item)
        return {"items": items, "errors": errors}

    @application.post("/api/v1/chat/stream")
    async def chat_stream(payload: ChatBody = Body(...)):
        from research_compliance_desk.agent import agent_stream

        conv_id = payload.conv_id or str(uuid.uuid4())
        query = build_query_with_attachments(payload.query or "", payload.attachments or [])

        async def gen() -> AsyncGenerator[bytes, None]:
            async for evt in agent_stream(query, conv_id):
                yield ("data: " + json.dumps(evt, ensure_ascii=False) + "\n\n").encode("utf-8")

        return StreamingResponse(gen(), media_type="text/event-stream")

    if mount_ui:

        @application.get("/")
        def index_page():
            return FileResponse(frontend / "index.html")

        application.mount("/static", StaticFiles(directory=str(frontend)), name="frontend-static")
    return application


app = create_app()
