from __future__ import annotations

import pytest
from intent_agent import (
    IntentAgent,
    IntentErrorCode,
    IntentMode,
    IntentReason,
    IntentRequest,
    IntentResult,
    IntentRoute,
    ResponseStatus,
    RouterConfigurationError,
    StandardIntent,
)


@pytest.mark.asyncio
async def test_invokes_router_with_complete_contract(
    catalog,
    transfer_intent,
    registry_factory,
) -> None:
    from conftest import FakeRouter

    router = FakeRouter(
        IntentResult(
            route=IntentRoute.GATE,
            intents=(transfer_intent,),
            confidence=0.92,
        )
    )
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE_LOOP,
        router_config={"threshold": 0.8},
    )
    request = IntentRequest(
        query="转账",
        context=(),
        candidate_intents=(transfer_intent.intent_name,),
    )

    response = await agent.invoke(request)

    assert response.status is ResponseStatus.SUCCESS
    assert response.result and response.result.route is IntentRoute.GATE
    assert router.received == (
        request,
        IntentMode.GATE_LOOP,
        {"threshold": 0.8},
        catalog,
    )


@pytest.mark.asyncio
async def test_normal_no_match_is_success(catalog, registry_factory) -> None:
    from conftest import FakeRouter

    router = FakeRouter(
        IntentResult(
            route=IntentRoute.NO_MATCH,
            reason=IntentReason.NO_VALID_CANDIDATE,
        )
    )
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE,
    )

    response = await agent.invoke(IntentRequest(query="未知问题"))

    assert response.status is ResponseStatus.SUCCESS
    assert response.result and response.result.route is IntentRoute.NO_MATCH


@pytest.mark.asyncio
async def test_invalid_scope_maps_to_invalid_request(catalog, registry_factory) -> None:
    from conftest import FakeRouter

    router = FakeRouter(object())
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE,
    )

    response = await agent.invoke(IntentRequest(query="x", candidate_intents=("不存在",)))

    assert response.error and response.error.code is IntentErrorCode.INVALID_REQUEST
    assert router.received is None


@pytest.mark.asyncio
async def test_missing_router_maps_to_invalid_config(catalog) -> None:
    from intent_agent import RouterRegistry

    agent = IntentAgent(
        catalog=catalog,
        registry=RouterRegistry(),
        router_type="missing",
        mode=IntentMode.GATE,
    )

    response = await agent.invoke(IntentRequest(query="x"))

    assert response.error and response.error.code is IntentErrorCode.INVALID_CONFIG


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("error", "expected"),
    [
        (RouterConfigurationError("invalid Router config"), IntentErrorCode.INVALID_CONFIG),
        (RuntimeError("secret detail"), IntentErrorCode.ROUTER_EXECUTION_FAILED),
    ],
)
async def test_router_failures_map_to_stable_errors(
    catalog,
    registry_factory,
    error,
    expected,
) -> None:
    from conftest import FakeRouter

    router = FakeRouter(object(), error=error)
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE,
    )

    response = await agent.invoke(IntentRequest(query="x"))

    assert response.error and response.error.code is expected
    assert "secret detail" not in response.error.message


@pytest.mark.asyncio
async def test_timeout_maps_to_retryable_error(catalog, registry_factory) -> None:
    from conftest import FakeRouter

    router = FakeRouter(object(), delay_seconds=0.05)
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE,
        timeout_seconds=0.001,
    )

    response = await agent.invoke(IntentRequest(query="x"))

    assert response.error
    assert response.error.code is IntentErrorCode.ROUTER_TIMEOUT
    assert response.error.retryable is True


@pytest.mark.asyncio
async def test_invalid_router_response_maps_to_contract_error(
    catalog,
    registry_factory,
) -> None:
    from conftest import FakeRouter

    router = FakeRouter({"not": "an IntentResult"})
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE,
    )

    response = await agent.invoke(IntentRequest(query="x"))

    assert response.error
    assert response.error.code is IntentErrorCode.INVALID_ROUTER_RESPONSE


@pytest.mark.asyncio
async def test_excluded_intent_from_router_is_invalid(
    catalog,
    transfer_intent: StandardIntent,
    registry_factory,
) -> None:
    from conftest import FakeRouter

    router = FakeRouter(IntentResult(route=IntentRoute.GATE, intents=(transfer_intent,)))
    agent = IntentAgent(
        catalog=catalog,
        registry=registry_factory(router),
        router_type="fake",
        mode=IntentMode.GATE,
    )

    response = await agent.invoke(
        IntentRequest(
            query="x",
            excluded_intents=(transfer_intent.intent_name,),
        )
    )

    assert response.error
    assert response.error.code is IntentErrorCode.INVALID_ROUTER_RESPONSE
