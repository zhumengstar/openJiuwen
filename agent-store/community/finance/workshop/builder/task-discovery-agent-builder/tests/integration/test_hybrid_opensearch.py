from __future__ import annotations

import os
import uuid

import pytest

from task_discovery_builder.source.hybrid import (
    DeterministicEmbeddingProvider,
    OpenSearchProjectionStore,
    RawDocument,
    build_chunks,
)
from task_discovery_builder.source.models import (
    AccessContext,
    EvidenceLocator,
    QueryConnectionLevel,
)


pytestmark = pytest.mark.opensearch


def _client():  # type: ignore[no-untyped-def]
    opensearchpy = pytest.importorskip("opensearchpy")
    url = os.environ.get("TASK_DISCOVERY_OPENSEARCH_URL")
    if not url:
        pytest.skip("TASK_DISCOVERY_OPENSEARCH_URL is not configured")
    client = opensearchpy.OpenSearch(hosts=[url])
    try:
        client.cluster.health()
    except Exception as exc:
        pytest.skip(f"local OpenSearch is unavailable: {type(exc).__name__}")
    return client


def test_real_opensearch_publication_keyword_vector_acl_and_evidence() -> None:
    client = _client()
    suffix = uuid.uuid4().hex[:10]
    alias = f"td-feat026-{suffix}-read"
    prefix = f"td-feat026-{suffix}"
    provider = DeterministicEmbeddingProvider(dimension=8)
    documents = (
        RawDocument(
            tenant_id="bank-a",
            connector_id="document-hybrid",
            source_kind="document",
            document_id="visible",
            source_version="v1",
            title="复盘材料共享制度",
            content="复盘材料对外共享前需要完成脱敏和审批。",
            locator=EvidenceLocator(
                source_system="document",
                record_id="visible",
                location="synthetic/visible#page=1",
                source_version="v1",
            ),
            observed_at="2026-09-19T12:00:00Z",
            allowed_principals=("user-001",),
        ),
        RawDocument(
            tenant_id="bank-a",
            connector_id="document-hybrid",
            source_kind="document",
            document_id="hidden",
            source_version="v1",
            title="复盘材料共享制度",
            content="无权主体不可读取的合成内容。",
            locator=EvidenceLocator(
                source_system="document",
                record_id="hidden",
                location="synthetic/hidden#page=1",
                source_version="v1",
            ),
            observed_at="2026-09-19T12:00:00Z",
            allowed_principals=("user-999",),
        ),
    )
    chunks = build_chunks(documents, provider)
    store = OpenSearchProjectionStore(
        client,
        alias=alias,
        dimension=8,
        connection_level=QueryConnectionLevel.SANDBOX,
        index_prefix=prefix,
    )
    context = AccessContext(
        tenant_id="bank-a",
        principal_id="user-001",
        purpose="task-discovery",
        scopes=("workcase:read",),
        policy_version="policy-v1",
        request_id="request-001",
    )
    try:
        assert store.publish("v1", chunks).status == "published"
        keyword = store.keyword_search("复盘材料共享", context, 10)
        vector = store.vector_search(provider.embed(("复盘材料共享",))[0], context, 10)
        assert {item.chunk.document_id for item in keyword} == {"visible"}
        assert {item.chunk.document_id for item in vector} == {"visible"}
        assert store.resolve(keyword[0].chunk.chunk_id, context) is not None
        denied = context.model_copy(update={"principal_id": "user-999"})
        assert store.resolve(keyword[0].chunk.chunk_id, denied) is None
    finally:
        client.indices.delete(index=f"{prefix}-*", ignore_unavailable=True)
