"""
quant-factor-mining — 量化因子挖掘 OpenJiuwen Agent。

公开接口：
  from quant_factor_mining import initialize, agent_stream
"""

from __future__ import annotations

from .agent import agent_stream
from .agent import initialize_quant_factor_agent as initialize

__all__ = ["initialize", "agent_stream"]
