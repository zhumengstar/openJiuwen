from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from task_discovery_builder.source import (
    AccessContext,
    ContentSyncCoordinator,
    InMemoryContentSyncLedger,
    InternalNewsContentSource,
    InternalNewsPage,
    InternalNewsRecord,
    MarkdownContentSource,
)
from task_discovery_builder.source.hybrid import (
    DeterministicEmbeddingProvider,
    HybridRetrievalProfile,
    HybridSourceQueryAdapter,
    InMemorySearchProjection,
    RetrievalMode,
)
from task_discovery_builder.source.models import (
    AuthorizedSourceQuery,
    QueryConnectionLevel,
    SourceCapability,
)


def context(principal: str = "employee-1", *, request_id: str = "req-1") -> AccessContext:
    return AccessContext(
        tenant_id="tenant-a",
        principal_id=principal,
        purpose="task-discovery",
        scopes=("workcase:read",),
        policy_version="policy-v1",
        request_id=request_id,
    )


def request(connector_id: str, expression: str, *, principal: str = "employee-1") -> AuthorizedSourceQuery:
    return AuthorizedSourceQuery(
        request_id="req-1",
        query_id="query-1",
        subquestion_id="sq-1",
        round_id="round-1",
        attempt_key=f"attempt-{connector_id}-{principal}",
        connector_id=connector_id,
        context=context(principal),
        query_expression=expression,
    )


def adapter(  # type: ignore[no-untyped-def]
    connector_id: str,
    source_kind: str,
    store,
    embedding,
    *,
    mode: RetrievalMode = RetrievalMode.KEYWORD,
):
    capability = SourceCapability(
        connector_id=connector_id,
        source_kind=source_kind,
        business_description="授权内容检索",
        data_scope="合成测试数据",
        governance_mode="source-owned",
        retrieval_modes=("keyword", "vector", "hybrid"),
        authority_tier="supporting",
        freshness_semantics="source-observed",
        authorization_mode="projection-filter-and-evidence-reauth",
        connection_level=QueryConnectionLevel.REFERENCE,
        index_version="content-index-v1",
    )
    return HybridSourceQueryAdapter(
        capability,
        store,
        embedding,
        profile=HybridRetrievalProfile(
            index_version="content-index-v1",
            mode=mode,
            embedding_dimension=embedding.dimension,
            rerank_top_k=0,
        ),
    )


def write_markdown(root: Path, *, version: str = "1", principal: str = "employee-1") -> None:
    (root / "double-core.md").write_text(
        f"""---
document_id: policy-double-core
title: 示例流程
source_version: {version}
observed_at: 2026-09-20T10:00:00+08:00
allowed_principals:
  - {principal}
status: active
---
# 示例流程

当前执行人为员工052，工号 E052。
""",
        encoding="utf-8",
    )


@dataclass
class NewsProvider:
    page: InternalNewsPage
    connection_level = QueryConnectionLevel.REFERENCE

    def fetch_page(self, cursor, limit):  # type: ignore[no-untyped-def]
        assert cursor is None
        return self.page


def test_markdown_uses_existing_query_port_and_reauthorizes_evidence(tmp_path: Path) -> None:
    write_markdown(tmp_path)
    source = MarkdownContentSource(
        tenant_id="tenant-a", source_id="policy-markdown", root=tmp_path
    )
    store = InMemorySearchProjection()
    embedding = DeterministicEmbeddingProvider()
    ledger = InMemoryContentSyncLedger()
    sync = ContentSyncCoordinator(
        provider=source,
        ledger=ledger,
        projection=store,
        embedding_provider=embedding,
    )
    assert sync.synchronize().status == "published"
    query_adapter = adapter("policy-markdown", "document", store, embedding)

    result = query_adapter.query(request("policy-markdown", "员工052"))
    assert result.receipt.status == "complete"
    assert result.candidates[0].summary.endswith("工号 E052。")
    evidence_id = result.candidates[0].doc_id
    assert query_adapter.resolve_evidence(evidence_id, context()) is not None
    assert query_adapter.resolve_evidence(evidence_id, context("employee-2")) is None

    write_markdown(tmp_path, version="2", principal="employee-2")
    assert sync.synchronize().status == "published"
    assert query_adapter.resolve_evidence(evidence_id, context()) is None


