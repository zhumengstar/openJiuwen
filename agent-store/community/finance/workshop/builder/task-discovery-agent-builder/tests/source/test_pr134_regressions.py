"""PR134: current source grants, durable publication fences and build identity."""
from types import SimpleNamespace

import pytest

from task_discovery_builder.source.content import (
    ContentSyncCoordinator, InMemoryContentSyncLedger, SQLiteContentSyncLedger,
)
from task_discovery_builder.source.hybrid import HybridSourceQueryAdapter
from task_discovery_builder.source.hybrid.ports import (
    DeterministicEmbeddingProvider, InMemorySearchProjection, ProjectionReadBlocked,
)
from task_discovery_builder.source.hybrid.opensearch_store import OpenSearchProjectionStore
from test_content_sync_core import SnapshotProvider, record, snapshot
from test_hybrid_adapter import _adapter, _context, _request


def test_evidence_rechecks_source_scope_before_document_scope():
    base = _adapter()
    capability = base.capability.model_copy(
        update={"required_scopes": ("workcase:read", "confidential:read")}
    )
    adapter = HybridSourceQueryAdapter(
        capability,
        base.store,
        base.embedding_provider,
        profile=base.profile,
        reranker=base.reranker,
    )
    authorized = _context().model_copy(update={"scopes": ("workcase:read", "confidential:read")})
    evidence = adapter.query(_request(authorized)).candidates[0]
    assert adapter.resolve_evidence(evidence.doc_id, authorized) is not None
    assert adapter.query(_request(_context())).receipt.status == "denied"
    assert adapter.resolve_evidence(evidence.doc_id, _context()) is None


def prepare(ledger=None, embedding=None, **options):
    provider = SnapshotProvider(snapshot(record()))
    ledger = ledger or InMemoryContentSyncLedger()
    projection = InMemorySearchProjection()
    sync = ContentSyncCoordinator(provider=provider, ledger=ledger, projection=projection,
        embedding_provider=embedding or DeterministicEmbeddingProvider(8), **options)
    assert sync.synchronize().status == "published"
    return provider, ledger, projection, sync


def reader(projection, embedding=None):
    base = _adapter()
    capability = base.capability.model_copy(update={"connector_id": "markdown-policy"})
    adapter = HybridSourceQueryAdapter(capability, projection, embedding or DeterministicEmbeddingProvider(8))
    context = _context("employee-1").model_copy(update={"tenant_id": "tenant-a"})
    query = _request(context).model_copy(update={"connector_id": "markdown-policy", "query_expression": "示例流程"})
    return adapter, context, query


@pytest.mark.parametrize("change", ["withdraw", "acl"])
def test_failed_publication_fences_query_evidence_and_recovers(monkeypatch, change):
    provider, ledger, projection, sync = prepare()
    adapter, context, query = reader(projection)
    evidence = adapter.query(query).candidates[0].doc_id
    provider.snapshot = snapshot() if change == "withdraw" else snapshot(
        record(version="2").model_copy(update={"allowed_principals": ("other",)})
    )
    publish = projection.publish
    monkeypatch.setattr(projection, "publish", lambda *a: (_ for _ in ()).throw(RuntimeError("offline")))
    assert sync.synchronize().reason_code == "projection-publication-failed"
    assert adapter.query(query).receipt.status == "blocked"
    assert adapter.resolve_evidence(evidence, context) is None
    with pytest.raises(ProjectionReadBlocked):
        projection.resolve(evidence, context)
    monkeypatch.setattr(projection, "publish", publish)
    assert sync.synchronize().status == "published"
    assert adapter.query(query).candidates == ()
    assert adapter.resolve_evidence(evidence, context) is None


def test_sqlite_pending_fence_survives_recomposition(tmp_path, monkeypatch):
    path = tmp_path / "sync.db"
    provider, _, projection, sync = prepare(SQLiteContentSyncLedger(path))
    adapter, context, query = reader(projection)
    evidence = adapter.query(query).candidates[0].doc_id
    provider.snapshot = snapshot()
    monkeypatch.setattr(projection, "publish", lambda *a: None)
    assert sync.synchronize().status == "blocked"
    # Model reopening the durable store: no synchronize() call is needed to restore the fence.
    ContentSyncCoordinator(provider=provider, ledger=SQLiteContentSyncLedger(path),
        projection=projection, embedding_provider=DeterministicEmbeddingProvider(8))
    assert adapter.query(query).receipt.status == "blocked"
    assert adapter.resolve_evidence(evidence, context) is None


