"""Thin openJiuwen-facing adapter that keeps SDK types outside domain contracts."""

from __future__ import annotations

from collections.abc import Mapping
from importlib.util import find_spec
from typing import Any

from .contracts import IntentAgentResponse, IntentErrorCode, IntentRequest
from .core import IntentAgent


class OpenJiuwenIntentAgentAdapter:
    """Deterministic callable suitable for an openJiuwen tool/workflow boundary."""

    def __init__(self, core: IntentAgent) -> None:
        self._core = core

    @property
    def runner_available(self) -> bool:
        return find_spec("openjiuwen") is not None

    async def invoke(self, payload: Mapping[str, Any]) -> dict[str, object]:
        try:
            request = IntentRequest.from_mapping(payload)
        except (TypeError, ValueError) as exc:
            response = IntentAgentResponse.failure(
                IntentErrorCode.INVALID_REQUEST,
                str(exc),
                retryable=False,
            )
            return response.to_dict()
        return (await self._core.invoke(request)).to_dict()

    async def __call__(self, payload: Mapping[str, Any]) -> dict[str, object]:
        return await self.invoke(payload)
