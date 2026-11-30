# coding: utf-8
"""存量 `channels.registry` 的兼容外观。零逻辑。"""
from __future__ import annotations

from agent_runtime.application.legacy_routing.channel_registry import (
    AdapterRegistry,
    RouteSpec,
)

__all__ = ["AdapterRegistry", "RouteSpec"]
