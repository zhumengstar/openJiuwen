"""Opt-in remote LLM API connectivity tests (百炼 / 智谱).

Configure keys in ``tests/data_factory/remote.env`` (see ``remote.env.example``).
Skipped unless ``DF_REMOTE_LLM=1``.

Note: Stage-level and full-pipeline remote tests have been moved to
``test_live_llm.py`` which uses the DataFactoryAgent (0.1.1 Agent architecture)
instead of the old RPC Orchestrator pipeline.
"""

from __future__ import annotations

import pytest

from data_factory.core_bridge import chat_completions
from data_factory.similarity.embedding import HttpEmbedding
from data_factory.synthesis.catalog import load_intent_catalog
from data_factory.synthesis.config import resolve_synthesis_config
from tests.data_factory import remote_helpers as rh

pytestmark = pytest.mark.integration

_skip_remote = pytest.mark.skipif(not rh.remote_enabled(), reason="set DF_REMOTE_LLM=1 to run remote tests")


def test_user_style_config_resolution_offline() -> None:
    """No network: user's style name/description resolve into synthesis config."""
    cfg = resolve_synthesis_config(rh.user_style_config(target_count=2))
    assert cfg.generator_kind == "llm"
    assert cfg.style_name == rh.USER_STYLE_NAME
    assert cfg.style_description == rh.USER_STYLE_DESCRIPTION
    assert cfg.max_query_chars == rh.REMOTE_MAX_QUERY_CHARS


def test_user_catalog_fixture_loads() -> None:
    intents = load_intent_catalog(rh.catalog_path())
    assert len(intents) >= 1
    assert intents[0]["intent_name"]
    assert intents[0]["intent_description"]


def test_remote_env_example_exists_and_separates_keys() -> None:
    """Template must document three independent keys (synth ≠ embedding)."""
    text = rh.REMOTE_ENV_EXAMPLE.read_text(encoding="utf-8")
    assert "DF_SYNTHESIS_API_KEY=" in text
    assert "DF_INSPECTION_API_KEY=" in text
    assert "DF_EMBEDDING_API_KEY=" in text
    assert "DF_REMOTE_LLM=" in text


@_skip_remote
def test_remote_bailian_synthesis_chat() -> None:
    cfg = rh.synthesis_llm_cfg()
    texts = chat_completions(
        api_key=cfg["api_key"],
        base_url=cfg["base_url"],
        model=cfg["model"],
        messages=[
            {"role": "system", "content": "只回复一个汉字：好"},
            {"role": "user", "content": "请回复"},
        ],
        temperature=0.0,
        max_tokens=8,
        n=1,
        timeout=int(cfg["timeout"]),
    )
    assert texts and texts[0].strip()


@_skip_remote
def test_remote_zhipu_inspection_chat() -> None:
    cfg = rh.inspection_llm_cfg()
    texts = chat_completions(
        api_key=cfg["api_key"],
        base_url=cfg["base_url"],
        model=cfg["model"],
        messages=[
            {
                "role": "system",
                "content": ('你是质检助手。最终只输出一行 JSON：{"passed": true, "reason": ""}，不要解释。'),
            },
            {"role": "user", "content": 'query: 查余额\nintentlist: ["查余额"]'},
        ],
        temperature=0.0,
        max_tokens=int(cfg["max_tokens"]),
        n=1,
        timeout=int(cfg["timeout"]),
    )
    assert texts and texts[0].strip()


@_skip_remote
def test_remote_bailian_embedding_v4() -> None:
    emb = HttpEmbedding(rh.embedding_cfg())
    vectors = emb.embed(["如果余额不足，我还能转账吗", "查一下账户余额"])
    assert len(vectors) == 2
    assert all(isinstance(v, list) and len(v) > 8 for v in vectors)
