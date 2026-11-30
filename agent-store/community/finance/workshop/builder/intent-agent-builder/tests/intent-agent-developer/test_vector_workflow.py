from __future__ import annotations

from collections.abc import Mapping
from typing import Any

import pytest
from intent_agent import IntentCatalog, IntentRequest, Message
from intent_agent.routers.vector_similarity.implementation import (
    VectorSimilarityWorkflow,
    VectorWorkflowConfig,
    VectorWorkflowError,
)


def _config(*, rerank: bool = False) -> VectorWorkflowConfig:
    return VectorWorkflowConfig.from_mapping(
        {
            "query_rewrite": {
                "model_client": {"client_provider": "OpenAI"},
                "model_request": {"model": "model"},
                "prompt": "C={{context}} Q={{query}}",
            },
            "knowledge_service": {
                "headers": {"Content-Type": "application/json"},
                "retrieval": {
                    "endpoint": "https://service/retrieve",
                    "timeout": 10,
                    "routes": [
                        {"name": "semantic", "top_k": 10},
                        {"name": "keyword", "top_k": 5},
                    ],
                    "max_candidates": 3,
                },
                "reranker": {
                    "enabled": rerank,
                    "endpoint": "https://service/rerank",
                    "timeout": 5,
                    "input_limit": 3,
                    "output_limit": 2,
                },
            },
        }
    )


def _catalog() -> IntentCatalog:
    return IntentCatalog.from_lines(
        [
            '{"intent_name":"fund.buy","intent_description":"Buy"}',
            '{"intent_name":"fund.info","intent_description":"Info"}',
        ]
    )


class Rewriter:
    def __init__(self, result: object = "rewritten") -> None:
        self.result = result
        self.calls: list[dict[str, Any]] = []

    async def rewrite(self, **kwargs: Any) -> str:
        self.calls.append(kwargs)
        if isinstance(self.result, Exception):
            raise self.result
        return self.result  # type: ignore[return-value]


class Service:
    def __init__(self, responses: list[object]) -> None:
        self.responses = responses
        self.calls: list[dict[str, Any]] = []

    async def post(self, **kwargs: Any) -> Mapping[str, Any]:
        self.calls.append(kwargs)
        result = self.responses.pop(0)
        if isinstance(result, Exception):
            raise result
        return result  # type: ignore[return-value]


def _retrieval() -> dict[str, object]:
    return {
        "candidates": [
            {
                "sample_id": "same",
                "intent_name": "fund.buy",
                "content": "lower",
                "score": 0.4,
                "route": "keyword",
            },
            {
                "sample_id": "same",
                "intent_name": "fund.buy",
                "content": "higher",
                "score": 0.9,
                "route": "semantic",
            },
            {
                "sample_id": "info",
                "intent_name": "fund.info",
                "content": "info",
                "score": 0.8,
                "route": "semantic",
            },
            {
                "sample_id": "unknown",
                "intent_name": "unknown",
                "content": "unknown",
                "score": 1.0,
                "route": "semantic",
            },
        ]
    }


@pytest.mark.asyncio
async def test_empty_context_uses_original_query_and_filters_and_deduplicates() -> None:
    rewriter = Rewriter()
    service = Service([_retrieval()])
    workflow = VectorSimilarityWorkflow(rewriter, service)

    result = await workflow.run(
        IntentRequest(query="original"),
        _catalog(),
        {"fund.buy"},
        _config(),
    )

    assert rewriter.calls == []
    assert service.calls[0]["payload"]["query"] == "original"
    assert [item.sample_id for item in result] == ["same"]
    assert result[0].content == "higher"


@pytest.mark.asyncio
async def test_context_must_rewrite_and_render_prompt() -> None:
    rewriter = Rewriter("standalone")
    service = Service([{"candidates": []}])
    workflow = VectorSimilarityWorkflow(rewriter, service)
    request = IntentRequest(
        query="that one",
        context=(Message(role="user", content="fund"),),
    )

    result = await workflow.run(request, _catalog(), set(_catalog()), _config())

    assert result == ()
    assert rewriter.calls[0]["query"] == "that one"
    assert "user: fund" in rewriter.calls[0]["prompt"]
    assert service.calls[0]["payload"]["query"] == "standalone"


