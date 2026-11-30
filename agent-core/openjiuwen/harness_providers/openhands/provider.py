# coding: utf-8
# Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.

"""Provider factory for the OpenHands Software Agent SDK external adapter."""

from __future__ import annotations

from openjiuwen.harness_protocol import HarnessCard, JsonObject, ModelChoice
from openjiuwen.harness_providers.openhands.config import OpenHandsHarnessConfig
from openjiuwen.harness_providers.openhands.harness import OpenHandsHarness


class OpenHandsHarnessProvider:
    """Validate provider configuration and create an unstarted OpenHands harness."""

    @property
    def card(self) -> HarnessCard:
        return OpenHandsHarness.card

    @staticmethod
    def create(config: JsonObject) -> OpenHandsHarness:
        return OpenHandsHarness(OpenHandsHarnessConfig.from_mapping(config))

    @staticmethod
    def model_config(choice: ModelChoice, *, fallback: ModelChoice | None = None) -> JsonObject:
        """Map a host ``ModelChoice`` onto OpenHands ``LLM`` config keys."""
        if fallback is not None:
            raise ValueError("OpenHands has no authentication fallback")
        endpoint = choice.endpoint
        values: JsonObject = {
            "model": choice.model,
            "reasoning_effort": choice.effort,
            "base_url": endpoint.api_base if endpoint is not None else None,
            "api_key": endpoint.api_key if endpoint is not None else None,
        }
        return {key: val for key, val in values.items() if val is not None}


__all__ = ["OpenHandsHarnessProvider"]
