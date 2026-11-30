import main
import pytest
from fastapi.testclient import TestClient


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setattr(main, "retriever_startup_event", lambda: None)
    monkeypatch.setattr(main, "filter_retriever_startup_event", lambda: None)
    with TestClient(main.app) as c:
        yield c


def test_search_api_success(client, monkeypatch):
    monkeypatch.setattr(
        main.retriever_instance,
        "search",
        lambda q, k: {
            "results": [{"content": "话术", "score": 0.9, "topic": "t", "purpose": "p"}],
            "reranked": True,
            "rerank_info": "召回1条",
        },
    )
    r = client.post("/search", json={"query": "退保", "top_k": 5})
    assert r.status_code == 200
    data = r.json()
    assert data["reranked"] is True
    assert len(data["results"]) == 1
    assert data["results"][0]["content"] == "话术"


def test_search_api_422_missing_query(client):
    r = client.post("/search", json={"top_k": 5})
    assert r.status_code == 422


def test_search_api_500_on_error(client, monkeypatch):
    def raise_err(q, k):
        raise RuntimeError("检索失败")

    monkeypatch.setattr(main.retriever_instance, "search", raise_err)
    r = client.post("/search", json={"query": "退保"})
    assert r.status_code == 500


def test_searchfilter_api_success(client, monkeypatch):
    monkeypatch.setattr(
        main.filter_retriever_instance,
        "search",
        lambda q, k: {
            "results": [],
            "reranked": False,
            "rerank_info": "无结果",
        },
    )
    r = client.post("/searchfilter", json={"query": "退保"})
    assert r.status_code == 200
    assert r.json()["reranked"] is False


def test_root(client):
    r = client.get("/")
    assert r.status_code == 200
    assert "endpoints" in r.json()
