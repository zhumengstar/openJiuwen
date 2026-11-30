"""Test-only process launcher for the real openJiuwen Runtime AgentApp."""

from __future__ import annotations

import asyncio
import os
from pathlib import Path

import uvicorn

from intent_ingestion.runtime import (
    ModelSettings,
    create_intent_ingestion_agent,
    create_runtime_app,
)


def main() -> None:
    agent = create_intent_ingestion_agent(
        storage_root=Path(os.environ["INTENT_E2E_STORAGE_ROOT"]),
        material_root=Path(os.environ["INTENT_E2E_MATERIAL_ROOT"]),
        settings=ModelSettings(
            provider="openai",
            model="intent-e2e-model",
            api_base=os.environ["INTENT_E2E_MODEL_API_BASE"],
            api_key=os.environ["INTENT_E2E_MODEL_API_KEY"],
            verify_ssl=False,
            timeout=float(os.getenv("INTENT_E2E_MODEL_TIMEOUT", "2")),
            temperature=0,
        ),
    )
    runtime = create_runtime_app(agent)
    server = uvicorn.Server(
        uvicorn.Config(
            runtime.app,
            host=os.getenv("INTENT_E2E_RUNTIME_HOST", "127.0.0.1"),
            port=int(os.environ["INTENT_E2E_RUNTIME_PORT"]),
            log_level="warning",
            access_log=False,
        )
    )

    @runtime.app.post("/__e2e__/shutdown")
    async def shutdown() -> dict[str, str]:
        asyncio.get_running_loop().call_later(
            0.05,
            setattr,
            server,
            "should_exit",
            True,
        )
        return {"status": "stopping"}

    server.run()


if __name__ == "__main__":
    main()
