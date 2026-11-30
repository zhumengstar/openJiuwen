"""TEST-002: generators."""

from __future__ import annotations

from data_factory.synthesis.generator import (
    LlmGenerator,
    MockGenerator,
    ShortfallGenerator,
)


def test_mock_returns_exact_target() -> None:
    samples = MockGenerator().generate(
        intent_name="查余额",
        intent_description="desc",
        target_count=5,
        style_name="plain",
        style_description="d",
        prompt=None,
    )
    assert len(samples) == 5
    assert all(s.context == "" for s in samples)
    assert all(s.intentlist == ["查余额"] for s in samples)


def test_shortfall_returns_fewer() -> None:
    samples = ShortfallGenerator(return_count=1).generate(
        intent_name="转账",
        intent_description="desc",
        target_count=5,
        style_name="plain",
        style_description="d",
        prompt=None,
    )
    assert len(samples) == 1


def test_llm_generator_uses_client() -> None:

    class FakeClient:
        @staticmethod
        def complete(*, system: str, user: str, n: int) -> list[str]:
            assert "手机银行" in system
            assert "20" in system
            assert "plain" in system
            assert "意图名称：查余额" in user
            return ["查下余额", "我要看余额", "余额多少"]

    samples = LlmGenerator(FakeClient(), synthesis_llm={"api_key": "x", "model": "m"}).generate(
        intent_name="查余额",
        intent_description="desc",
        target_count=3,
        style_name="plain",
        style_description="d",
        prompt=None,
        max_query_chars=20,
    )
    assert len(samples) == 3
    assert all(len(s.query) <= 20 for s in samples)


def test_llm_generator_drops_overlong_queries() -> None:

    class FakeClient:
        @staticmethod
        def complete(*, system: str, user: str, n: int) -> list[str]:
            return ["短句", "这是一条远远超过二十个字限制的超长用户查询语句不应该保留"]

    samples = LlmGenerator(FakeClient()).generate(
        intent_name="查余额",
        intent_description="desc",
        target_count=2,
        style_name="plain",
        style_description="d",
        prompt=None,
        max_query_chars=20,
    )
    assert len(samples) == 1
    assert samples[0].query == "短句"


def test_llm_generator_splits_multiline_block() -> None:

    class FakeClient:
        @staticmethod
        def complete(*, system: str, user: str, n: int) -> list[str]:
            assert n == 1
            return ["1. 查下余额\n2. 我要看余额\n3. 余额多少"]

    samples = LlmGenerator(FakeClient()).generate(
        intent_name="查余额",
        intent_description="desc",
        target_count=3,
        style_name="plain",
        style_description="d",
        prompt=None,
        max_query_chars=20,
    )
    assert [s.query for s in samples] == ["查下余额", "我要看余额", "余额多少"]


def test_llm_generator_custom_prompt_overrides_default() -> None:

    class FakeClient:
        @staticmethod
        def complete(*, system: str, user: str, n: int) -> list[str]:
            assert system == "自定义系统提示"
            return ["一条"]

    samples = LlmGenerator(FakeClient()).generate(
        intent_name="转账",
        intent_description="desc",
        target_count=1,
        style_name="plain",
        style_description="d",
        prompt="自定义系统提示",
    )
    assert samples[0].query == "一条"


def test_max_query_chars_in_config() -> None:
    from data_factory.synthesis.config import resolve_synthesis_config

    cfg = resolve_synthesis_config({})
    assert cfg.max_query_chars == 20
    cfg2 = resolve_synthesis_config({"max_query_chars": 15})
    assert cfg2.max_query_chars == 15
