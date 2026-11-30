"""Verify API base URLs come from config/env, not hardcoded hosts."""

from __future__ import annotations

import pytest

from data_factory.envconfig import resolve_base_url
from data_factory.inspection.llm_client import LlmInspectionClient
from data_factory.similarity.embedding import HttpEmbedding, build_embedder
from data_factory.synthesis.llm_client import OpenAISynthesisClient


@pytest.fixture(autouse=True)
def _clear_base_url_env(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in (
        "DF_SYNTHESIS_BASE_URL",
        "DF_INSPECTION_BASE_URL",
        "DF_EMBEDDING_BASE_URL",
        "DF_SYNTHESIS_MODEL",
        "DF_INSPECTION_MODEL",
        "DF_EMBEDDING_MODEL",
    ):
        monkeypatch.delenv(name, raising=False)


def test_resolve_base_url_prefers_config_then_env(monkeypatch: pytest.MonkeyPatch) -> None:
    assert resolve_base_url(None, "DF_SYNTHESIS_BASE_URL") == ""
    assert resolve_base_url(" https://cfg.example/v1/ ", "DF_SYNTHESIS_BASE_URL") == ("https://cfg.example/v1")
    monkeypatch.setenv("DF_SYNTHESIS_BASE_URL", "https://env.example/v1")
    assert resolve_base_url(None, "DF_SYNTHESIS_BASE_URL") == "https://env.example/v1"
    assert resolve_base_url("https://cfg-wins.example/v1", "DF_SYNTHESIS_BASE_URL") == ("https://cfg-wins.example/v1")


def test_clients_have_empty_base_url_without_config_or_env() -> None:
    assert OpenAISynthesisClient({}).base_url == ""
    assert LlmInspectionClient({}).base_url == ""
    assert HttpEmbedding({}).base_url == ""


def test_clients_read_distinct_env_vars(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("DF_SYNTHESIS_BASE_URL", "https://env-synth.example/v1")
    monkeypatch.setenv("DF_INSPECTION_BASE_URL", "https://env-insp.example/v1")
    monkeypatch.setenv("DF_EMBEDDING_BASE_URL", "https://env-emb.example/v1")
    assert OpenAISynthesisClient({}).base_url == "https://env-synth.example/v1"
    assert LlmInspectionClient({}).base_url == "https://env-insp.example/v1"
    assert HttpEmbedding({}).base_url == "https://env-emb.example/v1"


def test_build_embedder_still_mocks_without_api_key() -> None:
    emb = build_embedder({})
    assert emb.__class__.__name__ == "MockEmbedding"


def test_remote_helpers_require_base_url_env(monkeypatch: pytest.MonkeyPatch) -> None:
    from tests.data_factory import remote_helpers as rh

    # Prevent load_remote_env() from re-loading remote.env and overriding monkeypatch.
    monkeypatch.setattr(rh, "_ENV_LOADED", True)
    monkeypatch.setenv("DF_SYNTHESIS_API_KEY", "test-key")
    monkeypatch.delenv("DF_SYNTHESIS_BASE_URL", raising=False)
    # Ensure helpers re-read env (module caches load flag only).
    with pytest.raises(RuntimeError, match="DF_SYNTHESIS_BASE_URL"):
        rh.synthesis_llm_cfg()

    monkeypatch.setenv("DF_SYNTHESIS_BASE_URL", "https://remote.example/v1")
    cfg = rh.synthesis_llm_cfg()
    assert cfg["base_url"] == "https://remote.example/v1"
    assert cfg["api_key"] == "test-key"
