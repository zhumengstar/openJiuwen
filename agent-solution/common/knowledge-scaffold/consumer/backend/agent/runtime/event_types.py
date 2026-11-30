# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Event-type vocabulary: the core set plus types declared by loaded plugins.

Core types are fixed here.  Plugin types exist only while the declaring
plugin is registered (``RuntimePlugin.event_types``); without the plugin they
are rejected by validation and dropped by the protocol bridge.
"""

from __future__ import annotations

from typing import Any, Optional

# Emitted by the executor when an authoritative tool ends the Run with a
# verified result; carries the tool's ``ToolOutcome.public_result``.
AUTHORITATIVE_RESULT_EVENT = "tool.result.authoritative"

# Protocol events tools may emit through ``emit_protocol_event``.
CORE_PROTOCOL_EVENT_TYPES = frozenset(
    {
        "tool.started",
        "tool.progress",
        "tool.finished",
        AUTHORITATIVE_RESULT_EVENT,
        "business.checkpoint",
        "subagent.started",
        "subagent.delta",
        "subagent.progress",
        "subagent.finished",
        "subagent_group.started",
        "subagent_group.finished",
        "interaction.requested",
    }
)

CORE_RUNTIME_EVENT_TYPES = CORE_PROTOCOL_EVENT_TYPES | frozenset(
    {
        "turn.started",
        "model.started",
        "token.delta",
        "reasoning.delta",
        "reasoning.summary",
        "iteration.completed",
        "turn.finished",
    }
)

CORE_PUBLIC_EVENT_TYPES = CORE_RUNTIME_EVENT_TYPES | frozenset({"run.started"})


def plugin_event_type(name: str) -> Optional[Any]:
    """Return the registered plugin ``EventTypeSpec`` for ``name``, if any."""

    from plugin_api.extensions import get_plugin_registry

    return get_plugin_registry().event_types.get(name)


def _require(name: Any, core_types: frozenset[str]) -> str:
    value = str(name or "")
    if value in core_types or plugin_event_type(value) is not None:
        return value
    raise ValueError("event type {!r} is not registered".format(value))


def require_runtime_event_type(name: Any) -> str:
    return _require(name, CORE_RUNTIME_EVENT_TYPES)


def require_public_event_type(name: Any) -> str:
    return _require(name, CORE_PUBLIC_EVENT_TYPES)


__all__ = [
    "AUTHORITATIVE_RESULT_EVENT",
    "CORE_PROTOCOL_EVENT_TYPES",
    "CORE_PUBLIC_EVENT_TYPES",
    "CORE_RUNTIME_EVENT_TYPES",
    "plugin_event_type",
    "require_public_event_type",
    "require_runtime_event_type",
]
