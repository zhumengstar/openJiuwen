"""In-flight retrieval must never release a different publication generation."""

from types import SimpleNamespace

import pytest

from task_discovery_builder.source.hybrid import HybridSourceQueryAdapter
from task_discovery_builder.source.hybrid.models import RetrievalMode
from task_discovery_builder.source.hybrid.opensearch_store import OpenSearchProjectionStore
from task_discovery_builder.source.hybrid.ports import DeterministicEmbeddingProvider
from test_content_sync_core import record, snapshot
from test_pr134_regressions import prepare, reader


@pytest.mark.parametrize("change", ["withdraw", "acl"])
@pytest.mark.parametrize("wait_at", ["embedding", "reranker", "reranker-failure", "embedding-failure"])
def test_successful_publication_discards_inflight_hits(monkeypatch, change, wait_at):
    provider, ledger, projection, sync = prepare()
    embedding = DeterministicEmbeddingProvider(8)
    base, context, query = reader(projection, embedding)
    evidence_id = base.query(query).candidates[0].doc_id
    embed = embedding.embed

    def publish_change():
        provider.snapshot = snapshot() if change == "withdraw" else snapshot(
            record(version="2").model_copy(update={"allowed_principals": ("other",)})
        )
        assert sync.synchronize().status == "published"

    def embed_and_change(texts):
        publish_change()
        if wait_at == "embedding-failure":
            raise RuntimeError("model unavailable after successful withdrawal")
        return embed(texts)

    def rerank_and_change(expression, hits):
        publish_change()
        if wait_at == "reranker-failure":
            raise RuntimeError("reranker unavailable after successful withdrawal")
        return hits

    reranker = None
    if wait_at.startswith("embedding"):
        monkeypatch.setattr(embedding, "embed", embed_and_change)
    else:
        reranker = SimpleNamespace(provider="test", model="test", connection_level="reference",
                                  rerank=rerank_and_change)
    adapter = HybridSourceQueryAdapter(
        base.capability, projection, embedding,
        profile=base.profile.model_copy(update={"rerank_top_k": 5}), reranker=reranker,
    )
    result = adapter.query(query)
    assert result.candidates == ()
    assert result.receipt.status == "blocked"
    assert result.receipt.retryable
    assert result.receipt.authorized_recalled == 0
    assert adapter.resolve_evidence(evidence_id, context) is None


@pytest.mark.parametrize("mode", [RetrievalMode.KEYWORD, RetrievalMode.VECTOR, RetrievalMode.HYBRID])
def test_successful_publication_during_store_recall_is_detected(monkeypatch, mode):
    provider, ledger, projection, sync = prepare()
    base, context, query = reader(projection)
    method = "vector_search" if mode == RetrievalMode.VECTOR else "keyword_search"
    search = getattr(projection, method)

    def search_then_withdraw(*args, **kwargs):
        hits = search(*args, **kwargs)
        provider.snapshot = snapshot()
        assert sync.synchronize().status == "published"
        return hits

    monkeypatch.setattr(projection, method, search_then_withdraw)
    adapter = HybridSourceQueryAdapter(base.capability, projection, base.embedding_provider,
                                      profile=base.profile.model_copy(update={"mode": mode}))
    result = adapter.query(query)
    assert result.candidates == ()
    assert result.receipt.status == "blocked"


def test_successful_withdrawal_during_evidence_resolution_is_detected(monkeypatch):
    provider, ledger, projection, sync = prepare()
    adapter, context, query = reader(projection)
    evidence = adapter.query(query).candidates[0].doc_id
    resolve = projection.resolve

    def resolve_then_withdraw(*args):
        chunk = resolve(*args)
        provider.snapshot = snapshot()
        assert sync.synchronize().status == "published"
        return chunk

    monkeypatch.setattr(projection, "resolve", resolve_then_withdraw)
    assert adapter.resolve_evidence(evidence, context) is None


