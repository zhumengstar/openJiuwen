from __future__ import annotations

from task_discovery_builder.source.hybrid import (
    DeterministicEmbeddingProvider,
    InMemorySearchProjection,
    RetrievalHit,
    build_chunks,
    rrf_fuse,
)
from task_discovery_builder.source.hybrid.models import RawDocument
from task_discovery_builder.source.models import AccessContext, EvidenceLocator


def _context(principal: str = "user-001") -> AccessContext:
    return AccessContext(
        tenant_id="bank-a",
        principal_id=principal,
        purpose="task-discovery",
        scopes=("workcase:read",),
        policy_version="policy-v1",
        request_id="request-001",
    )


def _document(*, principals: tuple[str, ...] = ("user-001",), withdrawn: bool = False) -> RawDocument:
    return RawDocument(
        tenant_id="bank-a",
        connector_id="document-hybrid",
        source_kind="document",
        document_id="policy-001",
        source_version="v1",
        title="材料对外共享要求",
        content="材料共享前需要完成脱敏检查。正式生效日期为2026年9月1日。",
        locator=EvidenceLocator(
            source_system="document",
            record_id="policy-001",
            location="制度库/policy-001#page=3",
            source_version="v1",
        ),
        observed_at="2026-09-19T12:00:00Z",
        allowed_principals=principals,
        withdrawn=withdrawn,
    )


def test_rrf_is_deterministic_and_retains_branch_ranks() -> None:
    provider = DeterministicEmbeddingProvider(dimension=8)
    chunks = build_chunks((_document(),), provider, max_chars=32)
    left = RetrievalHit(chunk=chunks[0], score=9.0)
    right = RetrievalHit(chunk=chunks[-1], score=8.0)
    first = rrf_fuse((left, right), (right, left), rrf_k=60)
    second = rrf_fuse((left, right), (right, left), rrf_k=60)
    assert first == second
    assert {item.chunk.chunk_id for item in first} == {item.chunk_id for item in chunks}
    assert all(item.keyword_rank and item.vector_rank for item in first)


def test_in_memory_projection_filters_before_search_and_evidence() -> None:
    provider = DeterministicEmbeddingProvider(dimension=8)
    visible = build_chunks((_document(),), provider)
    hidden = build_chunks((_document(principals=("user-999",)).model_copy(update={"document_id": "hidden"}),), provider)
    store = InMemorySearchProjection()
    result = store.publish("v1", visible + hidden)
    assert result.status == "published"
    assert len(store.keyword_search("材料 共享", _context(), 10)) == 1
    assert store.resolve(hidden[0].chunk_id, _context()) is None
    assert store.resolve(hidden[0].chunk_id, _context("user-999")) is not None


def test_failed_duplicate_publication_preserves_active_projection() -> None:
    provider = DeterministicEmbeddingProvider(dimension=8)
    chunks = build_chunks((_document(),), provider)
    store = InMemorySearchProjection()
    assert store.publish("v1", chunks).status == "published"
    active = store.active_index
    result = store.publish("v2", (chunks[0], chunks[0]))
    assert result.status == "blocked"
    assert store.active_index == active
