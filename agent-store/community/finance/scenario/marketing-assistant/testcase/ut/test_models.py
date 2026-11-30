import pytest
from models import Document, QueryRequest, QueryResponse
from pydantic import ValidationError


def test_query_request_normal():
    r = QueryRequest(query="退保", top_k=10)
    assert r.query == "退保"
    assert r.top_k == 10


def test_query_request_default_top_k():
    r = QueryRequest(query="多少钱")
    assert r.top_k == 20


def test_query_request_missing_query_raises():
    with pytest.raises(ValidationError):
        QueryRequest()


def test_document_defaults():
    d = Document(content="内容", score=0.9)
    assert d.topic == ""
    assert d.purpose == ""


def test_query_response_defaults():
    r = QueryResponse(results=[])
    assert r.reranked is False
    assert r.rerank_info == ""
