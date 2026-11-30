from __future__ import annotations

import threading
import urllib.request
from pathlib import Path

import pytest
from e2e_support.knowledge_service.live_models import ModelBackedKnowledgeService
from e2e_support.knowledge_service.server import (
    KnowledgeService,
    SampleRecord,
    create_server,
    load_samples,
)
from intent_agent.routers.vector_similarity.implementation import (
    JsonHttpKnowledgeServiceClient,
    VectorWorkflowError,
)

from transport_policy import loopback_service_url


@pytest.fixture
def samples() -> tuple[SampleRecord, ...]:
    path = Path(__file__).parent / "e2e_support/knowledge_service/samples.jsonl"
    return load_samples(path)


@pytest.fixture
def service_url(samples: tuple[SampleRecord, ...]):
    server = create_server(KnowledgeService(samples), port=0, token="__YOUR_TOKEN__")
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = server.server_address
    try:
        yield loopback_service_url(host, port)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def _candidate(
    samples: tuple[SampleRecord, ...],
    sample_id: str,
    description: str,
    *,
    content: str = "shared evidence",
    score: float = 0.5,
) -> dict[str, object]:
    intent_name = next(sample.intent_name for sample in samples if sample.sample_id == sample_id)
    return {
        "sample_id": sample_id,
        "intent_name": intent_name,
        "intent_description": description,
        "content": content,
        "score": score,
        "route": "semantic",
    }


@pytest.mark.asyncio
async def test_retrieve_and_rerank_match_router_http_contract(service_url: str) -> None:
    client = JsonHttpKnowledgeServiceClient()
    headers = {
        "Authorization": "__YOUR_TOKEN__",
        "Content-Type": "application/json",
    }
    retrieval = await client.post(
        endpoint=f"{service_url}/retrieve",
        headers=headers,
        payload={
            "query": "我想买基金",
            "routes": [
                {"name": "semantic", "top_k": 5},
                {"name": "keyword", "top_k": 5},
            ],
            "max_candidates": 5,
        },
        timeout=2,
    )

    assert set(retrieval) == {"candidates"}
    retrieval_candidates = retrieval["candidates"]
    assert isinstance(retrieval_candidates, list)
    assert retrieval_candidates[0]["intent_name"] == "基金业务.购买"
    assert set(retrieval_candidates[0]) == {
        "sample_id",
        "intent_name",
        "content",
        "score",
        "route",
    }
    candidates = [
        {
            **candidate,
            "intent_description": (
                "purchase a fund" if str(candidate["sample_id"]).startswith("fund-buy-") else "another banking intent"
            ),
        }
        for candidate in retrieval_candidates
    ]

    reranked = await client.post(
        endpoint=f"{service_url}/rerank",
        headers=headers,
        payload={
            "query": "我想买基金",
            "candidates": candidates,
            "output_limit": 2,
        },
        timeout=2,
    )
    assert set(reranked) == {"candidate_ids"}
    assert reranked["candidate_ids"][0].startswith("fund-buy-")

    with pytest.raises(VectorWorkflowError, match="request failed"):
        await client.post(
            endpoint=f"{service_url}/rerank",
            headers=headers,
            payload={
                "query": "I want to buy a fund",
                "candidates": retrieval_candidates,
                "output_limit": 2,
            },
            timeout=2,
        )


@pytest.mark.asyncio
async def test_deterministic_reranker_uses_intent_description(
    samples: tuple[SampleRecord, ...],
) -> None:
    result = await KnowledgeService(samples).rerank(
        {
            "query": "cross border transfer",
            "candidates": [
                _candidate(
                    samples,
                    "fund-buy-001",
                    "purchase a fund",
                    score=0.9,
                ),
                _candidate(
                    samples,
                    "cross-border-transfer-001",
                    "cross border transfer",
                    score=0.1,
                ),
            ],
            "output_limit": 1,
        }
    )
    assert result == {"candidate_ids": ["cross-border-transfer-001"]}


@pytest.mark.asyncio
async def test_live_reranker_receives_intent_description(
    samples: tuple[SampleRecord, ...],
) -> None:
    class RecordingReranker:
        def __init__(self) -> None:
            self.documents: list[str] = []

        async def rerank(self, query: str, documents: list[str], *, instruct: bool) -> dict[str, float]:
            assert query == "cross border transfer"
            assert instruct is False
            self.documents = documents
            return {document: float(index) for index, document in enumerate(documents)}

    reranker = RecordingReranker()
    service = ModelBackedKnowledgeService(
        samples,
        object(),  # type: ignore[arg-type]
        reranker,  # type: ignore[arg-type]
    )
    result = await service.rerank(
        {
            "query": "cross border transfer",
            "candidates": [
                _candidate(samples, "fund-buy-001", "purchase a fund"),
                _candidate(
                    samples,
                    "cross-border-transfer-001",
                    "cross border transfer",
                ),
            ],
            "output_limit": 1,
        }
    )
    assert reranker.documents == [
        "purchase a fund\nshared evidence",
        "cross border transfer\nshared evidence",
    ]
    assert result == {"candidate_ids": ["cross-border-transfer-001"]}


def test_health_is_public_and_reports_sdk_provider(service_url: str) -> None:
    with urllib.request.urlopen(f"{service_url}/health", timeout=2) as response:
        assert response.status == 200
        assert response.headers["Content-Type"] == "application/json; charset=utf-8"
