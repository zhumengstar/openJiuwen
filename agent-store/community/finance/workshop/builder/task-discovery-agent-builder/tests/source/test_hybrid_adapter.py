from __future__ import annotations

from task_discovery_builder.source.hybrid import (
    DeterministicEmbeddingProvider,
    HybridRetrievalProfile,
    HybridSourceQueryAdapter,
    InMemorySearchProjection,
    RawDocument,
    RetrievalHit,
    RetrievalMode,
    build_chunks,
)
from task_discovery_builder.source.models import (
    AccessContext,
    AuthorizedSourceQuery,
    EvidenceLocator,
    QueryConnectionLevel,
    SourceCapability,
)


def _context(principal: str = "user-001", *, request_id: str = "request-001") -> AccessContext:
    return AccessContext(
        tenant_id="bank-a",
        principal_id=principal,
        purpose="task-discovery",
        scopes=("workcase:read",),
        policy_version="policy-v1",
        request_id=request_id,
    )


def _document(principal: str, document_id: str) -> RawDocument:
    return RawDocument(
        tenant_id="bank-a",
        connector_id="document-hybrid",
        source_kind="document",
        document_id=document_id,
        source_version="v1",
        title="复盘材料对外共享制度",
        content="复盘材料对外共享前应完成脱敏与审批。",
        locator=EvidenceLocator(
            source_system="document",
            record_id=document_id,
            location=f"制度库/{document_id}#page=2",
            source_version="v1",
        ),
        observed_at="2026-09-19T12:00:00Z",
        allowed_principals=(principal,),
    )


def _adapter(
    *,
    provider=None,
    vector_required: bool = False,
    mode: RetrievalMode = RetrievalMode.HYBRID,
    reranker=None,
    capability_level: QueryConnectionLevel = QueryConnectionLevel.SANDBOX,
    store_level: QueryConnectionLevel = QueryConnectionLevel.REFERENCE,
    embedding_level: QueryConnectionLevel | None = None,
) -> HybridSourceQueryAdapter:
    embedding = provider or DeterministicEmbeddingProvider(dimension=8)
    if embedding_level is not None:
        embedding.connection_level = embedding_level
    store = InMemorySearchProjection()
    store.connection_level = store_level
    chunks = build_chunks(
        (_document("user-001", "visible"), _document("user-999", "hidden")),
        DeterministicEmbeddingProvider(dimension=8),
    )
    store.publish("v1", chunks)
    capability = SourceCapability(
        connector_id="document-hybrid",
        source_kind="document",
        business_description="制度与专业知识",
        data_scope="有权制度文档",
        governance_mode="source-owned-rag",
        retrieval_modes=("keyword", "vector", "hybrid"),
        authority_tier="authoritative",
        freshness_semantics="source-versioned",
        authorization_mode="source-enforced",
        connection_level=capability_level,
        index_version="v1",
    )
    return HybridSourceQueryAdapter(
        capability,
        store,
        embedding,
        profile=HybridRetrievalProfile(
            index_version="v1",
            embedding_dimension=8,
            mode=mode,
            vector_required=vector_required,
            allow_keyword_fallback=not vector_required,
        ),
        reranker=reranker,
    )


def _request(context: AccessContext) -> AuthorizedSourceQuery:
    return AuthorizedSourceQuery(
        request_id=context.request_id,
        query_id="query-001",
        subquestion_id="sq-001",
        round_id="sq-001:round-1",
        attempt_key="attempt-001",
        connector_id="document-hybrid",
        context=context,
        query_expression="复盘 材料 对外 共享",
    )


def test_hybrid_adapter_returns_only_authorized_candidates_and_stages() -> None:
    adapter = _adapter()
    result = adapter.query(_request(_context()))
    assert len(result.candidates) == 1
    assert result.candidates[0].locator.record_id == "visible"
    assert [item.stage for item in result.receipt.retrieval_stages] == [
        "keyword",
        "embedding",
        "vector",
        "rrf",
    ]
    assert result.receipt.authorized_recalled == 1
    assert result.receipt.connection_level == QueryConnectionLevel.REFERENCE
    assert "hidden" not in result.model_dump_json()


def test_keyword_and_vector_profiles_execute_only_their_declared_branch() -> None:
    keyword = _adapter(mode=RetrievalMode.KEYWORD).query(_request(_context()))
    vector = _adapter(mode=RetrievalMode.VECTOR).query(_request(_context()))
    assert [item.stage for item in keyword.receipt.retrieval_stages] == ["keyword"]
    assert [item.stage for item in vector.receipt.retrieval_stages] == [
        "embedding",
        "vector",
    ]
    assert {item.locator.record_id for item in keyword.candidates} == {"visible"}
    assert {item.locator.record_id for item in vector.candidates} == {"visible"}


class ReverseReranker:
    provider = "test-reranker"
    model = "reverse-v1"
    connection_level = QueryConnectionLevel.REFERENCE

    @staticmethod
    def rerank(query, hits):  # type: ignore[no-untyped-def]
        del query
        return tuple(reversed(hits))


