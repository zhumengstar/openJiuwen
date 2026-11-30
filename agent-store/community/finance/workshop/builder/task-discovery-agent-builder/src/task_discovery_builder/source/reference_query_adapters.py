"""Deterministic, contract-consistent reference source query adapters."""

from __future__ import annotations

import time
from dataclasses import dataclass
from datetime import datetime

from pydantic import ValidationError

from .models import (
    AccessContext,
    AuthorizedSourceQuery,
    NewsQueryFilters,
    QueryConnectionLevel,
    SourceCapability,
    SourceQueryCandidate,
    SourceQueryReceipt,
    SourceQueryResult,
    stable_id,
)


def _term_matches(term: str, text: str) -> bool:
    compact = term.replace(" ", "").strip()
    if not compact:
        return True
    if compact == "首席专家":
        return "首席" in text and "专家" in text
    if compact == "专家任命":
        return "专家" in text and any(word in text for word in ("任命", "聘任", "受聘"))
    if compact == "聘任期限":
        return "聘任" in text and any(word in text for word in ("期限", "任期", "至"))
    return compact in text.replace(" ", "")


def _published_epoch(value: object) -> float | None:
    if not isinstance(value, str):
        return None
    try:
        timestamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return timestamp.timestamp() if timestamp.utcoffset() is not None else None


@dataclass(frozen=True)
class ReferenceSourceRecord:
    candidate: SourceQueryCandidate
    tenants: tuple[str, ...] = ("*",)
    principals: tuple[str, ...] = ("*",)
    purposes: tuple[str, ...] = ("task-discovery",)
    withdrawn: bool = False


class ReferenceSourceQueryAdapter:
    """In-memory reference adapter; authorization happens before body matching."""

    def __init__(
        self,
        capability: SourceCapability,
        records: tuple[ReferenceSourceRecord, ...],
        *,
        available: bool = True,
        delay_ms: int = 0,
    ) -> None:
        if capability.connection_level is QueryConnectionLevel.PRODUCTION:
            raise ValueError("reference adapter cannot claim production connection level")
        self._capability = capability
        self._records = records
        self.available = available
        self.delay_ms = max(0, delay_ms)

    @property
    def capability(self) -> SourceCapability:
        return self._capability

    def query(self, request: AuthorizedSourceQuery) -> SourceQueryResult:
        started = time.perf_counter()
        if request.context.request_id != request.request_id:
            return self._result(request, "denied", (), started, "request-context-mismatch")
        if not self.capability.visible_to(request.context):
            return self._result(request, "denied", (), started, "scope-denied")
        if not self.available:
            return self._result(request, "degraded", (), started, "source-unavailable", retryable=True)
        if not set(request.filters) <= set(self.capability.supported_filter_keys):
            return self._result(request, "blocked", (), started, "unsupported-required-filter")
        allowed_sort = (
            self.capability.source_kind == "news"
            and request.sort_mode == "published_at_desc"
            and request.sort_mode in self.capability.supported_sort_modes
        )
        if request.sort_mode and not allowed_sort:
            return self._result(request, "blocked", (), started, "unsupported-required-sort")
        try:
            news_filters = NewsQueryFilters.model_validate(request.filters) if request.filters else None
        except (ValidationError, ValueError):
            return self._result(request, "blocked", (), started, "invalid-required-filter")
        if self.delay_ms:
            time.sleep(self.delay_ms / 1000)

        authorized: list[SourceQueryCandidate] = []
        terms = tuple(
            item.strip()
            for item in request.query_expression.split("+")
            if item.strip()
        )
        for record in self._records:
            if record.withdrawn:
                continue
            if request.context.purpose not in record.purposes:
                continue
            if "*" not in record.tenants and request.context.tenant_id not in record.tenants:
                continue
            if "*" not in record.principals and request.context.principal_id not in record.principals:
                continue
            required_query_terms = record.candidate.attributes.get(
                "required_query_terms", ()
            )
            query_text = request.query_expression.replace(" ", "")
            if any(
                str(term).replace(" ", "") not in query_text
                for term in required_query_terms
            ):
                continue
            search_terms = record.candidate.attributes.get("search_terms", ())
            text = " ".join(
                (
                    record.candidate.title,
                    record.candidate.summary,
                    *(str(item) for item in search_terms),
                )
            )
            if terms and not all(_term_matches(term, text) for term in terms):
                continue
            if news_filters is not None and not self._matches_news_filters(record.candidate, news_filters):
                continue
            authorized.append(record.candidate)
        if request.sort_mode == "published_at_desc":
            dated = []
            for item in authorized:
                published = _published_epoch(item.attributes.get("published_at"))
                if published is not None:
                    dated.append((published, item))
            authorized = [item for _, item in sorted(dated, key=lambda pair: (-pair[0], pair[1].doc_id))]
        else:
            authorized.sort(key=lambda item: (-item.score, item.doc_id))
        selected = tuple(authorized[: request.limit])
        if request.sort_mode == "published_at_desc":
            selected = tuple(
                item.model_copy(update={"score": 1.0 / rank})
                for rank, item in enumerate(selected, start=1)
            )
        return self._result(
            request,
            "complete" if authorized else "empty",
            selected,
            started,
            "ok",
            authorized_recalled=len(authorized),
            applied_filters=news_filters.active() if news_filters else {},
        )

    @staticmethod
    def _matches_news_filters(candidate: SourceQueryCandidate, filters: NewsQueryFilters) -> bool:
        values = filters.active()
        if "published_from" in values:
            published = candidate.attributes.get("published_at")
            if not isinstance(published, str):
                return False
            try:
                timestamp = datetime.fromisoformat(published.replace("Z", "+00:00"))
                start = datetime.fromisoformat(values["published_from"].replace("Z", "+00:00"))
                before = datetime.fromisoformat(values["published_before"].replace("Z", "+00:00"))
            except ValueError:
                return False
            if timestamp.utcoffset() is None or not start <= timestamp < before:
                return False
        if "organization" in values and candidate.attributes.get("organization") != values["organization"]:
            return False
        haystack = f"{candidate.title} {candidate.summary}"
        return all(values[key] in haystack for key in ("person", "topic") if key in values)

    def resolve_evidence(
        self,
        evidence_id: str,
        context: AccessContext,
    ) -> SourceQueryCandidate | None:
        """Re-read one evidence record under the caller's current authorization."""

        if not self.available or not self.capability.visible_to(context):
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

    def _result(
        self,
        request: AuthorizedSourceQuery,
        status: str,
        candidates: tuple[SourceQueryCandidate, ...],
        started: float,
        reason_code: str,
        *,
        authorized_recalled: int = 0,
        retryable: bool = False,
        applied_filters: dict[str, str] | None = None,
    ) -> SourceQueryResult:
        receipt = SourceQueryReceipt(
            receipt_id=stable_id("receipt", request.attempt_key, self.capability.index_version),
            request_id=request.request_id,
            subquestion_id=request.subquestion_id,
            round_id=request.round_id,
            connector_id=self.capability.connector_id,
            source_kind=self.capability.source_kind,
            status=status,
            connection_level=self.capability.connection_level,
            health=self.capability.health,
            authorized_recalled=authorized_recalled,
            returned_candidates=len(candidates),
            elapsed_ms=max(0, int((time.perf_counter() - started) * 1000)),
            source_version=self.capability.schema_version,
            index_version=self.capability.index_version,
            retryable=retryable,
            reason_code=reason_code,
            applied_filters=applied_filters or {},
            applied_sort_mode=request.sort_mode if status in {"complete", "empty"} else None,
        )
        return SourceQueryResult(candidates=candidates, receipt=receipt)
