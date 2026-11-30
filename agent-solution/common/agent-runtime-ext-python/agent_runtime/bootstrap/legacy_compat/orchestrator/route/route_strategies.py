# coding: utf-8
"""存量 `orchestrator.route.route_strategies` 的兼容外观。零逻辑。"""
from __future__ import annotations

from agent_runtime.application.legacy_routing.strategies import (
    LocalAgentSourceStrategy,
    RemoteAgentSourceStrategy,
    RequesterSourceStrategy,
    RouteStrategy,
)

__all__ = [
    "LocalAgentSourceStrategy",
    "RemoteAgentSourceStrategy",
    "RequesterSourceStrategy",
    "RouteStrategy",
]
