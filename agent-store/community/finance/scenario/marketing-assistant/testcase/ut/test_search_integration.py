from unittest.mock import MagicMock

import numpy as np
import pytest
import retriever


def _hits(scores):
    return [{"_score": s, "_source": {"pitch": f"内容{i}", "topic": "t", "purpose": "p"}} for i, s in enumerate(scores)]


def _emb():
    return np.array([[0.1, 0.2]])


def test_search_raises_when_no_client(monkeypatch):
    monkeypatch.setattr(retriever, "opensearch_client", None)
    with pytest.raises(RuntimeError, match="服务未正确初始化"):
        retriever.retriever_instance.search("退保")


def test_search_filtered_by_threshold(monkeypatch):
    fake_os = MagicMock()
    fake_os.search.return_value = {"hits": {"hits": _hits([0.5])}}
    monkeypatch.setattr(retriever, "opensearch_client", fake_os)
    monkeypatch.setattr(retriever, "get_embeddings_from_service", lambda x: _emb())
    result = retriever.retriever_instance.search("退保")
    assert result["results"] == []
    assert result["reranked"] is False
    assert "无结果" in result["rerank_info"]


def test_search_no_rerank_url(monkeypatch):
    fake_os = MagicMock()
    fake_os.search.return_value = {"hits": {"hits": _hits([0.9])}}
    monkeypatch.setattr(retriever, "opensearch_client", fake_os)
    monkeypatch.setattr(retriever, "get_embeddings_from_service", lambda x: _emb())
    monkeypatch.setattr(retriever, "RERANK_API_URL", None)
    result = retriever.retriever_instance.search("退保")
    assert result["reranked"] is False
    assert "未配置" in result["rerank_info"]
    assert len(result["results"]) == 1


def test_search_rerank_success(monkeypatch):
    fake_os = MagicMock()
    fake_os.search.return_value = {"hits": {"hits": _hits([0.9, 0.85])}}
    monkeypatch.setattr(retriever, "opensearch_client", fake_os)
    monkeypatch.setattr(retriever, "get_embeddings_from_service", lambda x: _emb())
    monkeypatch.setattr(retriever, "RERANK_API_URL", "https://test.invalid/faq/match")
    monkeypatch.setattr(retriever, "RERANK_MIN_SCORE", 0.5)
    mock_post = MagicMock()
    mock_post.return_value.json.return_value = {
        "data": [{"results": [{"label": "0", "score": 0.8}, {"label": "1", "score": 0.3}]}]
    }
    mock_post.return_value.raise_for_status.return_value = None
    monkeypatch.setattr(retriever.requests, "post", mock_post)
    result = retriever.retriever_instance.search("退保")
    assert result["reranked"] is True
    assert len(result["results"]) == 1
    assert result["results"][0]["score"] == 0.8


def test_search_rerank_downgrade(monkeypatch):
    fake_os = MagicMock()
    fake_os.search.return_value = {"hits": {"hits": _hits([0.9])}}
    monkeypatch.setattr(retriever, "opensearch_client", fake_os)
    monkeypatch.setattr(retriever, "get_embeddings_from_service", lambda x: _emb())
    monkeypatch.setattr(retriever, "RERANK_API_URL", "https://test.invalid/faq/match")
    import requests

    monkeypatch.setattr(retriever.requests, "post", MagicMock(side_effect=requests.RequestException("conn err")))
    result = retriever.retriever_instance.search("退保")
    assert result["reranked"] is False
    assert "失败" in result["rerank_info"]
