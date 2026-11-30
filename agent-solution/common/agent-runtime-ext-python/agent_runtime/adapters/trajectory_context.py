# coding: utf-8

"""轨迹载体（ContextVar）——入口与执行链路之间传递 trace 上下文。

## 为什么是它而不是线程局部

Python 侧请求全链路（FastAPI 请求协程 → orchestrator → handler → 框架 loop）
在**同一事件循环的协程链**上，`contextvars.ContextVar` 天然随协程传播——
入口中间件写入的上下文，执行链路任意深处都能直接读到。这正是 Python 版
不需要 Java 侧 HttpContextBridge（跨线程载体）的原因。

## 落位为什么在 adapters 根

写入方是入站件（`inbound/trajectory/middleware.py`），读取方有出站件
（`outbound/trajectory/egress.py`）——放在任何一侧都造成同层横向依赖，
与 `adapters/shadow.py`、`adapters/call_context.py` 的落位理由同一条。
"""
from __future__ import annotations

import contextvars
from typing import Any, Optional

#: 当前请求的 trace 载体（由 TraceRootMiddleware 写入，rail/出站装饰读取）。
_current: "contextvars.ContextVar[Optional[TraceCarrier]]" = contextvars.ContextVar(
    "trajectory_carrier", default=None
)


class TraceCarrier:
    """一次请求的 trace 上下文条目。

    批一字段：入口根 span 的 OTel context（供 chain 根挂接）与会话标识。
    批二字段：归一后的 trace_id、降级标记、租户标识。
    批二扩展位：run_id、入口通道、parent_run_id（预留，不写）。
    """

    __slots__ = ("otel_context", "conversation_id", "trace_id", "degraded", "tenant_id",
                 "parent_run_id", "round_seq")

    def __init__(
        self,
        *,
        otel_context: Any = None,
        conversation_id: str = "",
        trace_id: str = "",
        degraded: bool = False,
        tenant_id: str = "",
        parent_run_id: str = "",
    ) -> None:
        self.otel_context = otel_context
        self.conversation_id = conversation_id
        self.trace_id = trace_id
        self.degraded = degraded
        self.tenant_id = tenant_id
        #: X9：上游经报文 metadata 传入的父 run_id（下游 run 节点按它挂父；
        #: 本侧产生的请求恒空串）。
        self.parent_run_id = parent_run_id
        #: 轮次摆渡格（不进归一词表、不参与任何传播）：A2A 入口的开轮点跑在
        #: 事件**消费**协程，chain span 起跑在**执行** task——两边是 ContextVar
        #: 各自独立副本，纯 ContextVar 的轮次过不去；本载体对象在 task 分裂
        #: 之前由中间件建成，两边持有同一实例，轮次经它摆渡（黑盒 E2E 抓到
        #: A2A 路径 `cascade.turn_index` 恒缺，REST 单协程链则正常）。
        self.round_seq = 0


def set_carrier(carrier: Optional[TraceCarrier]) -> "contextvars.Token":
    """写入载体；返回 token 供调用方复位（与 try/finally 配对）。"""
    return _current.set(carrier)


def get_carrier() -> Optional[TraceCarrier]:
    """读载体；未写入时返回 None。"""
    return _current.get()


def reset_carrier(token: "contextvars.Token") -> None:
    """复位到写入前的状态。"""
    _current.reset(token)


#: 当前执行流的开轮轮次（run_id 的 `#{roundSeq}` 段）——`cascade.turn_index` 的
#: 数据源（version-scope 注3）。由执行树采集的开轮点写入（runtree._open_round），
#: 由 TurnIndexSpanProcessor 在 chain span 启动时读出。
#:
#: **单 ContextVar 不够**（黑盒 E2E 实证）：A2A 入口开轮点与 chain span 分处
#: 消费/执行两个 task，ContextVar 副本互不可见；故写入时同步进载体的
#: `round_seq` 摆渡格（载体对象跨 task 共享），读出侧先 ContextVar 后载体。
_current_round: "contextvars.ContextVar[int]" = contextvars.ContextVar(
    "trajectory_current_round", default=0
)


def set_current_round(round_seq: int) -> None:
    """写入当前执行流的轮次序号（执行树开轮点调用）。

    同步写载体摆渡格——执行 task 内的 chain span 启动点读的是它自己那份
    ContextVar 副本（恒 0），只有载体对象是两个 task 共享的。
    """
    _current_round.set(round_seq)
    carrier = _current.get()
    if carrier is not None:
        carrier.round_seq = round_seq


def get_current_round() -> int:
    """读当前轮次序号；未开轮（或批二未启用）返回 0。"""
    value = _current_round.get()
    if value:
        return value
    carrier = _current.get()
    return carrier.round_seq if carrier is not None else 0
