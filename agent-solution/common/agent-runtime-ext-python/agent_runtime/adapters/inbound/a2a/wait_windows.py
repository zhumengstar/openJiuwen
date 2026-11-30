# coding: utf-8

"""阻塞等待的两个窗口（Feat-Func-001b §6.2）。

## 它解决什么

权威要求「阻塞等待不能无限挂起」：超过执行等待窗口**可以**返回当前任务快照，
超过消费等待窗口**必须**返回错误（`CL-aa8b9f91eb28`）。

协议库没有这个机制。它的事件消费者确实在**单次出队**上设了 0.5 秒超时
（`a2a-sdk 1.0.0 · server/events/event_consumer.py` 的 `EventConsumer._timeout`），
但那是为了让循环有机会检查生产者是否已抛异常——**超时后循环继续下一轮，无整体上限**
（同文 `consume_all` 的 `while True`）。长执行仍会把连接一直挂住。

## 两个窗口的语义不同，不可合并

| 窗口 | 计时对象 | 到时说明什么 | 处置 |
|---|---|---|---|
| 执行等待 | 从受理到智能体产出终态 | 智能体还在跑，但调用方不该继续等——**任务本身有效** | 返回当前快照 |
| 消费等待 | 从受理到事件流被消费完 | 事件已产出却消费不完（下游背压、消费方卡死）——**这是异常** | 返回错误 |

合成一个窗口就无法同时满足「可以给快照」与「必须报错」这两种不同强度的要求。

## 超时不取消执行

窗口到时只停止**等待**，不停止智能体——任务在服务端继续跑，调用方可用标准查询取回结果。
取消执行会把「等太久」升级成「白跑一场」，而权威给的处置是返回快照，
**快照的前提正是任务还活着**。

## 落位

**包在协议库的请求处理器之外**，不改其内部结构。§13 已登记「以继承方式耦合 SDK 内部结构」
是既知风险，本件不得加深该耦合——故用组合（持有原处理器、转发调用），不用继承。
"""
from __future__ import annotations

import asyncio
import logging
from typing import Any, AsyncIterator

_logger = logging.getLogger(__name__)

#: 执行等待窗口默认值（秒）。对齐上游远端调用超时的量级。
DEFAULT_EXECUTION_WAIT_S = 300.0

#: 消费等待窗口默认值（秒）。**须严格大于执行窗口**——否则消费永远先于执行超时，
#: 执行窗口形同虚设。
DEFAULT_CONSUME_WAIT_S = 600.0


def _consume_late_failure(task: "asyncio.Future") -> None:
    """消费窗口外完成的那个任务的异常，不让它变成无人认领的报错。

    窗口到时本调用已经返回快照，内层仍在后台跑。它若最终抛异常而无人取结果，
    解释器退出时打印「Task exception was never retrieved」——而那是这条执行链
    唯一的故障信号，散在退出日志里等于没有。此处取一次并记进日志。
    """
    if task.cancelled():
        return
    exc = task.exception()
    if exc is not None:
        _logger.warning("执行等待窗口之外的执行最终失败：%r", exc, exc_info=exc)


class WaitWindowExceeded(Exception):
    """消费等待窗口耗尽。**只由消费窗口抛出**——执行窗口到时给快照，不是异常路径。"""


