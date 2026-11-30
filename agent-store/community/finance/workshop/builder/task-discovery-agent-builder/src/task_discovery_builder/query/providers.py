"""Authorized provider ports and deterministic reference providers."""

from __future__ import annotations

import time
from dataclasses import dataclass
from typing import Protocol

from task_discovery_builder.source import AccessContext
from task_discovery_builder.source.models import (
    AuthorizedSourceQuery,
    QueryConnectionLevel,
    SourceCapability,
    SourceQueryCandidate,
    SourceQueryReceipt,
    stable_id,
)
from task_discovery_builder.source.query_port import SourceQueryAdapter

from .models import SearchCandidate, SubQuestion


class ProviderUnavailable(RuntimeError):
    pass


def _term_matches(term: str, text: str) -> bool:
    if term == "首席专家":
        return "首席" in text and "专家" in text
    if term == "专家任命":
        return "专家" in text and any(word in text for word in ("任命", "聘任", "受聘"))
    if term == "聘任期限":
        return "聘任" in text and any(word in text for word in ("期限", "任期", "至"))
    return term in text


class QueryProvider(Protocol):
    name: str
    source_kind: str
    capability: SourceCapability

    def search(
        self,
        subquestion: SubQuestion,
        query_group: str,
        context: AccessContext,
        limit: int,
    ) -> tuple[SearchCandidate, ...]:
        ...

    def query_authorized(
        self,
        subquestion: SubQuestion,
        query_group: str,
        context: AccessContext,
        limit: int,
        *,
        round_id: str,
        attempt_key: str,
        deadline_ms: int,
    ) -> tuple[tuple[SearchCandidate, ...], SourceQueryReceipt]:
        ...

    def resolve_evidence(
        self,
        evidence_id: str,
        context: AccessContext,
    ) -> SearchCandidate | None:
        ...


@dataclass(frozen=True)
class ReferenceRecord:
    candidate: SearchCandidate
    principals: tuple[str, ...] = ("*",)
    purposes: tuple[str, ...] = ("task-discovery",)
    tenants: tuple[str, ...] = ("*",)
    withdrawn: bool = False


class InMemoryProvider:
    def __init__(
        self,
        name: str,
        source_kind: str,
        records: tuple[ReferenceRecord, ...],
        *,
        available: bool = True,
        capability: SourceCapability | None = None,
    ) -> None:
        self.name = name
        self.source_kind = source_kind
        self._records = records
        self.available = available
        selected_capability = capability or SourceCapability(
            connector_id=name,
            source_kind=source_kind,
            business_description=f"{source_kind} reference query provider",
            data_scope=f"authorized {source_kind} records",
            governance_mode="reference-snapshot",
            retrieval_modes=("keyword",),
            authority_tier="supporting",
            freshness_semantics="fixture-observed",
            authorization_mode="source-enforced",
            connection_level=QueryConnectionLevel.REFERENCE,
        )
        if selected_capability.connection_level is QueryConnectionLevel.PRODUCTION:
            raise ValueError("in-memory reference provider cannot claim production")
        self.capability = selected_capability

    def search(
        self,
        subquestion: SubQuestion,
        query_group: str,
        context: AccessContext,
        limit: int,
    ) -> tuple[SearchCandidate, ...]:
        if not self.available:
            raise ProviderUnavailable(f"{self.name} unavailable")
        if "workcase:read" not in context.scopes:
            return ()
        allowed: list[SearchCandidate] = []
        for record in self._records:
            if record.withdrawn:
                continue
            if context.purpose not in record.purposes:
                continue
            if "*" not in record.tenants and context.tenant_id not in record.tenants:
                continue
            if "*" not in record.principals and context.principal_id not in record.principals:
                continue
            text = f"{record.candidate.title}{record.candidate.summary}"
            terms = [term.strip() for term in query_group.split("+") if term.strip()]
            if terms and not all(_term_matches(term, text) for term in terms):
                continue
            allowed.append(record.candidate)
        return tuple(allowed[:limit])

    def resolve_evidence(
        self,
        evidence_id: str,
        context: AccessContext,
    ) -> SearchCandidate | None:
        if not self.available or "workcase:read" not in context.scopes:
            return None
        for record in self._records:
            if record.candidate.doc_id != evidence_id or record.withdrawn:
                continue
            if context.purpose not in record.purposes:
                continue
            if "*" not in record.tenants and context.tenant_id not in record.tenants:
                continue
            if "*" not in record.principals and context.principal_id not in record.principals:
                continue
            return record.candidate
        return None

    def query_authorized(
        self,
        subquestion: SubQuestion,
        query_group: str,
        context: AccessContext,
        limit: int,
        *,
        round_id: str,
        attempt_key: str,
        deadline_ms: int,
    ) -> tuple[tuple[SearchCandidate, ...], SourceQueryReceipt]:
        del deadline_ms
        started = time.perf_counter()
        try:
            candidates = self.search(subquestion, query_group, context, limit)
            status = "complete" if candidates else "empty"
            reason_code = "ok"
            retryable = False
        except ProviderUnavailable:
            candidates = ()
            status = "degraded"
            reason_code = "source-unavailable"
            retryable = True
        elapsed_ms = max(0, int((time.perf_counter() - started) * 1000))
        receipt = SourceQueryReceipt(
            receipt_id=stable_id("receipt", attempt_key, query_group),
            request_id=context.request_id,
            subquestion_id=subquestion.subquestion_id,
            round_id=round_id,
            connector_id=self.capability.connector_id,
            source_kind=self.source_kind,
            status=status,
            connection_level=self.capability.connection_level,
            health=self.capability.health,
            authorized_recalled=len(candidates),
            returned_candidates=len(candidates),
            elapsed_ms=elapsed_ms,
            source_version=self.capability.schema_version,
            index_version=self.capability.index_version,
            retryable=retryable,
            reason_code=reason_code,
        )
        return candidates, receipt


