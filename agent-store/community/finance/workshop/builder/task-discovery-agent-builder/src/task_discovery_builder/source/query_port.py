"""Stable authorized query port owned by the source boundary."""

from __future__ import annotations

from typing import Protocol

from .models import (
    AccessContext,
    AuthorizedSourceQuery,
    SourceCapability,
    SourceQueryCandidate,
    SourceQueryResult,
)


class SourceQueryAdapter(Protocol):
    """Concrete sources implement this port behind their final authorization."""

    @property
    def capability(self) -> SourceCapability:
        ...

    def query(self, request: AuthorizedSourceQuery) -> SourceQueryResult:
        ...

    def resolve_evidence(
        self,
        evidence_id: str,
        context: AccessContext,
    ) -> SourceQueryCandidate | None:
        ...


class AuthorizedQueryGateway:
    """Expose only capabilities queryable by the current access context."""

    def __init__(self, adapters: tuple[SourceQueryAdapter, ...] = ()) -> None:
        self._adapters = {
            adapter.capability.connector_id: adapter for adapter in adapters
        }

    def capabilities(self, context: AccessContext) -> tuple[SourceCapability, ...]:
        return tuple(
            adapter.capability
            for _, adapter in sorted(self._adapters.items())
            if adapter.capability.visible_to(context)
        )

    def for_connector(
        self, connector_id: str, context: AccessContext
    ) -> SourceQueryAdapter | None:
        adapter = self._adapters.get(connector_id)
        if adapter is None or not adapter.capability.visible_to(context):
            return None
        return adapter

    def query(self, request: AuthorizedSourceQuery) -> SourceQueryResult:
        adapter = self.for_connector(request.connector_id, request.context)
        if adapter is None:
            raise PermissionError("source query denied")
        return adapter.query(request)
