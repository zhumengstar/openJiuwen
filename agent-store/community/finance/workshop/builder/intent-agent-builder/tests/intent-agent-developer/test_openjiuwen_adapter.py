from __future__ import annotations

import pytest
from intent_agent import (
    IntentAgent,
    IntentErrorCode,
    IntentMode,
    IntentReason,
    IntentResult,
    IntentRoute,
    OpenJiuwenIntentAgentAdapter,
)


@pytest.mark.asyncio
async def test_adapter_converts_mapping_and_serializes_response(
    catalog,
    registry_factory,
) -> None:
    from conftest import FakeRouter

    core = IntentAgent(
        catalog=catalog,
        registry=registry_factory(
            FakeRouter(
                IntentResult(
                    route=IntentRoute.NO_MATCH,
                    reason=IntentReason.NO_VALID_CANDIDATE,
                )
            )
        ),
        router_type="fake",
        mode=IntentMode.GATE_LOOP,
    )
    adapter = OpenJiuwenIntentAgentAdapter(core)

    response = await adapter.invoke({"query": "查询", "context": []})

    assert response == {
        "status": "SUCCESS",
        "result": {
            "route": "NO_MATCH",
            "intents": [],
            "confidence": None,
            "reason": "NO_VALID_CANDIDATE",
        },
        "error": None,
    }


@pytest.mark.asyncio
async def test_adapter_rejects_unknown_or_invalid_fields(
    catalog,
    registry_factory,
) -> None:
    from conftest import FakeRouter

    core = IntentAgent(
        catalog=catalog,
        registry=registry_factory(FakeRouter(object())),
        router_type="fake",
        mode=IntentMode.GATE,
    )
    adapter = OpenJiuwenIntentAgentAdapter(core)

    response = await adapter({"query": "", "token": "do-not-accept"})

    assert response["status"] == "ERROR"
    assert response["result"] is None
    assert response["error"]["code"] == IntentErrorCode.INVALID_REQUEST.value
