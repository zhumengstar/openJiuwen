# coding: utf-8

"""存量 `common.kv_adapter` 的兼容外观。零逻辑，见同包 `data_store`。"""
from __future__ import annotations

from agent_runtime.application.kv_namespace import KvNamespace as KvAdapter

__all__ = ["KvAdapter"]
