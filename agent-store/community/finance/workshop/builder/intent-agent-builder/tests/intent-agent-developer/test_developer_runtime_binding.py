from __future__ import annotations

import asyncio
from dataclasses import dataclass

import pytest
from developer import RuntimeBindingError, create_runtime_app


class FakeAgentApp:
    def __init__(self, **metadata):
        self.metadata = metadata
        self.agent = None
        self.query_hook = None

    def query(self, function):
        self.query_hook = function
        return function


class StubDeveloperAgent:
    def __init__(self) -> None:
        self.calls = []

    async def invoke(self, inputs, *, session=None):
        self.calls.append((inputs, session))
        return {"status": "SUCCESS", "source": "same-instance"}


@dataclass
class Request:
    data: dict
    conversation_id: str | None = None

    def model_dump(self):
        return {
            "data": self.data,
            "conversation_id": self.conversation_id,
        }


def test_runtime_registers_and_queries_the_same_developer_agent() -> None:
    agent = StubDeveloperAgent()
    app = create_runtime_app(agent, agent_app_cls=FakeAgentApp)

    async def invoke():
        items = []
        async for item in app.query_hook(
            [
                {
                    "role": "user",
                    "content": "生成 IntentAgent",
                    "data": {"router_type": "vector_similarity"},
                }
            ],
            Request({"mode": "gate"}, conversation_id="developer-session"),
        ):
            items.append(item)
        return items

    items = asyncio.run(invoke())

    assert app.agent is agent
    assert agent.calls == [
        (
            {
                "router_type": "vector_similarity",
                "mode": "gate",
                "query": "生成 IntentAgent",
            },
            "developer-session",
        )
    ]
    assert items == [
        (
            {
                "type": "data",
                "content": {"status": "SUCCESS", "source": "same-instance"},
            },
            True,
        )
    ]


def test_runtime_registration_error_is_safe() -> None:

    class BrokenApp:
        def __init__(self, **metadata):
            raise RuntimeError("api_key=do-not-leak")

    with pytest.raises(RuntimeBindingError) as captured:
        create_runtime_app(StubDeveloperAgent(), agent_app_cls=BrokenApp)

    assert captured.value.stage == "runtime_registration"
    assert captured.value.reason == "RuntimeError"
    assert "api_key" not in str(captured.value)


def test_runtime_rejects_non_agent_objects() -> None:
    with pytest.raises(TypeError, match="async invoke"):
        create_runtime_app(object(), agent_app_cls=FakeAgentApp)