class WaitWindowedRequestHandler:
    """给请求处理器加上两个等待窗口。

    **组合而非继承**：持有原处理器并转发，未覆写的方法经 `__getattr__` 直达。
    继承会把本件绑死在协议库的内部结构上，而那正是已登记的既知风险。

    参数 execution_wait_s：执行等待窗口；到时返回当前任务快照。
    参数 consume_wait_s：消费等待窗口；到时抛出，由协议库转为错误响应。
    """

    def __init__(
        self,
        inner: Any,
        *,
        execution_wait_s: float = DEFAULT_EXECUTION_WAIT_S,
        consume_wait_s: float = DEFAULT_CONSUME_WAIT_S,
    ) -> None:
        if consume_wait_s <= execution_wait_s:
            raise ValueError(
                f"消费等待窗口（{consume_wait_s}）须严格大于执行等待窗口（{execution_wait_s}）——"
                "否则消费永远先于执行超时，执行窗口形同虚设"
            )
        self._inner = inner
        self._execution_wait_s = execution_wait_s
        self._consume_wait_s = consume_wait_s

    def __getattr__(self, name: str) -> Any:
        """未覆写的方法直达内层——本件只管等待窗口，其余一概不插手。"""
        return getattr(self._inner, name)

    async def on_message_send(self, params: Any, context: Any = None) -> Any:
        """非流式发送：执行窗口到时返回当前快照，不报错。

        权威用的是「可以返回当前 Task 快照」——**任务还活着**，
        给快照比给错误更贴合调用方的处境：它拿到的是一个可继续查询的任务。

        **携带回调配置的调用在此转为立即返回**（§2.3.5 必须-6）。
        """
        _apply_async_accept_on_callback_config(params)
        # **不能用 `asyncio.wait_for`**——它超时即取消内层协程，而协议库的收尾
        # 会在那时**同步等待智能体跑完**，于是窗口毫无约束力：协议库
        # `default_request_handler.py` 的 `on_message_send` 置
        # `interrupted_or_non_blocking = False`；其 `except Exception:` **捕不到
        # `CancelledError`**（它派生自 `BaseException`），故智能体任务不会被取消；其 `finally`
        # 因而走 `else` 分支，同步 `await self._cleanup_producer(...)`，而 `_cleanup_producer`
        # 的第一句正是 `await producer_task`。加不加 `shield` 都要等生产者跑完才返回，
        # 「阻塞等待不能无限挂起」这条 MUST 不成立。
        #
        # 故**只等窗口、不取消**：内层任务继续在后台跑到完，本调用先返回当前快照。
        # 这正是权威 `CL-aa8b9f91eb28` 要的形态：「runtime **可以返回当前 Task 快照**」，
        # 快照意味着任务还活着、之后可继续查询；就地把它掐断会让 Task 悬在 `WORKING`
        # 而执行已死，比不设窗口更坏。沿革见台账 NAR-0075。
        pending = asyncio.ensure_future(self._inner.on_message_send(params, context))
        done, _ = await asyncio.wait({pending}, timeout=self._execution_wait_s)
        if pending in done:
            return pending.result()
        # **窗口到时不 cancel**，但异常必须有人消费——否则解释器退出时报
        # 「Task exception was never retrieved」，而那是唯一的故障信号。
        pending.add_done_callback(_consume_late_failure)
        task_id = _task_id_of(params)
        _logger.info(
            "执行等待窗口耗尽（%.0f 秒），返回当前任务快照（执行继续在后台推进）：task=%s",
            self._execution_wait_s, task_id,
        )
        snapshot = await self._snapshot(task_id, context, _context_id_of(params))
        if snapshot is not None:
            return snapshot
        # 取不到快照说明任务尚未落库——此时没有「当前状态」可给，
        # 只能按消费窗口那一档处置：报错而非静默返回空。
        raise WaitWindowExceeded(
            f"执行等待窗口耗尽且无任务快照可返回（task={task_id}）"
        )

    async def on_message_send_stream(
        self, params: Any, context: Any = None
    ) -> AsyncIterator[Any]:
        """流式发送：消费窗口到时抛出，由协议库转为错误。

        **计的是整条流的总时长**，不是单帧间隔——单帧间隔由协议库自己的出队超时管，
        而那一层没有总上限。

        ## 等待下一帧本身也要计时，否则对静默的流无效

        修前写作 `async for event in …: yield event; 检查耗时`——**检查点在收到帧之后**。
        内层若一帧都不再产出（远端卡死、下游连接挂起），执行流永远停在
        `async for` 的等待里，那行检查一次都到不了：**「总上限」这个承诺在最需要它的
        场景下恰好不成立**。

        权威 `Technical-AF/docs/develop/02-features/`CL-aa8b9f91eb28``
        是 MUST：「阻塞等待**不能无限挂起**……超过消费等待窗口时，runtime
        必须返回 JSON-RPC error」。静默挂起正是「无限挂起」。

        改法：把「等下一帧」也放进窗口内计时——每次取帧前算出剩余额度，
        用它作为这一次等待的上限。首帧与帧间静默因此都受同一个总窗口约束。

        ## 到时与否以计时器为准，不以内层抛什么为准

        到时的做法是取消那一次等待；而真实内层（协议库的订阅）**吞掉取消、改以正常结束收尾**。
        若只凭「收到 `TimeoutError`」判定到时，这条路上客户端看到的是流正常结束、
        没有任何错误帧——正是「必须返回 JSON-RPC error」要防的形态。故到时与否以
        `asyncio.timeout` 的 `expired()` 判定；错误码由协议库转成内部错误
        （详设 Feat-Func-001b 配置项表「消费等待窗口」行：错误码取 SDK 的内部错误）。
        """
        loop = asyncio.get_running_loop()
        started = loop.time()
        inner = self._inner.on_message_send_stream(params, context)
        iterator = inner.__aiter__()
        try:
            while True:
                remaining = self._consume_wait_s - (loop.time() - started)
                if remaining <= 0:
                    self._raise_consume_exhausted(params)
                deadline = asyncio.timeout(remaining)
                try:
                    async with deadline:
                        event = await iterator.__anext__()
                except StopAsyncIteration:
                    if deadline.expired():
                        # **到时的取消被内层吞掉、改报成正常结束**：协议库的
                        # `ActiveTask.subscribe` 把 `CancelledError` 当作收尾（`break`），
                        # 于是这次等待以 `StopAsyncIteration` 结束，超时这个事实不再以
                        # `TimeoutError` 出现。只看异常类型会把它当成流正常结束、静默关流，
                        # 调用方拿不到权威要求的错误。故以计时器自身是否到时为准。
                        self._raise_consume_exhausted(params)
                    return
                except TimeoutError:
                    # **静默超时与「产帧但总时长超限」走同一个出口**：
                    # 对调用方而言两者是同一件事——这条流不会再有结果了。
                    self._raise_consume_exhausted(params)
                yield event
        finally:
            # **显式关内层**：窗口到时会取消那次 `__anext__`，而生成器本身
            # 仍持有它的执行栈与下游连接。不关的话，超时之后那条流还在后台跑。
            close = getattr(inner, "aclose", None)
            if close is not None:
                await close()

    def _raise_consume_exhausted(self, params: Any) -> None:
        """消费窗口耗尽的统一出口。"""
        _logger.warning(
            "消费等待窗口耗尽（%.0f 秒），中止出流：task=%s",
            self._consume_wait_s, _task_id_of(params),
        )
        raise WaitWindowExceeded(
            f"消费等待窗口耗尽（{self._consume_wait_s} 秒）"
        )

    async def _snapshot(self, task_id: str, context: Any, context_id: str = "") -> Any:
        """取当前任务快照；取不到返回 None。

        **不自造快照**——查询走协议库自己的路径，形态才与标准查询一致。

        ## 首轮调用按会话找

        **首轮 `SendMessage` 报文里没有任务标识**：那个标识由执行器在受理后生成。只认请求
        参数里的任务标识，最常见的那条路（新会话、阻塞调用、执行超过窗口）就取不到快照，
        经协议库转成 `InternalError`。

        权威 `CL-aa8b9f91eb28` 对两个窗口给的是两档不同强度：执行窗口「**可以**返回当前
        Task 快照」、消费窗口「**必须**返回 JSON-RPC error」。取不到快照等于把执行窗口按
        消费窗口那一档处置，客户端也拿不到任务标识去回查那个仍在后台跑的任务。

        故任务标识为空时按会话列举，取该会话仍非终态的那个。列举同样走协议库自己的入口
        （`on_list_tasks`），形态与标准查询一致。沿革见台账 NAR-0076。
        """
        if not task_id:
            return await self._snapshot_by_context(context_id, context)
        try:
            # 参数类型取自协议库处理器自己的签名（`GetTaskRequest`，
            # 来源 `a2a.types.a2a_pb2`）——查询走它的路径，形态才与标准查询一致。
            from a2a.types.a2a_pb2 import GetTaskRequest  # noqa: PLC0415

            return await self._inner.on_get_task(
                GetTaskRequest(id=task_id), context
            )
        except Exception:  # noqa: BLE001  取快照失败不改变超时这个事实
            _logger.debug("超时后取任务快照失败", exc_info=True)
            return None

    async def _snapshot_by_context(self, context_id: str, context: Any) -> Any:
        """按会话取该会话仍在推进的那个任务快照；取不到返回 None。

        终态的不取——窗口到时要给的是「还活着、可继续查询」的那一个。
        """
        if not context_id:
            # **既无任务标识也无会话标识时无从关联任何 Task**——两者都由协议库现生成
            # （`.venv/lib/python3.12/site-packages/a2a/server/request_handlers/
            # default_request_handler.py` 的 `params.message.context_id or None`），
            # 客户端 SDK 不代填。此时按会话列举也找不到「是这次调用的那一个」，
            # 列举全部非终态任务更不行——那会把别的会话的任务给出去。
            #
            # 这条路上返回错误**不违反权威**：`Technical-AF/docs/develop/02-features/
            # `CL-aa8b9f91eb28`` 的两档措辞不同——
            # 执行窗口是「runtime **可以**返回当前 Task 快照」（允许，非强制），
            # 消费窗口才是「runtime **必须**返回 JSON-RPC error」。
            # 该句的硬要求是前半句「阻塞等待**不能无限挂起**」，而抛出正满足它。
            return None
        try:
            from a2a.types.a2a_pb2 import ListTasksRequest  # noqa: PLC0415

            from agent_runtime.adapters.inbound.a2a.state_bridge import (  # noqa: PLC0415
                task_domain_state,
            )
            from agent_runtime.domain.task.state_machine import (  # noqa: PLC0415
                is_terminal,
            )

            request = ListTasksRequest()
            request.context_id = context_id
            response = await self._inner.on_list_tasks(request, context)
            for task in getattr(response, "tasks", ()) or ():
                state = task_domain_state(task)
                if state is not None and not is_terminal(state):
                    return task
        except Exception:  # noqa: BLE001  同上：取不到快照不改变超时这个事实
            _logger.debug("超时后按会话取任务快照失败", exc_info=True)
        return None


