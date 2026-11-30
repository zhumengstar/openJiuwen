from unittest.mock import MagicMock

import numpy as np
import retriever_filter


def _hits(scores):
    return [{"_score": s, "_source": {"pitch": f"内容{i}", "topic": "t", "purpose": "p"}} for i, s in enumerate(scores)]


def _emb():
    return np.array([[0.1, 0.2]])


def test_searchfilter_no_rerank_url(monkeypatch):
    fake_os = MagicMock()
    fake_os.search.return_value = {"hits": {"hits": _hits([0.9])}}
    monkeypatch.setattr(retriever_filter, "opensearch_client", fake_os)
    monkeypatch.setattr(retriever_filter, "get_embeddings_from_service", lambda x: _emb())
    monkeypatch.setattr(retriever_filter, "RERANK_API_URL", None)
    result = retriever_filter.filter_retriever_instance.search("退保")
    assert result["reranked"] is False
    assert len(result["results"]) == 1


def test_searchfilter_threshold_filtered(monkeypatch):
    fake_os = MagicMock()
    fake_os.search.return_value = {"hits": {"hits": _hits([0.5])}}
    monkeypatch.setattr(retriever_filter, "opensearch_client", fake_os)
    monkeypatch.setattr(retriever_filter, "get_embeddings_from_service", lambda x: _emb())
    result = retriever_filter.filter_retriever_instance.search("退保")
    assert result["results"] == []
