"""Authorized SourceQueryAdapter backed by a hybrid search projection."""

from __future__ import annotations

import math
import time

from pydantic import ValidationError

from ..models import (
    AccessContext,
    AuthorizedSourceQuery,
    NewsQueryFilters,
    QueryConnectionLevel,
    RetrievalStageReceipt,
    SourceCapability,
    SourceQueryCandidate,
    SourceQueryReceipt,
    SourceQueryResult,
    stable_id,
)
from .fusion import rrf_fuse
from .models import HybridRetrievalProfile, RetrievalHit, RetrievalMode
from .ports import EmbeddingProvider, ProjectionReadBlocked, RetrievalReranker, SearchProjectionStore


def _elapsed_ms(started: float) -> int:
    return max(0, int((time.perf_counter() - started) * 1000))


class HybridSourceQueryAdapter:
    """Keep OpenSearch and model details behind the stable authorized port."""

    def __init__(
        self,
        capability: SourceCapability,
        store: SearchProjectionStore,
        embedding_provider: EmbeddingProvider,
        *,
        profile: HybridRetrievalProfile | None = None,
        reranker: RetrievalReranker | None = None,
    ) -> None:
        self._capability = capability
        self.store = store
        self.embedding_provider = embedding_provider
        self.profile = profile or HybridRetrievalProfile(
            index_version=capability.index_version,
            embedding_dimension=embedding_provider.dimension,
        )
        if self.profile.embedding_dimension != embedding_provider.dimension:
            raise ValueError("profile and embedding provider dimensions differ")
        self.reranker = reranker
        levels: list[QueryConnectionLevel] = [
            QueryConnectionLevel(capability.connection_level),
            QueryConnectionLevel(store.connection_level),
        ]
        if self.profile.mode in {RetrievalMode.VECTOR, RetrievalMode.HYBRID}:
            levels.append(QueryConnectionLevel(embedding_provider.connection_level))
        if reranker is not None and self.profile.rerank_top_k:
            levels.append(QueryConnectionLevel(reranker.connection_level))
        level_rank = {
            QueryConnectionLevel.REFERENCE: 0,
            QueryConnectionLevel.SANDBOX: 1,
            QueryConnectionLevel.PRODUCTION: 2,
        }
        self.connection_level = min(levels, key=level_rank.__getitem__)

    @property
    def capability(self) -> SourceCapability:
        return self._capability

    def query(self, request: AuthorizedSourceQuery) -> SourceQueryResult:
        started = time.perf_counter()
        stages: list[RetrievalStageReceipt] = []
        if request.context.request_id != request.request_id:
            return self._result(
                request, (), stages, started, status="denied", reason_code="request-context-mismatch"
            )
        if not self.capability.visible_to(request.context):
            return self._result(
                request, (), stages, started, status="denied", reason_code="scope-denied"
            )
        if (
            self.capability.connection_level == QueryConnectionLevel.PRODUCTION
            and self.connection_level != QueryConnectionLevel.PRODUCTION
        ):
            return self._result(
                request,
                (),
                stages,
                started,
                status="blocked",
                reason_code="connection-level-mismatch",
            )
        if not set(request.filters) <= set(self.capability.supported_filter_keys):
            return self._result(
                request, (), stages, started, status="blocked", reason_code="unsupported-required-filter"
            )
        allowed_sort = (
            self.capability.source_kind == "news"
            and request.sort_mode == "published_at_desc"
            and request.sort_mode in self.capability.supported_sort_modes
        )
        if request.sort_mode and not allowed_sort:
            return self._result(
                request, (), stages, started, status="blocked", reason_code="unsupported-required-sort"
            )
        try:
            news_filters = NewsQueryFilters.model_validate(request.filters) if request.filters else None
        except (ValidationError, ValueError):
            return self._result(
                request, (), stages, started, status="blocked", reason_code="invalid-required-filter"
            )

        read_generation = self.store.read_generation
        if request.sort_mode == "published_at_desc":
            stage_started = time.perf_counter()
            try:
                hits = self.store.latest_news_search(
                    request.query_expression, request.context, request.limit,
                    filters=news_filters,
                )
            except Exception:
                return self._result(
                    request, (), stages, started, status="blocked",
                    reason_code="latest-news-search-unavailable", retryable=True,
                )
            stages.append(self._stage("latest-news", stage_started, output_count=len(hits)))
            candidates = tuple(
                self._candidate(hit).model_copy(update={"score": 1.0 / rank})
                for rank, hit in enumerate(hits, start=1)
            )
            return self._result(
                request, candidates, stages, started,
                status="complete" if candidates else "empty", reason_code="ok",
                authorized_recalled=len(hits), applied_filters=news_filters.active() if news_filters else {},
                read_generation=read_generation,
            )

        keyword_hits: tuple[RetrievalHit, ...] = ()
        vector_hits: tuple[RetrievalHit, ...] = ()
        degraded_reason: str | None = None
        search_limit = max(request.limit, self.profile.top_k)

        if self.profile.mode in {RetrievalMode.KEYWORD, RetrievalMode.HYBRID}:
            stage_started = time.perf_counter()
            try:
                keyword_hits = self.store.keyword_search(
                    request.query_expression, request.context, search_limit,
                    **({"filters": news_filters} if news_filters is not None else {}),
                )
            except Exception:
                stages.append(
                    self._stage(
                        "keyword",
                        stage_started,
                        status="blocked",
                        reason_code="keyword-unavailable",
                    )
                )
                return self._result(
                    request,
                    (),
                    stages,
                    started,
                    status="blocked",
                    reason_code="keyword-unavailable",
                    retryable=True,
                )
            stages.append(
                self._stage(
                    "keyword",
                    stage_started,
                    output_count=len(keyword_hits),
                )
            )

        if self.profile.mode in {RetrievalMode.VECTOR, RetrievalMode.HYBRID}:
            stage_started = time.perf_counter()
            try:
                vectors = self.embedding_provider.embed((request.query_expression,))
                if len(vectors) != 1 or len(vectors[0]) != self.profile.embedding_dimension:
                    raise ValueError("embedding dimension mismatch")
                stages.append(
                    self._stage(
                        "embedding",
                        stage_started,
                        input_count=1,
                        output_count=1,
                        provider=self.embedding_provider.provider,
                        model=self.embedding_provider.model,
                    )
                )
                stage_started = time.perf_counter()
                vector_hits = self.store.vector_search(
                    vectors[0], request.context, search_limit,
                    **({"filters": news_filters} if news_filters is not None else {}),
                )
                stages.append(
                    self._stage(
                        "vector",
                        stage_started,
                        input_count=1,
                        output_count=len(vector_hits),
                    )
                )
            except Exception:
                stages.append(
                    self._stage(
                        "vector",
                        stage_started,
                        status="degraded",
                        provider=self.embedding_provider.provider,
                        model=self.embedding_provider.model,
                        reason_code="embedding-or-vector-unavailable",
                    )
                )
                if self.profile.vector_required or not self.profile.allow_keyword_fallback:
                    return self._result(
                        request,
                        (),
                        stages,
                        started,
                        status="blocked",
                        reason_code="mandatory-vector-unavailable",
                        retryable=True,
                    )
                degraded_reason = "keyword-fallback"

        fusion_started = time.perf_counter()
        if self.profile.mode is RetrievalMode.KEYWORD or degraded_reason:
            hits = keyword_hits[: self.profile.top_k]
        elif self.profile.mode is RetrievalMode.VECTOR:
            hits = vector_hits[: self.profile.top_k]
        else:
            hits = rrf_fuse(
                keyword_hits,
                vector_hits,
                rrf_k=self.profile.rrf_k,
                limit=self.profile.top_k,
            )
            stages.append(
                self._stage(
                    "rrf",
                    fusion_started,
                    input_count=len(keyword_hits) + len(vector_hits),
                    output_count=len(hits),
                )
            )

        if self.reranker is not None and hits and self.profile.rerank_top_k:
            stage_started = time.perf_counter()
            try:
                rerank_input = tuple(hits[: self.profile.rerank_top_k])
                returned_head = self.reranker.rerank(
                    request.query_expression,
                    rerank_input,
                )
                allowed = {item.chunk.chunk_id: item for item in rerank_input}
                seen: set[str] = set()
                safe_head: list[RetrievalHit] = []
                for returned in returned_head:
                    chunk_id = returned.chunk.chunk_id
                    score = (
                        returned.reranker_score
                        if returned.reranker_score is not None
                        else returned.score
                    )
                    if chunk_id not in allowed or chunk_id in seen or not math.isfinite(score):
                        raise ValueError("invalid-reranker-output")
                    seen.add(chunk_id)
                    safe_head.append(
                        allowed[chunk_id].model_copy(update={"reranker_score": score})
                    )
                head = tuple(safe_head)
                tail_ids = {item.chunk.chunk_id for item in head}
                hits = head + tuple(item for item in hits if item.chunk.chunk_id not in tail_ids)
                stages.append(
                    self._stage(
                        "reranker",
                        stage_started,
                        input_count=min(len(hits), self.profile.rerank_top_k),
                        output_count=len(head),
                        provider=self.reranker.provider,
                        model=self.reranker.model,
                    )
                )
            except Exception:
                degraded_reason = degraded_reason or "reranker-unavailable"
                stages.append(
                    self._stage(
                        "reranker",
                        stage_started,
                        status="degraded",
                        input_count=min(len(hits), self.profile.rerank_top_k),
                        provider=self.reranker.provider,
                        model=self.reranker.model,
                        reason_code="reranker-unavailable",
                    )
                )

        candidates = tuple(self._candidate(hit) for hit in hits[: request.limit])
        return self._result(
            request,
            candidates,
            stages,
            started,
            status="degraded" if degraded_reason else ("complete" if candidates else "empty"),
            reason_code=degraded_reason or "ok",
            authorized_recalled=len(hits),
            applied_filters=news_filters.active() if news_filters else {},
            read_generation=read_generation,
        )

    def resolve_evidence(
        self,
        evidence_id: str,
        context: AccessContext,
    ) -> SourceQueryCandidate | None:
        """Always re-read and re-authorize; never serve a cached candidate body."""

        if not self.capability.visible_to(context):
            return None
        try:
            read_generation = self.store.read_generation
            chunk = self.store.resolve(evidence_id, context)
            self._check_generation(read_generation)
        except ProjectionReadBlocked:
            return None
        if chunk is None:
            return None
        return self._candidate(RetrievalHit(chunk=chunk, score=1.0))

    def _check_generation(self, expected: tuple[str | None, int]) -> None:
        self.store.check_readable()
        if expected[0] is None or self.store.read_generation != expected:
            raise ProjectionReadBlocked("projection-generation-changed")

    def _candidate(self, hit: RetrievalHit) -> SourceQueryCandidate:
        chunk = hit.chunk
        return SourceQueryCandidate(
            candidate_id=stable_id("candidate", chunk.chunk_id, self.profile.profile_version),
            doc_id=chunk.chunk_id,
            connector_id=chunk.connector_id,
            source_kind=chunk.source_kind,
            title=chunk.title,
            summary=chunk.text,
            locator=chunk.locator,
            source_version=chunk.source_version,
            score=hit.reranker_score if hit.reranker_score is not None else hit.score,
            observed_at=chunk.observed_at,
            content_digest=chunk.content_digest,
            attributes={
                "document_id": chunk.document_id,
                "chunk_ordinal": chunk.chunk_ordinal,
                "keyword_rank": hit.keyword_rank,
                "vector_rank": hit.vector_rank,
                **{
                    key: chunk.metadata[key]
                    for key in ("published_at", "organization", "category")
                    if key in chunk.metadata
                },
            },
        )

    def _stage(
        self,
        name: str,
        started: float,
        *,
        status: str = "complete",
        input_count: int = 0,
        output_count: int = 0,
        provider: str | None = None,
        model: str | None = None,
        reason_code: str = "ok",
    ) -> RetrievalStageReceipt:
        return RetrievalStageReceipt(
            stage=name,
            status=status,
            elapsed_ms=_elapsed_ms(started),
            input_count=input_count,
            output_count=output_count,
            provider=provider,
            model=model,
            index_version=self.profile.index_version,
            profile_version=self.profile.profile_version,
            reason_code=reason_code,
        )

    def _result(
        self,
        request: AuthorizedSourceQuery,
        candidates: tuple[SourceQueryCandidate, ...],
        stages: list[RetrievalStageReceipt],
        started: float,
        *,
        status: str,
        reason_code: str,
        authorized_recalled: int = 0,
        retryable: bool = False,
        applied_filters: dict[str, str] | None = None,
        read_generation: tuple[str | None, int] | None = None,
    ) -> SourceQueryResult:
        if candidates:
            try:
                if read_generation is None:
                    raise ProjectionReadBlocked("projection-generation-changed")
                self._check_generation(read_generation)
            except ProjectionReadBlocked as exc:
                candidates = ()
                authorized_recalled = 0
                status, reason_code, retryable = "blocked", "projection-sync-pending", True
                if str(exc) == "projection-generation-changed":
                    reason_code = "projection-generation-changed"
        return SourceQueryResult(
            candidates=candidates,
            receipt=SourceQueryReceipt(
                receipt_id=stable_id(
                    "receipt",
                    request.attempt_key,
                    self.profile.index_version,
                    self.profile.profile_version,
                ),
                request_id=request.request_id,
                subquestion_id=request.subquestion_id,
                round_id=request.round_id,
                connector_id=self.capability.connector_id,
                source_kind=self.capability.source_kind,
                status=status,
                connection_level=self.connection_level,
                health=self.capability.health,
                authorized_recalled=authorized_recalled,
                returned_candidates=len(candidates),
                elapsed_ms=_elapsed_ms(started),
                source_version=self.capability.schema_version,
                index_version=self.profile.index_version,
                retryable=retryable,
                reason_code=reason_code,
                retrieval_stages=tuple(stages),
                applied_filters=applied_filters or {},
                applied_sort_mode=request.sort_mode if status in {"complete", "empty"} else None,
            ),
        )