def _apply_async_accept_on_callback_config(params: Any) -> None:
    """携带内联回调配置的调用，转为异步接受模式。

    权威 `CL-09f7c746c690` 是 MUST：携带回调配置时 runtime 创建 Task、同步关联配置并
    **尽快返回 Task 表面，不阻塞等待最终结果**——结果由回调送达，调用方不必占着连接等。

    **协议库不自动做这个映射**：它的同步入口只看配置里的立即返回标志，不看有没有
    回调配置。故须本版把「携带回调配置」映射为「立即返回」。

    **只置真不置假**：调用方显式要求立即返回时，即使没带回调配置也照办——
    那是它自己的选择。本函数只补上它没说但权威要求的那一半。

    **就地改参数对象**：协议库随后按同一对象判定。构造副本会让改动落在副本上，
    表现为映射「写了但没生效」，而不会有任何报错。
    """
    config = getattr(params, "configuration", None)
    if config is None:
        return
    # 回调配置的字段名取自协议库的报文结构；缺该字段即调用方未携带。
    callback = getattr(config, "task_push_notification_config", None)
    if callback is None or not getattr(callback, "url", ""):
        return
    if not getattr(config, "return_immediately", False):
        config.return_immediately = True


def _context_id_of(params: Any) -> str:
    """从请求参数里取会话标识；取不到返回空串。

    **首轮阻塞调用没有任务标识**——那个标识由执行器在受理后生成，客户端的 `SendMessage`
    报文里只有会话标识（`SendMessageRequest(message=…)` 的 `message.task_id` 为空串）。
    窗口到时要取快照，只能从会话这一头找。沿革见台账 NAR-0077。
    """
    for path in ("message.context_id", "message.contextId", "context_id"):
        value: Any = params
        for part in path.split("."):
            value = getattr(value, part, None)
            if value is None:
                break
        if value:
            return str(value)
    return ""


def _task_id_of(params: Any) -> str:
    """从请求参数里取任务标识；取不到返回空串。"""
    for path in ("message.task_id", "message.taskId", "id"):
        value: Any = params
        for part in path.split("."):
            value = getattr(value, part, None)
            if value is None:
                break
        if value:
            return str(value)
    return ""
