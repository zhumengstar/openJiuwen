# coding: utf-8

"""存量 `common.data_store_factory` 的兼容外观。

## 为什么这里不是纯别名再导出

存量的 `build_runtime_state_store_and_db_handler` 在**自己的模块内**调
`_build_db_handler(settings)`，于是把该模块的这个属性换掉就能换掉处理器——
存量的调用方（含权威用例）用的正是这条路。

若本外观只把我方的装配函数别名再导出，替换本模块的 `_build_db_handler`
打不中装配函数内部的调用，**存量下可替换的那个点在我方就消失了**：
替换看起来成功、实际不生效，于是真去连了库。

所以本模块自己做一层转发，把本模块的 `_build_db_handler` 显式传进装配层。
装配层为此开了 `db_handler_factory` 参数，理由记在那一侧。
"""
from __future__ import annotations

from typing import Any

from agent_runtime.adapters.outbound.state_db.store import DEFAULT_TABLE
from agent_runtime.bootstrap.state_store_wiring import DEFAULT_KEY_PREFIX
from agent_runtime.bootstrap.state_store_wiring import build_db_handler as _build_db_handler
from agent_runtime.bootstrap.state_store_wiring import build_state_store as _build_state_store
from agent_runtime.bootstrap.state_store_wiring import runtime_kv_table_def as _runtime_kv_table_def


async def build_runtime_state_store_and_db_handler(
    *,
    settings: Any,
    cache_store: Any,
    table_name: str = DEFAULT_TABLE,
    key_prefix: str = DEFAULT_KEY_PREFIX,
) -> tuple[Any, Any]:
    """转发到装配层，并把**本模块的** `_build_db_handler` 交给它。

    这一行 `db_handler_factory=_build_db_handler` 是本外观存在的全部理由：
    它在调用时才读本模块的属性，因而替换该属性能生效。
    """
    return await _build_state_store(
        settings=settings,
        cache_store=cache_store,
        table_name=table_name,
        key_prefix=key_prefix,
        db_handler_factory=_build_db_handler,
    )


__all__ = [
    "_build_db_handler",
    "_runtime_kv_table_def",
    "build_runtime_state_store_and_db_handler",
]
