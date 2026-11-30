# coding: utf-8
"""存量 `channels.base` 的兼容外观。零逻辑。"""
from __future__ import annotations

from agent_runtime.adapters.inbound.rest.channel import RestChannel as Channel
from agent_runtime.adapters.inbound.rest.parsed import ParsedRestRequest as ParsedRequest

__all__ = ["Channel", "ParsedRequest"]
