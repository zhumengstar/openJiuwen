"""Injected client boundaries for vector workflow dependencies."""

from __future__ import annotations

import asyncio
import json
import socket
import urllib.error
import urllib.request
from collections.abc import Callable, Mapping
from typing import Any, Protocol

from intent_agent.contracts import Message

from .contracts import VectorWorkflowError


class QueryRewriteClient(Protocol):
    async def rewrite(
        self,
        *,
        query: str,
        context: tuple[Message, ...],
        model_client: Mapping[str, Any],
        model_request: Mapping[str, Any],
        prompt: str,
    ) -> str:
        ...


class _ModelInvoker(Protocol):
    async def invoke(self, messages: str) -> Any:
        ...


ModelFactory = Callable[
    [Mapping[str, Any], Mapping[str, Any]],
    _ModelInvoker,
]


def _create_openjiuwen_model(
    model_client: Mapping[str, Any],
    model_request: Mapping[str, Any],
) -> _ModelInvoker:
    from openjiuwen.core.foundation.llm import (  # type: ignore[import-untyped]
        Model,
        ModelClientConfig,
        ModelRequestConfig,
    )

    return Model(
        ModelClientConfig(**dict(model_client)),
        ModelRequestConfig(**dict(model_request)),
    )


class OpenJiuwenQueryRewriteClient:
    """Create an openJiuwen Model from resolved Router config and rewrite a query."""

    def __init__(
        self,
        model_factory: ModelFactory | None = None,
        model_client_overrides: Mapping[str, Any] | None = None,
    ) -> None:
        self._model_factory = model_factory or _create_openjiuwen_model
        self._model_client_overrides = dict(model_client_overrides or {})

    async def rewrite(
        self,
        *,
        query: str,
        context: tuple[Message, ...],
        model_client: Mapping[str, Any],
        model_request: Mapping[str, Any],
        prompt: str,
    ) -> str:
        del query, context
        resolved_model_client = dict(model_client)
        resolved_model_client.update(self._model_client_overrides)
        response = await self._model_factory(resolved_model_client, model_request).invoke(prompt)
        content = getattr(response, "content", None)
        if not isinstance(content, str) or not content.strip():
            raise VectorWorkflowError("query rewrite model returned invalid content")
        return content.strip()


class KnowledgeServiceClient(Protocol):
    async def post(
        self,
        *,
        endpoint: str,
        headers: Mapping[str, str],
        payload: Mapping[str, Any],
        timeout: float,
    ) -> Mapping[str, Any]:
        ...


class JsonHttpKnowledgeServiceClient:
    """Small stdlib JSON POST adapter with safe error messages."""

    async def post(
        self,
        *,
        endpoint: str,
        headers: Mapping[str, str],
        payload: Mapping[str, Any],
        timeout: float,
    ) -> Mapping[str, Any]:
        return await asyncio.to_thread(self._post_sync, endpoint, headers, payload, timeout)

    @staticmethod
    def _post_sync(
        endpoint: str,
        headers: Mapping[str, str],
        payload: Mapping[str, Any],
        timeout: float,
    ) -> Mapping[str, Any]:
        request = urllib.request.Request(
            endpoint,
            data=json.dumps(payload, separators=(",", ":")).encode("utf-8"),
            headers=dict(headers),
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                value = json.loads(response.read().decode("utf-8"))
        except TimeoutError as exc:
            raise TimeoutError("Knowledge Service request timed out") from exc
        except urllib.error.URLError as exc:
            if isinstance(exc.reason, (TimeoutError, socket.timeout)):
                raise TimeoutError("Knowledge Service request timed out") from exc
            raise VectorWorkflowError("Knowledge Service request failed") from exc
        except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise VectorWorkflowError("Knowledge Service response is invalid") from exc
        if not isinstance(value, Mapping):
            raise VectorWorkflowError("Knowledge Service response must be an object")
        return value
