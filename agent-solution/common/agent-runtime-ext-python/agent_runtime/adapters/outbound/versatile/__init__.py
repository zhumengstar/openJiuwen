# coding: utf-8

"""Versatile 远端服务代理（FEAT-002 §5.1.4）。

把远端 REST/SSE 服务代理为一个 Agent。对上实现统一执行契约，与本地框架适配同形。
"""
from agent_runtime.adapters.outbound.versatile.config import ResultExtraction, VersatileConfig
from agent_runtime.adapters.outbound.versatile.handler import VersatileAgentHandler
from agent_runtime.adapters.outbound.versatile.stream_adapter import VersatileRemoteError

__all__ = ["VersatileConfig", "ResultExtraction", "VersatileAgentHandler", "VersatileRemoteError"]