def test_opensearch_reply_from_old_alias_is_not_delivered():
    provider, ledger, projection, sync = prepare()
    base, context, query = reader(projection)
    chunk = projection.keyword_search(query.query_expression, context, 1)[0].chunk
    current_alias = ["generation-a"]

    def get_alias(**kwargs):
        return {current_alias[0]: {}}

    def search(**kwargs):
        current_alias[0] = "generation-b"
        return {"hits": {"hits": [{"_source": chunk.model_dump(mode="json"), "_score": 1.0}]}}

    client = SimpleNamespace(indices=SimpleNamespace(get_alias=get_alias), search=search)
    store = OpenSearchProjectionStore(client, alias="source", dimension=8, connection_level="reference")
    adapter = HybridSourceQueryAdapter(base.capability, store, base.embedding_provider,
                                      profile=base.profile.model_copy(update={"mode": RetrievalMode.KEYWORD}))
    result = adapter.query(query)
    assert result.candidates == ()
    assert result.receipt.status == "blocked"


def test_return_to_same_index_does_not_reuse_read_generation():
    provider, ledger, projection, sync = prepare()
    before = projection.read_generation
    index_version = ledger.load("tenant-a", "markdown-policy").projection_version
    projection.publish("temporary", ())
    projection.publish(index_version, ())
    assert projection.active_index == before[0]
    assert projection.read_generation != before


def test_query_rejects_publish_cycle_even_if_final_index_name_is_unchanged(monkeypatch):
    provider, ledger, projection, sync = prepare()
    base, context, query = reader(projection)
    original_index = projection.active_index
    version = ledger.load("tenant-a", "markdown-policy").projection_version
    chunks = tuple(hit.chunk for hit in projection.keyword_search(query.query_expression, context, 10))
    embed = base.embedding_provider.embed

    def embed_during_publish_cycle(texts):
        projection.publish("temporary", ())
        projection.publish(version, chunks)
        assert projection.active_index == original_index
        return embed(texts)

    monkeypatch.setattr(base.embedding_provider, "embed", embed_during_publish_cycle)
    result = base.query(query)
    assert result.candidates == ()
    assert result.receipt.reason_code == "projection-generation-changed"


def test_latest_news_recall_uses_the_same_generation_check(monkeypatch):
    provider, ledger, projection, sync = prepare()
    base, context, query = reader(projection)
    old_hits = projection.keyword_search(query.query_expression, context, 1)

    def recall_then_withdraw(*args, **kwargs):
        provider.snapshot = snapshot()
        assert sync.synchronize().status == "published"
        return old_hits

    monkeypatch.setattr(projection, "latest_news_search", recall_then_withdraw)
    capability = base.capability.model_copy(update={
        "source_kind": "news", "supported_sort_modes": ("published_at_desc",),
    })
    adapter = HybridSourceQueryAdapter(capability, projection, base.embedding_provider)
    result = adapter.query(query.model_copy(update={"sort_mode": "published_at_desc"}))
    assert result.candidates == ()
    assert result.receipt.reason_code == "projection-generation-changed"


def test_opensearch_publication_advances_epoch_on_alias_roundtrip():
    current = [None]

    def get_alias(**kwargs):
        return {current[0]: {}} if current[0] else {}

    def update_aliases(body):
        current[0] = body["actions"][-1]["add"]["index"]

    indices = SimpleNamespace(get_alias=get_alias, exists=lambda **kw: True,
                              refresh=lambda **kw: None, update_aliases=update_aliases)
    store = OpenSearchProjectionStore(
        SimpleNamespace(indices=indices, count=lambda **kw: {"count": 0}),
        alias="source", dimension=8, connection_level="reference",
    )
    assert store.publish("a", ()).status == "published"
    first = store.read_generation
    assert store.publish("b", ()).status == "published"
    assert store.publish("a", ()).status == "published"
    assert store.active_index == first[0]
    assert store.read_generation[1] == first[1] + 2
