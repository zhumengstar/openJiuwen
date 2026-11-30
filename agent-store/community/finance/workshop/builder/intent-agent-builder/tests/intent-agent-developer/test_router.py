from __future__ import annotations

import pytest
from intent_agent import (
    IntentAgentResponse,
    IntentErrorCode,
    IntentReason,
    IntentResult,
    IntentRoute,
    InvalidRouterResponse,
    ResponseStatus,
    RouterRegistry,
    RouterRegistryError,
    StandardIntent,
    validate_router_result,
)


def test_registry_rejects_duplicate_and_missing_router() -> None:

    class Router:
        async def route(self, request, mode, config, catalog):
            return IntentResult(
                route=IntentRoute.NO_MATCH,
                reason=IntentReason.NO_VALID_CANDIDATE,
            )

    registry = RouterRegistry()
    registry.register("one", Router())
    with pytest.raises(RouterRegistryError, match="already registered"):
        registry.register("one", Router())
    with pytest.raises(RouterRegistryError, match="not registered"):
        registry.get("missing")


def test_validates_catalog_identity_and_allowed_scope(
    catalog,
    transfer_intent: StandardIntent,
) -> None:
    result = IntentResult(
        route=IntentRoute.GATE,
        intents=(transfer_intent,),
        confidence=0.9,
    )
    assert (
        validate_router_result(
            result,
            catalog=catalog,
            allowed_intents=frozenset({transfer_intent.intent_name}),
        )
        is result
    )

    with pytest.raises(InvalidRouterResponse, match="outside the request scope"):
        validate_router_result(
            result,
            catalog=catalog,
            allowed_intents=frozenset({"账户业务.余额查询"}),
        )


def test_rejects_unknown_or_mutated_catalog_intent(catalog) -> None:
    unknown = StandardIntent("未知.意图", "未知")
    with pytest.raises(InvalidRouterResponse, match="unknown intent_name"):
        validate_router_result(
            IntentResult(route=IntentRoute.GATE, intents=(unknown,)),
            catalog=catalog,
            allowed_intents=frozenset({unknown.intent_name}),
        )

    mutated = StandardIntent("账户业务.余额查询", "被篡改")
    with pytest.raises(InvalidRouterResponse, match="metadata mismatch"):
        validate_router_result(
            IntentResult(route=IntentRoute.GATE, intents=(mutated,)),
            catalog=catalog,
            allowed_intents=frozenset({mutated.intent_name}),
        )


@pytest.mark.parametrize(
    "factory",
    [
        lambda intent: IntentResult(
            route=IntentRoute.GATE,
            intents=(intent,),
            reason=IntentReason.LOW_CONFIDENCE,
        ),
        lambda intent: IntentResult(route=IntentRoute.LOOP, intents=(intent,)),
        lambda intent: IntentResult(
            route=IntentRoute.NO_MATCH,
            intents=(intent,),
            reason=IntentReason.NO_VALID_CANDIDATE,
        ),
        lambda intent: IntentResult(
            route=IntentRoute.GATE,
            intents=(intent,),
            confidence=1.1,
        ),
    ],
)
def test_result_constructor_enforces_route_contract(factory, transfer_intent) -> None:
    with pytest.raises(ValueError):
        factory(transfer_intent)


def test_response_enforces_success_error_exclusivity(transfer_intent) -> None:
    result = IntentResult(route=IntentRoute.GATE, intents=(transfer_intent,))
    success = IntentAgentResponse.success(result)
    assert success.status is ResponseStatus.SUCCESS
    assert success.error is None

    failure = IntentAgentResponse.failure(
        IntentErrorCode.INVALID_REQUEST,
        "bad request",
        retryable=False,
    )
    assert failure.status is ResponseStatus.ERROR
    assert failure.result is None

    with pytest.raises(ValueError):
        IntentAgentResponse(status=ResponseStatus.SUCCESS, error=failure.error)
