import pytest

from EDPAgent import agent as agent_mod
from EDPAgent.events import (
    SubAgentDispatchRequest,
    SubAgentSpec,
)


@pytest.mark.asyncio
async def test_agent_stream_public_contract_yields_dict_events(monkeypatch):
    async def fake_event_stream(**kwargs):  # noqa: ARG001
        yield SubAgentDispatchRequest(
            specs=[
                SubAgentSpec(
                    entity_id="entity-1",
                    entity_name="Entity One",
                    query="inspect entity",
                    url="https://agent.example/a2a/",
                )
            ]
        )

    monkeypatch.setattr(agent_mod, "agent_event_stream", fake_event_stream)

    events = [
        event
        async for event in agent_mod.agent_stream(query="q", conv_id="conv-1")
    ]

    assert events == [
        {
            "type": "sub_agent_dispatch",
            "data": {
                "specs": [
                    {
                        "entity_id": "entity-1",
                        "entity_name": "Entity One",
                        "query": "inspect entity",
                        "url": "https://agent.example/a2a/",
                    }
                ]
            },
        },
    ]
