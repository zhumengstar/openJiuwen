# coding: utf-8

"""一次批次执行的随流上下文。

批次执行器写入父任务标识与本地智能体标识，成员调用件据这两项建投射轨（FEAT-027）；两件同层，
互相导入会形成横向依赖，故下沉到这里。用上下文变量而非实例字段：实例字段会被同进程并发的批次
覆盖，成员随即被登记进别人的影子任务。上下文变量的默认对象在执行流之间共享，故
`current_batch_context()` 每次返回新的字典。沿革见台账 NAR-0297。
"""
from __future__ import annotations

import contextvars
from typing import Any, Optional

_BATCH_CONTEXT: contextvars.ContextVar[Optional[dict]] = contextvars.ContextVar(
    "remote_batch_context", default=None
)


def current_batch_context() -> dict[str, Any]:
    """取当前执行流的批次上下文；不在批次执行期内时返回空字典。

    **返回副本**：调用方拿到的是可以随便改的一份，改它不会漏给别的执行流。
    """
    return dict(_BATCH_CONTEXT.get() or {})


def set_batch_context(value: dict[str, Any] | None) -> contextvars.Token:
    """置入批次上下文，返回复位令牌。

    **令牌必须被 `reset` 掉**：不复位时本批次的值会留在调用方的上下文里，
    它之后的任何读取都会看到一个已经结束的批次。
    """
    return _BATCH_CONTEXT.set(dict(value or {}))


def reset_batch_context(token: contextvars.Token) -> None:
    return _BATCH_CONTEXT.reset(token)
