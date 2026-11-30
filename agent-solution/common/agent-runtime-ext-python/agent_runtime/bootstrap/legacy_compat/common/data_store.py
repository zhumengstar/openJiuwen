# coding: utf-8

"""存量 `common.data_store` 的兼容外观。

**零逻辑**：只把存量的符号名指到我方实现。行为落在
`agent_runtime/ports/state_store.py` 与两个出站适配里——
外观里一旦写业务逻辑，它就成了第二实现，两处行为会漂移。
"""
from __future__ import annotations

from agent_runtime.ports.state_store import StateRecord as DataRecord
from agent_runtime.ports.state_store import StateStorePort as DataStore

__all__ = ["DataRecord", "DataStore"]
