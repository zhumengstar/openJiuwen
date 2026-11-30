"""Router-agnostic IntentAgent invocation pipeline."""

from __future__ import annotations

import asyncio

from .catalog import IntentCatalog, RequestScopeError
from .contracts import (
    IntentAgentResponse,
    IntentErrorCode,
    IntentMode,
    IntentRequest,
    RouterConfig,
)
from .router import (
    InvalidRouterResponse,
    RouterConfigurationError,
    RouterRegistry,
    RouterRegistryError,
    validate_router_result,
)


class IntentAgent:
    """Validate, route, validate again, and return one stable response shape."""

    def __init__(
        self,
        *,
        catalog: IntentCatalog,
        registry: RouterRegistry,
        router_type: str,
        mode: IntentMode,
        router_config: RouterConfig | None = None,
        timeout_seconds: float = 30.0,
    ) -> None:
        if timeout_seconds <= 0:
            raise ValueError("timeout_seconds must be greater than zero")
        self._catalog = catalog
        self._registry = registry
        self._router_type = router_type
        self._mode = mode
        self._router_config = dict(router_config or {})
        self._timeout_seconds = timeout_seconds

    async def invoke(self, request: IntentRequest) -> IntentAgentResponse:
        if not isinstance(request, IntentRequest):
            return IntentAgentResponse.failure(
                IntentErrorCode.INVALID_REQUEST,
                "Request does not match the IntentRequest contract",
                retryable=False,
            )
        try:
            allowed = self._catalog.resolve_scope(request)
        except RequestScopeError as exc:
            return IntentAgentResponse.failure(
                IntentErrorCode.INVALID_REQUEST,
                str(exc),
                retryable=False,
            )
        try:
            router = self._registry.get(self._router_type)
        except RouterRegistryError as exc:
            return IntentAgentResponse.failure(
                IntentErrorCode.INVALID_CONFIG,
                str(exc),
                retryable=False,
            )

        try:
            result = await asyncio.wait_for(
                router.route(
                    request=request,
                    mode=self._mode,
                    config=self._router_config,
                    catalog=self._catalog,
                ),
                timeout=self._timeout_seconds,
            )
        except RouterConfigurationError as exc:
            return IntentAgentResponse.failure(
                IntentErrorCode.INVALID_CONFIG,
                str(exc),
                retryable=False,
            )
        except TimeoutError:
            return IntentAgentResponse.failure(
                IntentErrorCode.ROUTER_TIMEOUT,
                "Router execution timed out",
                retryable=True,
            )
        except Exception:  # noqa: BLE001 - router boundary maps unknown failures
            return IntentAgentResponse.failure(
                IntentErrorCode.ROUTER_EXECUTION_FAILED,
                "Router execution failed",
                retryable=False,
            )

        try:
            validated = validate_router_result(
                result,
                catalog=self._catalog,
                allowed_intents=allowed,
            )
        except InvalidRouterResponse as exc:
            return IntentAgentResponse.failure(
                IntentErrorCode.INVALID_ROUTER_RESPONSE,
                str(exc),
                retryable=False,
            )
        return IntentAgentResponse.success(validated)
