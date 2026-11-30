# coding: utf-8

"""存量 `common.cache_backed_data_store` 的兼容外观。零逻辑，见同包 `data_store`。"""
from __future__ import annotations

from agent_runtime.adapters.outbound.state_cached.store import (
    CachedStateStore as CacheBackedDataStore,
)

__all__ = ["CacheBackedDataStore"]
