# coding: utf-8

"""给本 runtime 的日志统一打上关联字段（`CL-d8f7165a3839`）。

## 这一件解决什么

权威 `CL-d8f7165a3839` 逐字：「执行窗口内日志、trajectory 和上下文派生字段
**必须能关联 context、task、agent**。」

各标识的**来源层次不同**，这决定了它们该怎么落：

| 标识 | 何时确定 | 该怎么落 |
|---|---|---|
| `task` | 每次调用 | 入站适配件受理时绑定（`adapters/log_call_identity.py`） |
| `context` | 每次会话 | 同上 |
| `trace` | **每轮请求，由调用方传入** | 同上。存量的日志上下文绑的就是这一项加另外两项
（`.legacy-oracle/applications/a2a_service/common/logger.py` 的 `bind_context`） |
| `agent` | **装配期，此后不变** | 本模块，装配时设一次 |

**四个都统一注入，调用点一个字都不改**：逐处手写必然会漏（记了 task 却没记 context），
漏了也没有任何提醒；统一注入让新写的日志天然带上这四个字段。

## 为什么绑定不在本模块

绑定由入站适配件调用。放这里的话适配层就要依赖装配层——**反向依赖、会成环**，
`arch` 门禁的 DEP-DIRECTION 正是抓这个。

## 为什么是记录工厂而不是适配器

`logging.LoggerAdapter` 要求每个调用点换用适配器实例，那等于把改动摊回各个调用点。
注入点是记录工厂（不用过滤器的理由见 `install_agent_identity`），对**已有的每一条日志记录**
生效，调用点一个字都不用改。

## 它不做的事

**不改消息文本**：注入的是记录对象上的字段，由格式串决定要不要打印。

**不兜底成空串以外的值**：拿不到标识时留空，不猜、不填「unknown」——
后者会让「没绑定」和「标识就叫 unknown」在读数上无法分辨。沿革见台账 NAR-0608。
"""
from __future__ import annotations

import logging
from typing import Any

from agent_runtime.adapters.log_call_identity import (
    bind_agent_identity,
    current_agent_identity,
    current_call_identity,
    current_trace_identity,
)


def install_agent_identity(agent_id: str, logger: logging.Logger | None = None) -> None:
    """让本包发出的每一条日志都带上四个关联字段。

    ## 落点是记录工厂，不是 logger 也不是 handler

    - **logger filter 不沿层级传播**：装在 `agent_runtime` 上时，
      `agent_runtime.adapters.x` 发的记录根本不经过它，而生产代码用的
      全是 `getLogger(__name__)`。
    - **handler filter 只覆盖已挂上的那些**：装配时遍历一遍 handler，
      之后宿主再挂的、或判据临时挂的，都拿不到字段。

    `logging.setLogRecordFactory` 作用在**记录被创建的那一刻**，
    与它从哪个 logger 发出、经过哪些 handler 全都无关——这是唯一
    「本包每一条日志」都覆盖得到的落点。

    ## 只给本包的记录加字段

    工厂是进程全局的，宿主与第三方库的日志也会经过它。
    故按记录的 logger 名判：不是 `agent_runtime` 开头的原样放行，
    **不给它们加任何字段**——那是越界，宿主可能同时跑着别的组件。

    ## 重复装配幂等

    装配函数会被调用多次（多份应用、判据夹具）。链式包装 N 层不会报错，
    只是每条记录多绕 N 次。按标记去重，只保留一层。沿革见台账 NAR-0609。
    """
    identity = str(agent_id or "")
    # 身份绑进调用上下文，不放在任何进程级位置：模块级全局变量与记录工厂对象上的属性
    # 都只有一份（工厂是 `logging` 的进程级单例），后装配者会覆盖先装的。
    #
    # 详设 `Feat-Func-000b` 的 V3 验收项要求同进程的多套 runtime 各自独立，
    # 日志身份也在这个约束内：两套的日志都标着后装那套的身份时，运维分不清来源。
    # 沿革见台账 NAR-0610。
    bind_agent_identity(identity)

    existing = logging.getLogRecordFactory()
    if getattr(existing, "_agent_runtime_correlation", False):
        # 工厂只装一层：它不再持有身份，重复装配无事可做。
        return

    def _factory(*args: Any, **kwargs: Any) -> logging.LogRecord:
        record = existing(*args, **kwargs)
        if str(record.name).startswith(_PACKAGE):
            if not hasattr(record, "agent_id"):
                record.agent_id = current_agent_identity()
            task_id, context_id = current_call_identity()
            if not hasattr(record, "task_id"):
                record.task_id = task_id
            if not hasattr(record, "context_id"):
                record.context_id = context_id
            if not hasattr(record, "trace_id"):
                record.trace_id = current_trace_identity()
        return record

    # 标记位打在本函数自己身上（用于识别工厂是否已装过），不是访问他人的受保护成员。
    _factory._agent_runtime_correlation = True  # type: ignore[attr-defined]  # pylint: disable=protected-access
    logging.setLogRecordFactory(_factory)


#: 只给这个包的日志加字段——工厂是进程全局的，其余记录原样放行。
_PACKAGE = "agent_runtime"
