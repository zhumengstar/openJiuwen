"""Unit tests for openjiuwen LLM bridge (mocked client; no remote calls)."""

from __future__ import annotations

from types import SimpleNamespace

import pytest

from data_factory import core_bridge
from tests.test_identifiers import make_test_credential


def _installed_provider() -> str:
    from openjiuwen.core.foundation.llm.schema.config import ProviderType

    return next(member.value for member in ProviderType)


def test_chat_completions_uses_model_client(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    calls: list[dict] = []
    monkeypatch.setenv(core_bridge.ENV_LLM_PROVIDER, _installed_provider())

    class FakeClient:
        def __init__(self, model_config, client_config) -> None:
            self.model_config = model_config
            self.client_config = client_config

        @staticmethod
        async def invoke(messages, **kwargs):
            calls.append({"messages": messages, **kwargs})
            return SimpleNamespace(content="hello-from-core")

    monkeypatch.setattr(
        "openjiuwen.core.foundation.llm.OpenAIModelClient",
        FakeClient,
        raising=False,
    )
    # Patch where core_bridge imports from
    import openjiuwen.core.foundation.llm as llm_mod

    monkeypatch.setattr(llm_mod, "OpenAIModelClient", FakeClient)

    out = core_bridge.chat_completions(
        api_key=make_test_credential("core-bridge-chat"),
        base_url="https://example.invalid/v1",
        model="gpt-test",
        messages=[{"role": "user", "content": "hi"}],
        temperature=0.1,
        max_tokens=32,
        n=1,
        timeout=10,
    )
    assert out == ["hello-from-core"]
    assert len(calls) == 1
    assert calls[0]["messages"][0]["content"] == "hi"


def test_chat_completions_n_loops(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv(core_bridge.ENV_LLM_PROVIDER, _installed_provider())

    class FakeClient:
        def __init__(self, *args, **kwargs) -> None:
            self.i = 0

        async def invoke(self, messages, **kwargs):
            self.i += 1
            return SimpleNamespace(content=f"q{self.i}")

    import openjiuwen.core.foundation.llm as llm_mod

    monkeypatch.setattr(llm_mod, "OpenAIModelClient", FakeClient)

    out = core_bridge.chat_completions(
        api_key=make_test_credential("core-bridge-loop"),
        base_url="https://example.invalid/v1",
        model="gpt-test",
        messages=[{"role": "user", "content": "hi"}],
        temperature=0.0,
        max_tokens=16,
        n=3,
        timeout=5,
    )
    assert out == ["q1", "q2", "q3"]