def test_markdown_content_is_queryable_in_keyword_vector_and_hybrid_modes(tmp_path: Path) -> None:
    write_markdown(tmp_path)
    source = MarkdownContentSource(
        tenant_id="tenant-a", source_id="policy-markdown", root=tmp_path
    )
    store = InMemorySearchProjection()
    embedding = DeterministicEmbeddingProvider()
    ContentSyncCoordinator(
        provider=source,
        ledger=InMemoryContentSyncLedger(),
        projection=store,
        embedding_provider=embedding,
    ).synchronize()

    for mode in (RetrievalMode.KEYWORD, RetrievalMode.VECTOR, RetrievalMode.HYBRID):
        result = adapter(
            "policy-markdown", "document", store, embedding, mode=mode
        ).query(request("policy-markdown", "员工052"))
        assert result.candidates, mode


def test_internal_news_uses_same_projection_and_query_contract() -> None:
    upstream = NewsProvider(
        InternalNewsPage(
            snapshot_token="__YOUR_TOKEN__",
            records=(
                InternalNewsRecord(
                    doc_id="news-42",
                    title="联创复盘材料共享要求",
                    body="复盘材料对外共享前需要完成敏感信息脱敏。",
                    published_at="2026-09-18T09:00:00+08:00",
                    observed_at="2026-09-20T10:00:00+08:00",
                    organization="示例团队",
                    source_version="1",
                    allowed_principals=("employee-1",),
                    status="active",
                    source_uri="oa-news://news-42",
                ),
                InternalNewsRecord(
                    doc_id="news-43",
                    title="材料外发审批提醒",
                    body="材料外发还应保留审批记录和原文回指。",
                    published_at="2026-09-19T09:00:00+08:00",
                    observed_at="2026-09-20T10:00:00+08:00",
                    organization="示例团队",
                    source_version="1",
                    allowed_principals=("employee-1",),
                    status="active",
                    source_uri="oa-news://news-43",
                ),
            ),
        )
    )
    source = InternalNewsContentSource(
        tenant_id="tenant-a", source_id="internal-news", provider=upstream
    )
    store = InMemorySearchProjection()
    embedding = DeterministicEmbeddingProvider()
    receipt = ContentSyncCoordinator(
        provider=source,
        ledger=InMemoryContentSyncLedger(),
        projection=store,
        embedding_provider=embedding,
    ).synchronize()
    query_adapter = adapter("internal-news", "news", store, embedding)
    result = query_adapter.query(request("internal-news", "复盘材料 脱敏 外发审批"))

    assert receipt.status == "published"
    assert result.receipt.status == "complete"
    assert {item.locator.location for item in result.candidates} == {
        "oa-news://news-42",
        "oa-news://news-43",
    }
    assert {item.attributes["document_id"] for item in result.candidates} == {
        "news-42",
        "news-43",
    }


def test_unauthorized_content_never_enters_candidate_counts(tmp_path: Path) -> None:
    write_markdown(tmp_path, principal="employee-2")
    source = MarkdownContentSource(
        tenant_id="tenant-a", source_id="policy-markdown", root=tmp_path
    )
    store = InMemorySearchProjection()
    embedding = DeterministicEmbeddingProvider()
    ContentSyncCoordinator(
        provider=source,
        ledger=InMemoryContentSyncLedger(),
        projection=store,
        embedding_provider=embedding,
    ).synchronize()
    result = adapter("policy-markdown", "document", store, embedding).query(
        request("policy-markdown", "员工052", principal="employee-1")
    )

    assert result.candidates == ()
    assert result.receipt.authorized_recalled == 0
    assert result.receipt.returned_candidates == 0
