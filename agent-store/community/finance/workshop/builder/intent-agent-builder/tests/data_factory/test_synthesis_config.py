"""TEST-001: synthesis config resolution."""

from __future__ import annotations

from data_factory.synthesis.config import (
    DEFAULT_MAX_QUERY_CHARS,
    DEFAULT_STYLE_DESCRIPTION,
    DEFAULT_STYLE_NAME,
    DEFAULT_TARGET_COUNT,
    resolve_synthesis_config,
)


def test_default_targets_and_plain_style() -> None:
    cfg = resolve_synthesis_config({})
    assert cfg.default_target_count == DEFAULT_TARGET_COUNT
    assert cfg.target_for("查余额") == 5
    assert cfg.style_name == DEFAULT_STYLE_NAME
    assert cfg.style_description == DEFAULT_STYLE_DESCRIPTION
    assert cfg.generator_kind == "llm"
    assert cfg.max_query_chars == DEFAULT_MAX_QUERY_CHARS


def test_override_balance_intent_target() -> None:
    cfg = resolve_synthesis_config({"per_intent_targets": {"查余额": 10}, "generator": "mock"})
    assert cfg.target_for("查余额") == 10
    assert cfg.target_for("转账") == 5