def test_optional_reranker_is_recorded_after_authorized_fusion() -> None:
    result = _adapter(reranker=ReverseReranker()).query(_request(_context()))
    stage = result.receipt.retrieval_stages[-1]
    assert stage.stage == "reranker"
    assert stage.provider == "test-reranker"
    assert stage.input_count == 1


class InjectingReranker:
    provider = "test-reranker"
    model = "injecting-v1"
    connection_level = QueryConnectionLevel.REFERENCE

    def __init__(self) -> None:
        self.hidden = build_chunks(
            (_document("user-999", "injected"),),
            DeterministicEmbeddingProvider(dimension=8),
        )[0]

    def rerank(self, query, hits):  # type: ignore[no-untyped-def]
        del query, hits
        return (RetrievalHit(chunk=self.hidden, score=999.0),)


def test_reranker_cannot_inject_a_candidate_outside_authorized_input() -> None:
    result = _adapter(reranker=InjectingReranker()).query(_request(_context()))
    assert result.receipt.status == "degraded"
    assert result.receipt.reason_code == "reranker-unavailable"
    assert {item.locator.record_id for item in result.candidates} == {"visible"}
    assert "injected" not in result.model_dump_json()


def test_evidence_is_reauthorized_against_current_context() -> None:
    adapter = _adapter()
    candidate = adapter.query(_request(_context())).candidates[0]
    assert adapter.resolve_evidence(candidate.doc_id, _context()) is not None
    assert adapter.resolve_evidence(candidate.doc_id, _context("user-999")) is None


class FailingEmbeddingProvider(DeterministicEmbeddingProvider):
    def embed(self, texts):  # type: ignore[no-untyped-def]
        del texts
        raise RuntimeError("provider unavailable")


class FailingKeywordProjection(InMemorySearchProjection):
    def keyword_search(self, query, context, limit):  # type: ignore[no-untyped-def]
        del query, context, limit
        raise RuntimeError("projection unavailable")


def test_keyword_failure_returns_retryable_blocked_receipt() -> None:
    adapter = _adapter(mode=RetrievalMode.KEYWORD)
    adapter.store = FailingKeywordProjection()
    result = adapter.query(_request(_context()))
    assert result.candidates == ()
    assert result.receipt.status == "blocked"
    assert result.receipt.retryable is True
    assert result.receipt.reason_code == "keyword-unavailable"
    assert result.receipt.retrieval_stages[0].status == "blocked"


def test_vector_failure_is_visible_keyword_fallback() -> None:
    adapter = _adapter(provider=FailingEmbeddingProvider(dimension=8))
    result = adapter.query(_request(_context()))
    assert result.receipt.status == "degraded"
    assert result.receipt.reason_code == "keyword-fallback"
    assert len(result.candidates) == 1
    assert result.receipt.retrieval_stages[-1].status == "degraded"


def test_mandatory_vector_failure_closes_without_candidates() -> None:
    adapter = _adapter(
        provider=FailingEmbeddingProvider(dimension=8),
        vector_required=True,
    )
    result = adapter.query(_request(_context()))
    assert result.receipt.status == "blocked"
    assert result.candidates == ()
    assert result.receipt.reason_code == "mandatory-vector-unavailable"


def test_production_capability_blocks_reference_runtime_components() -> None:
    result = _adapter(
        capability_level=QueryConnectionLevel.PRODUCTION,
        store_level=QueryConnectionLevel.PRODUCTION,
    ).query(_request(_context()))
    assert result.candidates == ()
    assert result.receipt.status == "blocked"
    assert result.receipt.reason_code == "connection-level-mismatch"
    assert result.receipt.connection_level == QueryConnectionLevel.REFERENCE
    assert result.receipt.retrieval_stages == ()


def test_production_capability_uses_weakest_index_level() -> None:
    result = _adapter(
        capability_level=QueryConnectionLevel.PRODUCTION,
        store_level=QueryConnectionLevel.SANDBOX,
        embedding_level=QueryConnectionLevel.PRODUCTION,
    ).query(_request(_context()))
    assert result.receipt.status == "blocked"
    assert result.receipt.connection_level == QueryConnectionLevel.SANDBOX


def test_all_production_components_can_return_production_receipt() -> None:
    result = _adapter(
        capability_level=QueryConnectionLevel.PRODUCTION,
        store_level=QueryConnectionLevel.PRODUCTION,
        embedding_level=QueryConnectionLevel.PRODUCTION,
    ).query(_request(_context()))
    assert result.receipt.status == "complete"
    assert result.receipt.connection_level == QueryConnectionLevel.PRODUCTION


def test_reference_reranker_downgrades_and_blocks_production_composition() -> None:
    result = _adapter(
        capability_level=QueryConnectionLevel.PRODUCTION,
        store_level=QueryConnectionLevel.PRODUCTION,
        embedding_level=QueryConnectionLevel.PRODUCTION,
        reranker=ReverseReranker(),
    ).query(_request(_context()))
    assert result.receipt.status == "blocked"
    assert result.receipt.connection_level == QueryConnectionLevel.REFERENCE
    assert result.receipt.retrieval_stages == ()
