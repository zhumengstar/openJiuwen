"""
bond-assistant — 债券报价 OpenJiuwen Agent（对齐 EDPAgent 公开接口）。

公开接口：
  from bond_assistant import initialize, agent_stream
"""

from __future__ import annotations

from .agent import agent_stream
from .agent import initialize_bond_agent as initialize

__all__ = ["initialize", "agent_stream"]
