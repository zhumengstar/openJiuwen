"""Explicit, read-only health probing for Builder input services."""

from __future__ import annotations

import asyncio
from typing import Protocol

import httpx

from .models import BuilderRequest, InputIssue


def _health_url(base_url: str) -> str:
    """Build the health endpoint from one validated service base URL."""

    return "/".join((base_url.rstrip("/"), "health"))


class ServiceProbe(Protocol):
    async def probe(self, request: BuilderRequest) -> list[InputIssue]:
        ...


class HttpServiceProbe:
    def __init__(self, *, timeout: float = 5, client: httpx.AsyncClient | None = None) -> None:
        self._timeout = timeout
        self._client = client

    @property
    def timeout(self):
        return self._timeout

    @property
    def client(self):
        return self._client

    async def probe(self, request: BuilderRequest) -> list[InputIssue]:
        targets = (
            (
                "relationship_graph_descriptor.base_url",
                _health_url(str(request.relationship_graph_descriptor.base_url)),
            ),
            (
                "schedule_system_descriptor.base_url",
                _health_url(str(request.schedule_system_descriptor.base_url)),
            ),
        )
        own_client = self._client is None
        client = self._client or httpx.AsyncClient(timeout=self._timeout)
        try:
            results = await asyncio.gather(*(self._check(client, field, url) for field, url in targets))
            return [issue for issue in results if issue is not None]
        finally:
            if own_client:
                await client.aclose()

    @staticmethod
    async def _check(client: httpx.AsyncClient, field: str, url: str) -> InputIssue | None:
        try:
            response = await client.get(url)
            response.raise_for_status()
            body = response.json()
            if str(body.get("status", "")).upper() not in {"UP", "OK", "HEALTHY"}:
                raise ValueError("health payload does not report an UP status")
        except (httpx.HTTPError, ValueError) as exc:
            return InputIssue(
                code="SERVICE_UNAVAILABLE",
                field=field,
                message=f"health probe failed: {type(exc).__name__}",
            )
        return None
