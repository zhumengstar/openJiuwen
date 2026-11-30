# coding: utf-8
"""存量 `orchestrator.route.normalized_event` 的兼容外观。零逻辑。"""
from __future__ import annotations

from agent_runtime.application.legacy_routing.events import (
    NormalizedEvent,
    RouteContext,
    RouteTarget,
)

__all__ = ["NormalizedEvent", "RouteContext", "RouteTarget"]
