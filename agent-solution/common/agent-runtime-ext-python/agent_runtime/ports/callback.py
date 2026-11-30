# coding: utf-8

"""异步回调的回灌端口（洋葱内圈，零框架依赖）。

## 它是什么

回调**经过接收器的校验与幂等判重之后**的处置面。接收器负责鉴权、受信来源校验、
判重与本地关联四步；本端口只做最后一件事——把这个回调绑定到本地可恢复的状态上。

对齐上游同名接口：单方法、返回是否绑定成功
（`openJiuwen/agent-runtime-java` 的 `A2aPushNotificationCallbackHandler.onAccepted`，
其文档写明「处理接收器校验与幂等检查之后首次见到的回调」「返回是否绑定到了本地可恢复状态」）。

## 为什么立成独立端口，而不是挂在批次执行件上

上游把它立成独立接口，与批次执行无关——回灌的落点未必是批次（也可能是等待中的
单次调用、或别的可恢复状态）。**能力独立，端口就该独立。** 端口不声明它而由装配处靠
属性探测判断时，按端口写出来的批次执行件在回调这条路径上静默失能，而探测成功也不等于
能力可用。

## 返回值的含义

`True` 表示这个回调**确实绑定到了某个本地状态**；`False` 表示没有匹配的绑定。
上游据此让接收端点返回「绑定未找到」而非成功——调用方因此知道这次投递没有落点，
而不是以为已经处理。沿革见台账 NAR-0683。
"""
from __future__ import annotations

from typing import Any, Awaitable, Callable, Optional, Protocol, runtime_checkable


@runtime_checkable
class CallbackBackfiller(Protocol):
    """回调回灌面。实现方把回调绑定到本地可恢复状态。"""

    async def claim_callback(self, remote_task_id: str, payload: Any) -> bool:
        """认领一个已通过校验与判重的回调。

        参数 remote_task_id：回调关联的远端任务标识，由接收器从载荷定位后传入。
        参数 payload：回调载荷。**本层不解析其业务内容**——它是远端产出的结果表面，
            语义归产生它的那一方。

        返回：是否绑定到了本地可恢复状态。**没有匹配的绑定时返回假，不要返回真**——
        调用方据此如实告知投递方，而报真会让投递方停止重试，结果永久丢失。
        """
        ...


@runtime_checkable
class CallbackSink(Protocol):
    """回调进入内层的入口面（编排层实现）。

    这两项写进契约：探测成功不等于能力可用——编排层为「记录收到但未处理」保留了同名方法，
    按属性探测判必然成功，于是对外恒报已回灌。写进契约之后，「有没有这个能力」
    **由类型回答，不由探测回答**。沿革见台账 NAR-0684。
    """

    #: 回灌通道是否**真的可用**。装配期事实，由注入事实推导。
    #: 与下面那个方法分开：方法存在是形式，通道可用是实质——两者分叉时对外会撒谎。
    can_backfill_callback: bool

    async def accept_push_callback(self, task_id: str, payload: dict) -> bool:
        """把回调交进执行链路；返回**本次是否真的回灌了**。

        返回假表示没落到任何可恢复状态上——调用方据此如实告知投递方。
        """
        ...


__all__ = ["CallbackBackfiller", "CallbackSink"]


#: 父任务续跑入口：以父任务和批次标识去重、重入父任务（上游 `A2ATaskContinuation.submit`）。
#: **只调度、不等它跑完**：推送回调的接收端在等响应，续跑一轮要跑完本地智能体。
TaskContinuation = Callable[[str, str], Awaitable[None]]


@runtime_checkable
class ContinuationSource(Protocol):
    """推送回调把批次最后一个成员落定时，经宿主装配的续跑入口重入父任务（待修清单 N62）。

    照上游 `RemoteInvocationBatchCoordinator.recoverShadow`：回调结果应用之后影子为 `READY_TO_RESUME`
    即 `submitContinuation(batch.request)`，由构造期注入的续跑入口（`A2ATaskContinuation`）重入父 A2A Task，
    不等客户端再发一轮（权威 L2 `Feat-Func-004`：「READY_TO_RESUME 后由 A2ATaskContinuation 重入父 A2A Task」）。

    **续跑入口由宿主装配**：只有标准协议入口能在没有入站消息的情况下重入一个任务；不装配时回调照常认领、
    影子留着，等客户端再发一轮（以批次结果恢复，见 `RemoteBatchRunner.waiting_member` 的 `ReadyBatchResume`）。
    """

    def attach_continuation(self, continuation: Optional[TaskContinuation]) -> None:
        """挂上（或以 `None` 摘掉）续跑入口。"""
        ...
