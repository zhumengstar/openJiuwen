# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tool contracts available to plugins."""

from __future__ import annotations

from typing import Any

from agent.tools.base import (
    RESULT_POLICY_AUTHORITATIVE,
    RESULT_POLICY_PLAIN,
    ToolCaller,
    ToolContext,
    ToolOutcome,
    failure_terminal_outcome,
)


def emit_protocol_event(*args: Any, **kwargs: Any) -> Any:
    from agent.runtime.event_types import AUTHORITATIVE_RESULT_EVENT
    from agent.tools import events

    # Only the executor publishes verified results (from ToolOutcome.public_result).
    if kwargs.get("event_type") == AUTHORITATIVE_RESULT_EVENT:
        raise ValueError("{} is published by the runtime, not by plugins".format(AUTHORITATIVE_RESULT_EVENT))
    return events.emit_protocol_event(*args, **kwargs)


def current_ontology_preflight_tool_products_for_context(*args: Any, **kwargs: Any) -> Any:
    from agent.core.shared import tool_context

    return tool_context.current_ontology_preflight_tool_products_for_context(*args, **kwargs)


def build_unavailable_tool(*args: Any, **kwargs: Any) -> Any:
    """Card that ends the Run with a plugin-chosen, non-retryable code."""

    from agent.tools import unavailable_capability

    return unavailable_capability.build_unavailable_tool(*args, **kwargs)


__all__ = [
    "RESULT_POLICY_AUTHORITATIVE",
    "RESULT_POLICY_PLAIN",
    "ToolCaller",
    "ToolContext",
    "ToolOutcome",
    "build_unavailable_tool",
    "current_ontology_preflight_tool_products_for_context",
    "emit_protocol_event",
    "failure_terminal_outcome",
]