@pytest.mark.asyncio
async def test_rewrite_failure_never_falls_back_to_original_query() -> None:
    service = Service([_retrieval()])
    workflow = VectorSimilarityWorkflow(Rewriter(RuntimeError("secret")), service)
    with pytest.raises(VectorWorkflowError, match="query rewrite failed"):
        await workflow.run(
            IntentRequest(
                query="original",
                context=(Message(role="user", content="prior"),),
            ),
            _catalog(),
            set(_catalog()),
            _config(),
        )
    assert service.calls == []


@pytest.mark.asyncio
async def test_reranker_orders_known_candidates() -> None:
    service = Service([_retrieval(), {"candidate_ids": ["info", "same"]}])
    result = await VectorSimilarityWorkflow(Rewriter(), service).run(
        IntentRequest(query="fund"),
        _catalog(),
        set(_catalog()),
        _config(rerank=True),
    )
    assert [item.sample_id for item in result] == ["info", "same"]
    assert service.calls[1]["payload"]["output_limit"] == 2


@pytest.mark.asyncio
async def test_reranker_receives_only_best_sample_per_intent() -> None:
    retrieval = {
        "candidates": [
            {
                "sample_id": "buy-best",
                "intent_name": "fund.buy",
                "content": "best buy example",
                "score": 0.9,
                "route": "semantic",
            },
            {
                "sample_id": "buy-second",
                "intent_name": "fund.buy",
                "content": "second buy example",
                "score": 0.85,
                "route": "semantic",
            },
            {
                "sample_id": "info",
                "intent_name": "fund.info",
                "content": "info example",
                "score": 0.8,
                "route": "semantic",
            },
        ]
    }
    service = Service([retrieval, {"candidate_ids": ["info", "buy-best"]}])

    result = await VectorSimilarityWorkflow(Rewriter(), service).run(
        IntentRequest(query="fund"),
        _catalog(),
        set(_catalog()),
        _config(rerank=True),
    )

    rerank_candidates = service.calls[1]["payload"]["candidates"]
    assert rerank_candidates == [
        {
            "sample_id": "buy-best",
            "intent_name": "fund.buy",
            "intent_description": "Buy",
            "content": "best buy example",
            "score": 0.9,
            "route": "semantic",
        },
        {
            "sample_id": "info",
            "intent_name": "fund.info",
            "intent_description": "Info",
            "content": "info example",
            "score": 0.8,
            "route": "semantic",
        },
    ]
    assert [item.sample_id for item in result] == ["info", "buy-best"]

    without_reranker = await VectorSimilarityWorkflow(Rewriter(), Service([retrieval])).run(
        IntentRequest(query="fund"),
        _catalog(),
        set(_catalog()),
        _config(),
    )
    assert [item.sample_id for item in without_reranker] == [
        "buy-best",
        "buy-second",
        "info",
    ]


@pytest.mark.asyncio
async def test_enabled_reranker_failure_has_no_retrieval_fallback() -> None:
    service = Service([_retrieval(), RuntimeError("sensitive")])
    with pytest.raises(VectorWorkflowError, match="reranker failed") as error:
        await VectorSimilarityWorkflow(Rewriter(), service).run(
            IntentRequest(query="fund"),
            _catalog(),
            set(_catalog()),
            _config(rerank=True),
        )
    assert "sensitive" not in str(error.value)


@pytest.mark.asyncio
async def test_malformed_retrieval_and_reranker_results_fail() -> None:
    workflow = VectorSimilarityWorkflow(Rewriter(), Service([{"wrong": []}]))
    with pytest.raises(VectorWorkflowError, match="retrieval response"):
        await workflow.run(IntentRequest(query="fund"), _catalog(), set(_catalog()), _config())

    workflow = VectorSimilarityWorkflow(Rewriter(), Service([_retrieval(), {"candidate_ids": ["missing"]}]))
    with pytest.raises(VectorWorkflowError, match="unknown candidate"):
        await workflow.run(
            IntentRequest(query="fund"),
            _catalog(),
            set(_catalog()),
            _config(rerank=True),
        )