def test_embedding_failure_and_ledger_read_failure_cannot_expose_old_index(monkeypatch):
    embedding = DeterministicEmbeddingProvider(8)
    provider, ledger, projection, sync = prepare(embedding=embedding)
    adapter, context, query = reader(projection)
    evidence = adapter.query(query).candidates[0].doc_id
    provider.snapshot = snapshot(record(version="2", content="示例流程已收权"))
    monkeypatch.setattr(embedding, "embed", lambda *a: (_ for _ in ()).throw(RuntimeError("offline")))
    assert sync.synchronize().status == "blocked"
    assert adapter.resolve_evidence(evidence, context) is None
    monkeypatch.setattr(ledger, "load", lambda *a: (_ for _ in ()).throw(RuntimeError("private-db-error")))
    assert adapter.query(query).receipt.status == "blocked"
    assert adapter.resolve_evidence(evidence, context) is None


def test_failed_ledger_prepare_blocks_old_reads_until_retry(monkeypatch):
    provider, ledger, projection, sync = prepare()
    adapter, context, query = reader(projection)
    evidence = adapter.query(query).candidates[0].doc_id
    commit = ledger.commit
    provider.snapshot = snapshot()
    monkeypatch.setattr(ledger, "commit", lambda *a: (_ for _ in ()).throw(RuntimeError("disk full")))
    assert sync.synchronize().reason_code == "ledger-prepare-failed"
    assert adapter.query(query).receipt.status == "blocked"
    assert adapter.resolve_evidence(evidence, context) is None
    monkeypatch.setattr(ledger, "commit", commit)
    assert sync.synchronize().status == "published"
    assert adapter.query(query).receipt.status == "empty"


def test_pending_change_during_query_cannot_fallback_to_old_keyword_hits(monkeypatch):
    provider, ledger, projection, sync = prepare()
    embedding = DeterministicEmbeddingProvider(8)
    adapter, context, query = reader(projection, embedding)
    original_embed = embedding.embed

    def revoke_during_embedding(texts):
        provider.snapshot = snapshot()
        monkeypatch.setattr(projection, "publish", lambda *a: None)
        assert sync.synchronize().status == "blocked"
        return original_embed(texts)

    monkeypatch.setattr(embedding, "embed", revoke_during_embedding)
    result = adapter.query(query)
    assert result.receipt.status == "blocked"
    assert result.candidates == ()


def test_published_generation_is_readable_when_only_finalization_failed(monkeypatch):
    provider, ledger, projection, sync = prepare()
    adapter, context, query = reader(projection)
    commit = ledger.commit

    def fail_finalization(state):
        if state.phase.value == "finalized":
            raise RuntimeError("final acknowledgement unavailable")
        commit(state)

    monkeypatch.setattr(ledger, "commit", fail_finalization)
    provider.snapshot = snapshot(record(version="2", content="示例流程已经更新"))
    assert sync.synchronize().reason_code == "ledger-commit-failed"
    assert adapter.query(query).receipt.status == "complete"
    assert adapter.query(query).candidates[0].source_version == "2"
    monkeypatch.setattr(ledger, "commit", commit)
    assert sync.synchronize().status == "published"
    assert sync.synchronize().status == "unchanged"


@pytest.mark.parametrize("setting", ["dimension", "model", "provider", "chunk", "revision"])
def test_projection_configuration_change_rebuilds_without_source_version_bump(setting):
    provider, ledger, projection, _ = prepare()
    old = projection.active_index
    embedding = DeterministicEmbeddingProvider(16 if setting == "dimension" else 8)
    options = {}
    if setting in {"model", "provider"}:
        setattr(embedding, setting, "changed-v2")
    if setting == "chunk":
        options["max_chunk_chars"] = 32
    if setting == "revision":
        options["embedding_revision"] = "2"
    sync = ContentSyncCoordinator(provider=provider, ledger=ledger, projection=projection,
        embedding_provider=embedding, **options)
    assert sync.synchronize().status == "published"
    assert projection.active_index != old
    assert sync.synchronize().status == "unchanged"
    adapter, context, _ = reader(projection, embedding)
    assert projection.vector_search(embedding.embed(("示例流程",))[0], context, 5)


@pytest.mark.parametrize("method,args", [
    ("keyword_search", ("query", _context(), 2)),
    ("vector_search", ((0.0,) * 8, _context(), 2)),
    ("latest_news_search", ("query", _context(), 2)),
    ("resolve", ("old-evidence", _context())),
])
def test_opensearch_fence_blocks_every_read_before_transport(method, args):
    store = OpenSearchProjectionStore(object(), alias="source", dimension=8, connection_level="reference")
    store.bind_read_guard(("tenant", "source"), lambda: False)
    with pytest.raises(ProjectionReadBlocked):
        getattr(store, method)(*args)


def test_opensearch_fence_rechecks_after_search():
    permitted = [True]

    def search(**kw):
        permitted[0] = False
        return {"hits": {"hits": []}}

    store = OpenSearchProjectionStore(SimpleNamespace(search=search), alias="source", dimension=8,
        connection_level="reference")
    store.bind_read_guard(("tenant", "source"), lambda: permitted[0])
    with pytest.raises(ProjectionReadBlocked):
        store.keyword_search("query", _context(), 2)
