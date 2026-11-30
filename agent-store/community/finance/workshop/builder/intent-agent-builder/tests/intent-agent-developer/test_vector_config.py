from __future__ import annotations

import copy
import zipfile
from pathlib import Path

import pytest
from intent_agent import IntentAgentConfigLoader, RouterDescriptorRegistry
from intent_agent.configuration import IntentAgentConfigurationError
from intent_agent.routers.vector_similarity import ROUTER_ROOT
from intent_agent.routers.vector_similarity.implementation import (
    VectorConfigurationError,
    VectorWorkflowConfig,
)


def _raw_config() -> dict[str, object]:
    return {
        "query_rewrite": {
            "model_client": {
                "client_provider": "OpenAI",
                "api_base": "${QUERY_REWRITE_API_BASE}",
                "api_key": "${QUERY_REWRITE_API_KEY}",
                "timeout": 60,
                "verify_ssl": False,
            },
            "model_request": {"model": "${QUERY_REWRITE_MODEL}"},
            "prompt": "{{context}}\n{{query}}",
        },
        "knowledge_service": {
            "headers": {
                "Content-Type": "application/json",
                "Authorization": "${KNOWLEDGE_TOKEN}",
            },
            "retrieval": {
                "endpoint": "https://knowledge.example/retrieve",
                "timeout": 30,
                "routes": [{"name": "semantic", "top_k": 20}],
                "max_candidates": 30,
            },
            "reranker": {
                "enabled": True,
                "endpoint": "https://knowledge.example/rerank",
                "timeout": 30,
                "input_limit": 30,
                "output_limit": 10,
            },
        },
    }


def _resolved() -> dict[str, str]:
    return {
        "QUERY_REWRITE_API_BASE": "https://model.example",
        "QUERY_REWRITE_API_KEY": "model-secret",
        "QUERY_REWRITE_MODEL": "model",
        "KNOWLEDGE_TOKEN": "Bearer __YOUR_TOKEN__",
    }


def test_packaged_descriptor_template_and_runtime_config_are_valid() -> None:
    registry = RouterDescriptorRegistry.discover(ROUTER_ROOT.parent)
    loaded = IntentAgentConfigLoader(registry).load(
        {
            "schema_version": "1",
            "mode": "gate_loop",
            "router": {"type": "vector_similarity", "config": _raw_config()},
        },
        environment=_resolved(),
    )

    parsed = VectorWorkflowConfig.from_mapping(loaded.router_config)
    assert registry.registered_types == ("vector_similarity",)
    assert parsed.query_rewrite.model_client["client_provider"] == "OpenAI"
    assert parsed.retrieval.routes[0].name == "semantic"


@pytest.mark.parametrize(
    "mutate",
    [
        lambda value: value["query_rewrite"]["model_client"].update({"client_provider": "Custom"}),
        lambda value: value["query_rewrite"].update({"prompt": "{{query}}"}),
        lambda value: value["knowledge_service"]["retrieval"].update({"routes": []}),
        lambda value: value["knowledge_service"]["retrieval"]["routes"][0].update({"top_k": 0}),
    ],
)
def test_schema_rejects_invalid_vector_config(mutate) -> None:
    value = _raw_config()
    mutate(value)
    registry = RouterDescriptorRegistry.discover(ROUTER_ROOT.parent)
    with pytest.raises(IntentAgentConfigurationError):
        IntentAgentConfigLoader(registry).load(
            {
                "schema_version": "1",
                "mode": "gate",
                "router": {"type": "vector_similarity", "config": value},
            },
            environment=_resolved(),
        )


def test_runtime_rejects_duplicate_routes_and_invalid_reranker_limit() -> None:
    duplicate = copy.deepcopy(_raw_config())
    duplicate["knowledge_service"]["retrieval"]["routes"].append({"name": "semantic", "top_k": 10})
    with pytest.raises(VectorConfigurationError, match="unique"):
        VectorWorkflowConfig.from_mapping(duplicate)

    invalid_limit = _raw_config()
    invalid_limit["knowledge_service"]["reranker"].update({"input_limit": 2, "output_limit": 3})
    with pytest.raises(VectorConfigurationError, match="cannot exceed"):
        VectorWorkflowConfig.from_mapping(invalid_limit)


def test_runtime_requires_certificate_when_tls_verification_is_enabled() -> None:
    value = _raw_config()
    value["query_rewrite"]["model_client"]["verify_ssl"] = True

    with pytest.raises(VectorConfigurationError, match="ssl_cert is required"):
        VectorWorkflowConfig.from_mapping(value)


def test_reranker_is_optional_and_disabled_form_is_minimal() -> None:
    omitted = _raw_config()
    del omitted["knowledge_service"]["reranker"]
    assert VectorWorkflowConfig.from_mapping(omitted).reranker.enabled is False

    disabled = _raw_config()
    disabled["knowledge_service"]["reranker"] = {"enabled": False}
    registry = RouterDescriptorRegistry.discover(ROUTER_ROOT.parent)
    loaded = IntentAgentConfigLoader(registry).load(
        {
            "schema_version": "1",
            "mode": "gate",
            "router": {"type": "vector_similarity", "config": disabled},
        },
        environment=_resolved(),
    )
    assert VectorWorkflowConfig.from_mapping(loaded.router_config).reranker.endpoint is None


def test_built_wheel_contains_router_resources() -> None:
    wheels = sorted((Path(__file__).parents[4] / ".specify" / "FEAT-003" / "evidence" / "dist").glob("*.whl"))
    if not wheels:
        pytest.skip("wheel is verified by the build command")
    with zipfile.ZipFile(wheels[-1]) as archive:
        names = set(archive.namelist())
    prefix = "intent_agent/routers/vector_similarity/"
    assert prefix + "router-descriptor.yaml" in names
    assert prefix + "config.schema.json" in names
    assert prefix + "config.template.yaml" in names
