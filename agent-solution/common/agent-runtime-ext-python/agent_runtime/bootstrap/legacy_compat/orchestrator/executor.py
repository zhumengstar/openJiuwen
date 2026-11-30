# coding: utf-8
"""存量 `orchestrator.executor` 的兼容外观。零逻辑。

存量的执行器职责很宽；权威白盒用例只驱动其中的取消传播那一面，
故此处只把该面接出来。**不把整个执行器搬过来**——
没有消费方的方法搬过来就是死代码，而死代码会让人以为那一面也被验过。
"""
from __future__ import annotations

from agent_runtime.adapters.inbound.a2a.cancel_propagation import (
    CancelPropagation as Executor,
)

__all__ = ["Executor"]
