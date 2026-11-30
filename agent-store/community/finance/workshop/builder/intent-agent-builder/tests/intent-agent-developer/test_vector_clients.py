from __future__ import annotations

import json
import urllib.error
import urllib.request
from typing import Any, Self

import pytest
from intent_agent import Message
from intent_agent.routers.vector_similarity.implementation import (
    JsonHttpKnowledgeServiceClient,
    OpenJiuwenQueryRewriteClient,
    VectorWorkflowError,
)


class Response:
    def __init__(self, value: object) -> None:
        self.value = value

    def __enter__(self) -> Self:
        return self

    @staticmethod
    def __exit__(*args: object) -> None:
        return None

    def read(self) -> bytes:
        return json.dumps(self.value).encode()


@pytest.mark.asyncio
async def test_http_client_posts_json_and_returns_object(monkeypatch) -> None:
    captured: dict[str, Any] = {}

    def urlopen(request: urllib.request.Request, timeout: float):
        captured.update(request=request, timeout=timeout)
        return Response({"candidates": []})

    monkeypatch.setattr(urllib.request, "urlopen", urlopen)
    result = await JsonHttpKnowledgeServiceClient().post(
        endpoint="https://service.example.internal/retrieve",
        headers={"Authorization": "secret"},
        payload={"query": "fund"},
        timeout=2,
    )
    assert result == {"candidates": []}
    assert captured["timeout"] == 2
    assert json.loads(captured["request"].data) == {"query": "fund"}


@pytest.mark.asyncio
async def test_http_timeout_remains_timeout(monkeypatch) -> None:
    def urlopen(*args: object, **kwargs: object):
        raise urllib.error.URLError(TimeoutError())

    monkeypatch.setattr(urllib.request, "urlopen", urlopen)
    with pytest.raises(TimeoutError, match="timed out"):
        await JsonHttpKnowledgeServiceClient().post(
            endpoint="https://service.example.internal",
            headers={},
            payload={},
            timeout=1,
        )


@pytest.mark.asyncio
async def test_http_failure_and_invalid_json_are_safe(monkeypatch) -> None:
    def failed(*args: object, **kwargs: object):
        raise urllib.error.URLError("secret host detail")

    monkeypatch.setattr(urllib.request, "urlopen", failed)
    with pytest.raises(VectorWorkflowError, match="request failed") as error:
        await JsonHttpKnowledgeServiceClient().post(
            endpoint="https://service.example.internal",
            headers={},
            payload={},
            timeout=1,
        )
    assert "secret host detail" not in str(error.value)

    monkeypatch.setattr(urllib.request, "urlopen", lambda *args, **kwargs: Response([]))
    with pytest.raises(VectorWorkflowError, match="must be an object"):
        await JsonHttpKnowledgeServiceClient().post(
            endpoint="https://service.example.internal",
            headers={},
            payload={},
            timeout=1,
        )


@pytest.mark.asyncio
async def test_openjiuwen_query_rewriter_builds_model_from_resolved_config() -> None:
    captured: dict[str, Any] = {}

    class ModelResponse:
        content = "  standalone fund purchase  "

    class Model:
        async def invoke(self, messages: str) -> ModelResponse:
            captured["prompt"] = messages
            return ModelResponse()

    def factory(model_client, model_request):
        captured["model_client"] = dict(model_client)
        captured["model_request"] = dict(model_request)
        return Model()

    result = await OpenJiuwenQueryRewriteClient(factory).rewrite(
        query="that one",
        context=(Message(role="user", content="fund"),),
        model_client={
            "client_provider": "OpenAI",
            "api_base": "https://model.example/v1",
            "api_key": "resolved-secret",
        },
        model_request={"model": "rewrite-model"},
        prompt="Context: user: fund\nQuery: that one\nRewrite:",
    )

    assert result == "standalone fund purchase"
    assert captured["model_client"]["api_key"] == "resolved-secret"
    assert captured["model_request"] == {"model": "rewrite-model"}
    assert "user: fund" in captured["prompt"]


@pytest.mark.asyncio
async def test_openjiuwen_query_rewriter_rejects_non_text_content() -> None:

    class ModelResponse:
        content = ["not", "text"]

    class Model:
        async def invoke(self, messages: str) -> ModelResponse:
            del messages
            return ModelResponse()

    with pytest.raises(VectorWorkflowError, match="invalid content"):
        await OpenJiuwenQueryRewriteClient(lambda *_: Model()).rewrite(
            query="that one",
            context=(Message(role="user", content="fund"),),
            model_client={},
            model_request={},
            prompt="rewrite",
        )
