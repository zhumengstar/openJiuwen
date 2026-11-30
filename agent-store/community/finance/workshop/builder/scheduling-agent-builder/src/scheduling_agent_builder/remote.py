"""A2A clients implementing the local Developer/Orchestrator typed interfaces."""

from __future__ import annotations

import json
import os
import uuid
from collections.abc import Mapping
from contextlib import aclosing
from typing import Any, Protocol

from .data_factory import SchedulingDataDelivery, SchedulingGenerationRequest
from .evaluation import SchedulingEvaluationRequest, SchedulingEvaluationResult
from .models import BuilderRequest, BuildResult, DeveloperDelegation, DeveloperResult


class A2ATransport(Protocol):
    async def invoke(self, inputs: dict[str, Any]) -> Any:
        ...

    async def close(self) -> None:
        ...


class A2ADeveloperClient:
    def __init__(self, transport: A2ATransport) -> None:
        self._transport = transport

    @classmethod
    async def connect(cls, base_url: str) -> A2ADeveloperClient:
        return cls(await OpenJiuwenDiscoveredTransport.connect(base_url))

    async def develop(self, request: DeveloperDelegation) -> DeveloperResult:
        response = await self._transport.invoke(
            {
                "query": "Execute the trusted Scheduling Developer delegation",
                "conversation_id": request.builder_session_id,
                "delegation": request.model_dump(mode="json"),
            }
        )
        envelope = extract_a2a_envelope(response)
        if envelope.get("kind") != "developer_result":
            raise RuntimeError(_remote_error(envelope))
        return DeveloperResult.model_validate(envelope.get("payload"))

    async def close(self) -> None:
        await self._transport.close()


class A2AOrchestratorClient:
    def __init__(self, transport: A2ATransport) -> None:
        self._transport = transport

    @classmethod
    async def connect(cls, base_url: str) -> A2AOrchestratorClient:
        return cls(await OpenJiuwenDiscoveredTransport.connect(base_url))

    async def build(self, request: BuilderRequest) -> BuildResult:
        response = await self._transport.invoke(
            {
                "query": "Execute the trusted Scheduling Builder request",
                "conversation_id": uuid.uuid4().hex,
                "builder_request": request.model_dump(mode="json"),
            }
        )
        envelope = extract_a2a_envelope(response)
        if envelope.get("kind") != "build_result":
            raise RuntimeError(_remote_error(envelope))
        return BuildResult.model_validate(envelope.get("payload"))

    async def close(self) -> None:
        await self._transport.close()


class A2ADataFactoryClient:
    def __init__(self, transport: A2ATransport) -> None:
        self._transport = transport

    @classmethod
    async def connect(cls, base_url: str) -> A2ADataFactoryClient:
        return cls(await OpenJiuwenDiscoveredTransport.connect(base_url))

    async def generate(self, request: SchedulingGenerationRequest) -> SchedulingDataDelivery:
        response = await self._transport.invoke(
            {
                "query": "Execute the trusted Scheduling data generation request",
                "conversation_id": request.builder_task_id,
                "generation_request": request.model_dump(mode="json"),
            }
        )
        envelope = extract_a2a_envelope(response)
        if envelope.get("kind") != "data_delivery":
            raise RuntimeError(_remote_error(envelope))
        return SchedulingDataDelivery.model_validate(envelope.get("payload"))

    async def close(self) -> None:
        await self._transport.close()


class A2AEvaluationClient:
    def __init__(self, transport: A2ATransport) -> None:
        self._transport = transport

    @classmethod
    async def connect(cls, base_url: str) -> A2AEvaluationClient:
        return cls(await OpenJiuwenDiscoveredTransport.connect(base_url))

    async def evaluate(self, request: SchedulingEvaluationRequest) -> SchedulingEvaluationResult:
        response = await self._transport.invoke(
            {
                "query": "Execute the trusted Scheduling evaluation request",
                "conversation_id": request.builder_session_id,
                "evaluation_request": request.model_dump(mode="json"),
            }
        )
        envelope = extract_a2a_envelope(response)
        if envelope.get("kind") != "evaluation_result":
            raise RuntimeError(_remote_error(envelope))
        return SchedulingEvaluationResult.model_validate(envelope.get("payload"))

    async def close(self) -> None:
        await self._transport.close()


class OpenJiuwenDiscoveredTransport:
    """A2A 1.0 transport using standard Agent Card discovery."""

    def __init__(self, client: Any) -> None:
        self._client = client

    @property
    def client(self):
        return self._client

    @classmethod
    async def connect(cls, base_url: str) -> OpenJiuwenDiscoveredTransport:
        try:
            import httpx
            from a2a.client import ClientConfig, ClientFactory
        except ImportError as exc:
            raise RuntimeError("Install openjiuwen-finance-scheduling-agent-builder[a2a] to use A2A") from exc
        timeout_seconds = _a2a_timeout_seconds()
        http_client = httpx.AsyncClient(timeout=httpx.Timeout(timeout_seconds, connect=min(timeout_seconds, 10.0)))
        try:
            client = await ClientFactory(ClientConfig(httpx_client=http_client)).create_from_url(base_url.rstrip("/"))
        except Exception:
            await http_client.aclose()
            raise
        return cls(client)

    async def invoke(self, inputs: dict[str, Any]) -> Any:
        from openjiuwen.extensions.a2a.a2a_transformer import A2ATransformer

        request = A2ATransformer.to_a2a_request(inputs)
        latest_with_artifacts = None
        latest = None
        stream = self._client.send_message(request)
        async with aclosing(stream):
            async for event in stream:
                latest = A2ATransformer.from_a2a_response(event)
                if getattr(latest, "artifacts", None):
                    latest_with_artifacts = latest
        return latest_with_artifacts or latest

    async def close(self) -> None:
        await self._client.close()


def extract_a2a_envelope(response: Any) -> dict[str, Any]:
    if isinstance(response, Mapping):
        candidate = response.get("envelope", response)
        if isinstance(candidate, Mapping):
            return dict(candidate)
    for artifact in reversed(list(getattr(response, "artifacts", None) or [])):
        for part in reversed(list(getattr(artifact, "parts", None) or [])):
            data = getattr(part, "data", None)
            if isinstance(data, Mapping):
                return dict(data)
            text = getattr(part, "text", None)
            if isinstance(text, str):
                try:
                    value = json.loads(text)
                except json.JSONDecodeError:
                    continue
                if isinstance(value, Mapping):
                    return dict(value)
    raise RuntimeError("A2A response did not contain a typed Builder result")


def _remote_error(envelope: Mapping[str, Any]) -> str:
    payload = envelope.get("payload")
    if isinstance(payload, Mapping):
        code = str(payload.get("code") or "REMOTE_AGENT_FAILED")
        message = str(payload.get("message") or "remote Builder Agent failed")
        return f"{code}: {message}"
    return "REMOTE_AGENT_FAILED: remote Builder Agent returned an invalid result"


def _a2a_timeout_seconds() -> float:
    raw = os.getenv("SCHEDULING_BUILDER_A2A_TIMEOUT_SECONDS", "300")
    try:
        value = float(raw)
    except ValueError as exc:
        raise ValueError("SCHEDULING_BUILDER_A2A_TIMEOUT_SECONDS must be numeric") from exc
    if value <= 0:
        raise ValueError("SCHEDULING_BUILDER_A2A_TIMEOUT_SECONDS must be positive")
    return value
