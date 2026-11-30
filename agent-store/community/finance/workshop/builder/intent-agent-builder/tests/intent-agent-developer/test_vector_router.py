from __future__ import annotations

from typing import Any

import pytest
from intent_agent import IntentCatalog, IntentMode, IntentRequest, IntentRoute
from intent_agent.router import RouterConfigurationError
from intent_agent.routers.vector_similarity.implementation import SampleCandidate
from intent_agent.routers.vector_similarity.implementation.router_impl import (
    VectorSimilarityRouter,
)


def _catalog() -> IntentCatalog:
    return IntentCatalog.from_lines(['{"intent_name":"a","intent_description":"A"}'])


class Workflow:
    def __init__(self, result: object) -> None:
        self.result = result
        self.calls: list[tuple[object, ...]] = []

    async def run(self, *args: object) -> tuple[SampleCandidate, ...]:
        self.calls.append(args)
        if isinstance(self.result, Exception):
            raise self.result
        return self.result  # type: ignore[return-value]


def _config() -> dict[str, Any]:
    return {
        "query_rewrite": {
            "model_client": {},
            "model_request": {},
            "prompt": "{{context}} {{query}}",
        },
        "knowledge_service": {
            "headers": {"Content-Type": "application/json"},
            "retrieval": {
                "endpoint": "https://service",
                "timeout": 1,
                "routes": [{"name": "semantic", "top_k": 1}],
                "max_candidates": 1,
            },
        },
    }


@pytest.mark.asyncio
async def test_router_composes_workflow_and_returns_intent_result() -> None:
    workflow = Workflow((SampleCandidate("1", "a", "sample", 0.9, "semantic"),))
    result = await VectorSimilarityRouter(workflow).route(  # type: ignore[arg-type]
        IntentRequest(query="query"),
        IntentMode.GATE,
        _config(),
        _catalog(),
    )
    assert result.route is IntentRoute.GATE
    assert result.intents == (_catalog()["a"],)
    assert len(workflow.calls) == 1


@pytest.mark.asyncio
async def test_invalid_config_is_router_configuration_error() -> None:
    with pytest.raises(RouterConfigurationError):
        await VectorSimilarityRouter(Workflow(())).route(  # type: ignore[arg-type]
            IntentRequest(query="query"),
            IntentMode.GATE,
            {},
            _catalog(),
        )


@pytest.mark.asyncio
async def test_workflow_failure_propagates_as_technical_failure() -> None:
    with pytest.raises(RuntimeError, match="upstream"):
        await VectorSimilarityRouter(Workflow(RuntimeError("upstream"))).route(  # type: ignore[arg-type]
            IntentRequest(query="query"),
            IntentMode.GATE,
            _config(),
            _catalog(),
        )
