"""Serve one Runtime-authorized Developer Intent Agent artifact over A2A."""

from __future__ import annotations

import argparse
import asyncio
import logging
import site
import uuid
from collections.abc import AsyncIterator, Mapping, Sequence
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import yaml

LOGGER = logging.getLogger(__name__)


def _load_service_config(path: str | Path) -> dict[str, Any]:
    """Read the private Runtime-derived config for this candidate process."""
    raw = yaml.safe_load(Path(path).read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("candidate service config must be an object")
    for field in ("agent", "listen", "a2a", "artifact_root"):
        if field not in raw:
            raise ValueError(f"candidate service config is missing {field}")
    return raw


def _build_agent(artifact_root: Path) -> Any:
    """Load only the artifact selected and authorized by Runtime."""
    source_root = artifact_root / "src"
    runtime_module = source_root / "intent_agent" / "runtime.py"
    if not runtime_module.is_file():
        raise ValueError("authorized artifact has no Intent Agent runtime")
    site.addsitedir(str(source_root))
    from intent_agent.openjiuwen_adapter import OpenJiuwenIntentAgentAdapter
    from intent_agent.runtime import create_agent

    return OpenJiuwenIntentAgentAdapter(create_agent())


def _prediction_from_response(response: Mapping[str, Any]) -> dict[str, Any]:
    """Translate the generated Agent response to Evaluation's stable payload."""
    if str(response.get("status", "")).upper() != "SUCCESS":
        error = response.get("error")
        error_code = error.get("code") if isinstance(error, Mapping) else None
        raise ValueError(str(error_code or "candidate business error"))
    result = response.get("result")
    if not isinstance(result, Mapping):
        raise ValueError("candidate response has no result")
    intents = result.get("intents")
    if not isinstance(intents, Sequence) or isinstance(intents, (str, bytes)):
        raise ValueError("candidate result has invalid intents")
    labels: list[str] = []
    for item in intents:
        if not isinstance(item, Mapping):
            raise ValueError("candidate result has invalid intent item")
        label = item.get("intent_name") or item.get("name")
        if isinstance(label, str) and label.strip():
            labels.append(label.strip())
    from evaluation_agent.contracts import encode_prediction

    return encode_prediction(labels, no_match=not labels)


async def _candidate_result(agent: Any, payload: Mapping[str, Any]) -> Any:
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import AgentResult, Artifact, Part

    task_id = str(payload.get("task_id") or uuid.uuid4().hex)
    session_id = str(payload.get("sessionId") or task_id)
    query = str(payload.get("query") or "")
    try:
        response = await agent.invoke({"query": query})
        prediction = _prediction_from_response(response)
    except Exception as exc:  # noqa: BLE001 - service boundary returns safe type only
        return AgentResult(
            task_id=task_id,
            sessionId=session_id,
            status=TaskStatus.FAILED,
            artifacts=[
                Artifact(
                    artifactId="prediction-error",
                    name="prediction-error",
                    parts=[Part(text=f"candidate failed: {type(exc).__name__}")],
                )
            ],
        )
    return AgentResult(
        task_id=task_id,
        sessionId=session_id,
        status=TaskStatus.COMPLETED,
        artifacts=[
            Artifact(
                artifactId="prediction",
                name="prediction",
                parts=[Part(data=prediction)],
            )
        ],
    )


async def _serve(config: Mapping[str, Any]) -> None:
    import uvicorn
    from fastapi import FastAPI
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    from openjiuwen.extensions.a2a.a2a_server import A2AServer

    artifact_root = Path(str(config["artifact_root"]))
    agent = _build_agent(artifact_root)
    listen = config["listen"]
    a2a = config["a2a"]
    agent_config = config["agent"]
    if not all(isinstance(value, Mapping) for value in (listen, a2a, agent_config)):
        raise ValueError("candidate service config sections must be objects")
    host = str(listen["host"])
    app_port = int(listen["port"])
    interface_url = str(a2a["interface_url"])
    parsed = urlparse(interface_url)
    a2a_host = parsed.hostname or host
    if parsed.port is None:
        raise ValueError("candidate A2A interface URL must include a port")

    app = FastAPI()

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "healthy", "app": "intent-agent-candidate"}

    async def invoke(payload: dict[str, Any]) -> Any:
        return await _candidate_result(agent, payload)

    async def stream(payload: dict[str, Any]) -> AsyncIterator[Any]:
        yield await _candidate_result(agent, payload)

    card = AgentCard(
        id=str(agent_config["id"]),
        name=str(agent_config["name"]),
        description="Runtime-authorized Intent Agent candidate",
        interface_url=interface_url,
        input_params={"type": "object", "properties": {"query": {"type": "string"}}},
        output_params={"type": "object"},
    )
    a2a_server = A2AServer(
        agent_card=card,
        adapter_id=f"{agent_config['id']}-a2a",
        invoke_handler=invoke,
        stream_handler=stream,
        interface_url=interface_url,
    )
    app_server = uvicorn.Server(uvicorn.Config(app, host=host, port=app_port, log_level="warning"))
    await asyncio.gather(
        app_server.serve(),
        a2a_server.start(host=a2a_host, port=parsed.port, log_level="warning"),
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m deployment.candidate_service")
    parser.add_argument("--config", required=True)
    args = parser.parse_args(argv)
    try:
        config = _load_service_config(args.config)
        asyncio.run(_serve(config))
    except (ImportError, OSError, TypeError, ValueError) as exc:
        LOGGER.error("candidate service failed: %s", type(exc).__name__)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
