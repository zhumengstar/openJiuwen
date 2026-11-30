"""Immutable contracts for the vector-similarity candidate workflow."""

from __future__ import annotations

import math
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from types import MappingProxyType
from typing import Any


class VectorConfigurationError(ValueError):
    """Resolved vector Router configuration is internally inconsistent."""


class VectorWorkflowError(RuntimeError):
    """A vector workflow dependency returned an unusable response."""


def _object(value: object, field: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise VectorConfigurationError(f"{field} must be an object")
    return value


def _text(value: object, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise VectorConfigurationError(f"{field} must be a non-empty string")
    return value


def _positive_int(value: object, field: str) -> int:
    is_boolean = isinstance(value, bool)
    is_integer = isinstance(value, int)
    is_positive = is_integer and value >= 1
    if not all((not is_boolean, is_integer, is_positive)):
        raise VectorConfigurationError(f"{field} must be a positive integer")
    return value


def _positive_float(value: object, field: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise VectorConfigurationError(f"{field} must be positive")
    number = float(value)
    if not math.isfinite(number) or number <= 0:
        raise VectorConfigurationError(f"{field} must be positive")
    return number


def _freeze(value: Mapping[str, Any]) -> Mapping[str, Any]:
    return MappingProxyType(dict(value))


@dataclass(frozen=True, slots=True)
class RetrievalRoute:
    name: str
    top_k: int

    def __post_init__(self) -> None:
        _text(self.name, "route.name")
        _positive_int(self.top_k, "route.top_k")


@dataclass(frozen=True, slots=True)
class QueryRewriteConfig:
    model_client: Mapping[str, Any]
    model_request: Mapping[str, Any]
    prompt: str


@dataclass(frozen=True, slots=True)
class RetrievalConfig:
    endpoint: str
    timeout: float
    routes: tuple[RetrievalRoute, ...]
    max_candidates: int


@dataclass(frozen=True, slots=True)
class RerankerConfig:
    enabled: bool
    endpoint: str | None
    timeout: float
    input_limit: int
    output_limit: int


@dataclass(frozen=True, slots=True)
class VectorWorkflowConfig:
    query_rewrite: QueryRewriteConfig
    headers: Mapping[str, str]
    retrieval: RetrievalConfig
    reranker: RerankerConfig

    @classmethod
    def from_mapping(cls, value: Mapping[str, Any]) -> VectorWorkflowConfig:
        rewrite = _object(value.get("query_rewrite"), "query_rewrite")
        prompt = _text(rewrite.get("prompt"), "query_rewrite.prompt")
        if "{{query}}" not in prompt or "{{context}}" not in prompt:
            raise VectorConfigurationError("query_rewrite.prompt must contain {{query}} and {{context}}")
        model_client = _object(rewrite.get("model_client"), "query_rewrite.model_client")
        model_request = _object(rewrite.get("model_request"), "query_rewrite.model_request")
        verify_ssl = model_client.get("verify_ssl")
        if verify_ssl is True and not model_client.get("ssl_cert"):
            raise VectorConfigurationError("query_rewrite.model_client.ssl_cert is required when verify_ssl is true")

        service = _object(value.get("knowledge_service"), "knowledge_service")
        raw_headers = _object(service.get("headers"), "knowledge_service.headers")
        headers = {
            _text(key, "knowledge_service.headers key"): _text(item, f"knowledge_service.headers.{key}")
            for key, item in raw_headers.items()
        }

        retrieval = _object(service.get("retrieval"), "knowledge_service.retrieval")
        raw_routes = retrieval.get("routes")
        if isinstance(raw_routes, (str, bytes)) or not isinstance(raw_routes, Sequence):
            raise VectorConfigurationError("knowledge_service.retrieval.routes must be a list")
        routes = tuple(
            RetrievalRoute(
                name=_text(_object(item, "route").get("name"), "route.name"),
                top_k=_positive_int(_object(item, "route").get("top_k"), "route.top_k"),
            )
            for item in raw_routes
        )
        if not routes or len({route.name for route in routes}) != len(routes):
            raise VectorConfigurationError("retrieval routes must be non-empty and unique")

        raw_reranker = service.get("reranker")
        if raw_reranker is None:
            reranker: Mapping[str, Any] = {"enabled": False}
        else:
            reranker = _object(raw_reranker, "knowledge_service.reranker")
        enabled = reranker.get("enabled")
        if not isinstance(enabled, bool):
            raise VectorConfigurationError("knowledge_service.reranker.enabled is invalid")
        input_limit = _positive_int(
            reranker.get("input_limit", retrieval.get("max_candidates")),
            "reranker.input_limit",
        )
        output_limit = _positive_int(reranker.get("output_limit", input_limit), "reranker.output_limit")
        if output_limit > input_limit:
            raise VectorConfigurationError("reranker.output_limit cannot exceed input_limit")

        return cls(
            query_rewrite=QueryRewriteConfig(
                model_client=_freeze(model_client),
                model_request=_freeze(model_request),
                prompt=prompt,
            ),
            headers=MappingProxyType(headers),
            retrieval=RetrievalConfig(
                endpoint=_text(retrieval.get("endpoint"), "retrieval.endpoint"),
                timeout=_positive_float(retrieval.get("timeout"), "retrieval.timeout"),
                routes=routes,
                max_candidates=_positive_int(retrieval.get("max_candidates"), "retrieval.max_candidates"),
            ),
            reranker=RerankerConfig(
                enabled=enabled,
                endpoint=(_text(reranker.get("endpoint"), "reranker.endpoint") if enabled else None),
                timeout=_positive_float(
                    reranker.get("timeout", retrieval.get("timeout")),
                    "reranker.timeout",
                ),
                input_limit=input_limit,
                output_limit=output_limit,
            ),
        )


@dataclass(frozen=True, slots=True)
class SampleCandidate:
    sample_id: str
    intent_name: str
    content: str
    score: float
    route: str

    def __post_init__(self) -> None:
        _text(self.sample_id, "sample_id")
        _text(self.intent_name, "intent_name")
        _text(self.content, "content")
        _text(self.route, "route")
        is_boolean = isinstance(self.score, bool)
        is_number = isinstance(self.score, (int, float))
        is_finite = is_number and math.isfinite(self.score)
        if not all((not is_boolean, is_number, is_finite)):
            raise VectorWorkflowError("candidate score must be finite")