class SourcePortProvider:
    """M3 adapter that consumes only the M1 authorized source query port."""

    def __init__(self, adapter: SourceQueryAdapter) -> None:
        self.adapter = adapter
        self.capability = adapter.capability
        self.name = self.capability.connector_id
        self.source_kind = self.capability.source_kind

    def search(
        self,
        subquestion: SubQuestion,
        query_group: str,
        context: AccessContext,
        limit: int,
    ) -> tuple[SearchCandidate, ...]:
        candidates, _ = self.query_authorized(
            subquestion,
            query_group,
            context,
            limit,
            round_id=f"{subquestion.subquestion_id}:round-1",
            attempt_key=f"{context.request_id}:{subquestion.subquestion_id}:{query_group}",
            deadline_ms=3000,
        )
        return candidates

    def query_authorized(
        self,
        subquestion: SubQuestion,
        query_group: str,
        context: AccessContext,
        limit: int,
        *,
        round_id: str,
        attempt_key: str,
        deadline_ms: int,
    ) -> tuple[tuple[SearchCandidate, ...], SourceQueryReceipt]:
        news_conditions: dict[str, str] = {}
        if self.source_kind == "news":
            for item in subquestion.time_constraints:
                if item.startswith("news.") and "=" in item:
                    key, value = item.split("=", 1)
                    news_conditions[key.removeprefix("news.")] = value
        filters = {
            key: value for key, value in news_conditions.items()
            if key in {"published_from", "published_before"}
        }
        if self.source_kind == "news":
            for entity in subquestion.entities:
                key, separator, value = entity.partition(":")
                if separator and key in {"organization", "person", "topic"} and value:
                    filters[key] = value
        result = self.adapter.query(
            AuthorizedSourceQuery(
                request_id=context.request_id,
                query_id=context.request_id,
                subquestion_id=subquestion.subquestion_id,
                round_id=round_id,
                attempt_key=attempt_key,
                connector_id=self.capability.connector_id,
                context=context,
                query_expression=query_group,
                filters=filters,
                sort_mode=news_conditions.get("sort_mode"),
                limit=limit,
                deadline_ms=deadline_ms,
            )
        )
        candidates = tuple(self._candidate(item) for item in result.candidates)
        receipt = result.receipt
        if filters and receipt.applied_filters:
            receipt = receipt.model_copy(update={"query_time_context": {
                key: news_conditions[key]
                for key in ("base_time", "timezone") if key in news_conditions
            }})
        return candidates, receipt

    def resolve_evidence(
        self,
        evidence_id: str,
        context: AccessContext,
    ) -> SearchCandidate | None:
        resolver = getattr(self.adapter, "resolve_evidence", None)
        if not callable(resolver):
            return None
        candidate = resolver(evidence_id, context)
        if candidate is None:
            return None
        return self._candidate(candidate)

    @staticmethod
    def _candidate(item: SourceQueryCandidate) -> SearchCandidate:
        return SearchCandidate(
            doc_id=item.doc_id,
            provider=item.connector_id,
            source_kind=item.source_kind,
            title=item.title,
            summary=item.summary,
            locator=item.locator.location,
            score=item.score,
            observed_at=item.observed_at,
            valid_from=item.valid_from,
            valid_to=item.valid_to,
            source_version=item.source_version,
            content_digest=item.content_digest,
            entities=item.entities,
            attributes=item.attributes,
        )


class ProviderRegistry:
    def __init__(self, providers: tuple[QueryProvider, ...] = ()) -> None:
        self._providers = {provider.source_kind: provider for provider in providers}

    def for_source(self, source_kind: str) -> QueryProvider | None:
        return self._providers.get(source_kind)

    def names(self) -> tuple[str, ...]:
        return tuple(sorted(self._providers))

    def connection_levels(self) -> tuple[QueryConnectionLevel, ...]:
        """Return declared provider binding levels for composition-root checks."""

        return tuple(
            provider.capability.connection_level
            for provider in self._providers.values()
        )

    def capabilities(self, context: AccessContext) -> tuple[SourceCapability, ...]:
        return tuple(
            provider.capability
            for _, provider in sorted(self._providers.items())
            if provider.capability.visible_to(context)
        )

    def for_connector(self, connector_id: str) -> QueryProvider | None:
        return next(
            (
                provider
                for provider in self._providers.values()
                if provider.capability.connector_id == connector_id
            ),
            None,
        )
