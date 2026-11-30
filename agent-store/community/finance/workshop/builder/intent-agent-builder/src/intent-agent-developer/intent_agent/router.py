"""Router SPI, registry, and validation at the Core boundary."""

from __future__ import annotations

from typing import Protocol, runtime_checkable

from .catalog import IntentCatalog
from .contracts import IntentMode, IntentRequest, IntentResult, RouterConfig


class RouterRegistryError(ValueError):
    """Router registration or lookup is invalid."""


class RouterConfigurationError(ValueError):
    """A Router reports that its supplied configuration is invalid."""


class InvalidRouterResponse(ValueError):
    """A Router returned an IntentResult outside the public contract."""


@runtime_checkable
class IntentRouter(Protocol):
    async def route(
        self,
        request: IntentRequest,
        mode: IntentMode,
        config: RouterConfig,
        catalog: IntentCatalog,
    ) -> IntentResult:
        """Return a final business result or raise a technical exception."""


class RouterRegistry:
    def __init__(self) -> None:
        self._routers: dict[str, IntentRouter] = {}

    def register(self, router_type: str, router: IntentRouter) -> None:
        if not isinstance(router_type, str) or not router_type.strip():
            raise RouterRegistryError("router_type must be a non-empty string")
        if not isinstance(router, IntentRouter):
            raise RouterRegistryError("router must implement the IntentRouter protocol")
        if router_type in self._routers:
            raise RouterRegistryError(f"router_type already registered: {router_type}")
        self._routers[router_type] = router

    def get(self, router_type: str) -> IntentRouter:
        try:
            return self._routers[router_type]
        except KeyError as exc:
            raise RouterRegistryError(f"router_type is not registered: {router_type}") from exc

    @property
    def registered_types(self) -> tuple[str, ...]:
        return tuple(self._routers)


def validate_router_result(
    result: object,
    *,
    catalog: IntentCatalog,
    allowed_intents: frozenset[str],
) -> IntentResult:
    if not isinstance(result, IntentResult):
        raise InvalidRouterResponse("Router must return IntentResult")
    for intent in result.intents:
        if intent.intent_name not in catalog:
            raise InvalidRouterResponse(f"Router returned unknown intent_name: {intent.intent_name}")
        if intent.intent_name not in allowed_intents:
            raise InvalidRouterResponse(f"Router returned an Intent outside the request scope: {intent.intent_name}")
        if intent != catalog[intent.intent_name]:
            raise InvalidRouterResponse(f"Router returned catalog metadata mismatch: {intent.intent_name}")
    return result
