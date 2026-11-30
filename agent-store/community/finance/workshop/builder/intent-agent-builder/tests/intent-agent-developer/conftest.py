from __future__ import annotations

import asyncio
from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any

import pytest
from intent_agent import (
    IntentCatalog,
    IntentMode,
    IntentRequest,
    IntentResult,
    RouterRegistry,
    StandardIntent,
)


@pytest.fixture
def transfer_intent() -> StandardIntent:
    return StandardIntent(
        intent_name="资金业务.转账.境内转账",
        intent_description="用户希望向境内账户转账",
    )


@pytest.fixture
def balance_intent() -> StandardIntent:
    return StandardIntent(
        intent_name="账户业务.余额查询",
        intent_description="用户希望查询账户余额",
    )


@pytest.fixture
def catalog(
    transfer_intent: StandardIntent,
    balance_intent: StandardIntent,
) -> IntentCatalog:
    return IntentCatalog(
        {
            transfer_intent.intent_name: transfer_intent,
            balance_intent.intent_name: balance_intent,
        }
    )


@dataclass
class FakeRouter:
    result: object
    error: Exception | None = None
    delay_seconds: float = 0.0
    received: (
        tuple[
            IntentRequest,
            IntentMode,
            Mapping[str, Any],
            IntentCatalog,
        ]
        | None
    ) = None

    async def route(
        self,
        request: IntentRequest,
        mode: IntentMode,
        config: Mapping[str, Any],
        catalog: IntentCatalog,
    ) -> IntentResult:
        self.received = (request, mode, config, catalog)
        if self.delay_seconds:
            await asyncio.sleep(self.delay_seconds)
        if self.error:
            raise self.error
        return self.result  # type: ignore[return-value]


@pytest.fixture
def registry_factory():
    def factory(router: FakeRouter, router_type: str = "fake") -> RouterRegistry:
        registry = RouterRegistry()
        registry.register(router_type, router)
        return registry

    return factory
