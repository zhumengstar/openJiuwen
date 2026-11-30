# coding: utf-8

"""两个等待窗口的判据（Feat-Func-001b §6.2）。

## 判什么

权威要求「阻塞等待不能无限挂起」：超过执行等待窗口**可以**返回当前任务快照，
超过消费等待窗口**必须**返回错误（`FEAT-001:146`）。两处的强度不同，
故两个窗口的处置也不同——本组把这个区别钉死。

## 期望值来源

- **两种处置的强度**取自权威原文的「可以」与「必须」，不是我方选择
- **协议库无整体上限**这一事实由本组直接从其源码读出（`EventConsumer` 的 `while True`），
  而非引用我方文档的转述——文档可能过时，源码不会

## 判据不真等

窗口默认三百／六百秒，判据用极小值构造超时，注入可控的慢操作。
真等会让这一组跑十分钟，而「等多久」本身由参数决定、不需要真实经过。
"""
from __future__ import annotations

import asyncio
import pathlib
import re

import pytest

from agent_runtime.adapters.inbound.a2a.wait_windows import (
    DEFAULT_CONSUME_WAIT_S,
    DEFAULT_EXECUTION_WAIT_S,
    WaitWindowedRequestHandler,
    WaitWindowExceeded,
)


class _SlowHandler:
    """慢处理器替身：非流式挂起、流式持续产帧，用于触发两个窗口。

    ## 非流式那一支复刻协议库的**收尾形态**，不只是「慢」

    上一版这里只有 `await asyncio.sleep(delay)`，并在文档里自称
    「只替掉『慢』这件事本身」。**而真正决定执行窗口成不成立的不是「慢」**，
    是协议库收尾时那个 `await producer_task`：

      `.venv/lib/python3.12/site-packages/a2a/server/request_handlers/
      default_request_handler.py:372` 置 `interrupted_or_non_blocking = False`；
      `:392-393` 的 `except Exception:` 捕不到 `CancelledError`；
      `:396-404` 的 `finally` 因而同步 `await self._cleanup_producer(...)`，
      其第一句 `:497-499` 是 `await producer_task`。

    于是外层若用 `asyncio.wait_for`，取消内层后仍会在这里等满智能体的全程——
    实测窗口 1.00 秒、生产者 5 秒，返回耗时 5.00 秒。
    没有 `finally` 的替身让这条路径整个消失，判据因此恒绿。
    """

    def __init__(self, *, delay: float = 10.0, snapshot=None):
        self._delay = delay
        self._snapshot = snapshot
        self.get_task_calls = 0

    async def on_message_send(self, params, context=None):
        producer = asyncio.ensure_future(asyncio.sleep(self._delay))
        try:
            await asyncio.sleep(self._delay)
            return "本不该返回"
        finally:
            try:
                await producer          # 协议库的 `_cleanup_producer`
            except asyncio.CancelledError:
                pass

    @staticmethod
    async def on_message_send_stream(params, context=None):
        while True:
            yield "帧"
            await asyncio.sleep(0.01)

    async def on_get_task(self, params, context=None):
        self.get_task_calls += 1
        return self._snapshot

    @staticmethod
    def some_other_method():
        """未被覆写的方法——验证转发。"""
        return "内层的"


class _ListingHandler(_SlowHandler):
    """带按会话列举能力的慢处理器——首轮取快照走的是这条。

    列举返回一个非终态 Task：窗口到时要给的是「还活着、可继续查询」的那一个。
    """

    def __init__(self, *, delay: float = 10.0, snapshot=None):
        super().__init__(delay=delay, snapshot=snapshot)
        self.list_calls = 0

    async def on_list_tasks(self, params, context=None):  # noqa: ANN001, ANN201
        from a2a.types.a2a_pb2 import (  # noqa: PLC0415
            TASK_STATE_WORKING,
            ListTasksResponse,
            Task,
            TaskStatus,
        )

        self.list_calls += 1
        task = Task(
            id="task-9",
            context_id=params.context_id,
            status=TaskStatus(state=TASK_STATE_WORKING),
        )
        return ListTasksResponse(tasks=[task])

    async def on_get_task(self, params, context=None):
        self.get_task_calls += 1
        return self._snapshot


def _resume_params():
    """**续接轮**的请求参数：报文里带任务标识。

    用协议库自己的类型构造，不手写替身——手写的替身会把「首轮报文里有没有这个字段」
    这件事变成作者的假设。实测（`SendMessageRequest(message=Message(task_id=…))`）
    确认续接轮带它。
    """
    from a2a.types.a2a_pb2 import Message, SendMessageRequest

    return SendMessageRequest(message=Message(task_id="task-1", context_id="conv-1"))


def _fresh_params():
    """**首轮**的请求参数：只有会话标识，没有任务标识。

    ## 这条形态此前整个不在考核面上

    上一版的 `_Params` 手写死了 `message.task_id = "task-1"`，于是判据只覆盖续接轮。
    实测 `SendMessageRequest(message=Message(context_id="conv-1")).message.task_id == ''`
    ——**首轮根本没有那个字段**，而首轮 + 阻塞调用 + 执行超窗恰恰是最常见的那条路。
    上一版在这条路上取不到快照，抛出后经协议库转成内部错误，客户端连任务标识
    都拿不到去回查。

    凡替身承载**协议报文**的，字段取值须取自一次真实构造，不得手写。
    """
    from a2a.types.a2a_pb2 import Message, SendMessageRequest

    return SendMessageRequest(message=Message(context_id="conv-1"))


class _Params:
    """续接轮形态的轻量替身，供不关心报文细节的用例使用。"""

    class _Msg:
        task_id = "task-1"
        context_id = "conv-1"

    message = _Msg()


# ── 权威强度：两处不同 ──────────────────────────────────────

@pytest.mark.anyio
async def test_execution_window_returns_snapshot_not_error() -> None:
    """执行窗口到时返回**当前任务快照**，不报错。

    权威用的是「可以返回当前 Task 快照」——任务还活着，给快照比给错误更贴合
    调用方的处境：它拿到的是一个可继续查询的任务。

    **这条判据能失败**：改成超时即抛异常立刻转红。
    """
    inner = _SlowHandler(snapshot={"id": "task-1", "state": "working"})
    handler = WaitWindowedRequestHandler(
        inner, execution_wait_s=0.05, consume_wait_s=1.0
    )
    result = await handler.on_message_send(_Params())
    assert result == {"id": "task-1", "state": "working"}
    assert inner.get_task_calls == 1, "应经协议库自己的查询路径取快照"


@pytest.mark.anyio
async def test_the_execution_window_actually_bounds_the_wait() -> None:
    """窗口到时**真的在窗口内返回**，不是等智能体跑完才返回。

    ## 这条是上一版整族判据缺的那一条

    上一版只断言「返回的是快照不是错误」——**形态对了，时机没人看**。
    而真实的失效恰恰只在时机上：`asyncio.wait_for` 取消内层后，协议库的
    `finally` 会同步等智能体跑完（见 `_SlowHandler` 的说明），窗口设多小都没用。
    实测窗口 1.00 秒、生产者 5 秒，返回耗时 5.00 秒——而按形态断言的判据全绿。

    权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:146`
    要的是「阻塞等待**不能无限挂起**」，那是一条关于**时间**的承诺。

    **这条判据能失败**：把等待退回 `asyncio.wait_for` 立刻转红——
    那时返回耗时会变成内层的全程。
    """
    inner = _SlowHandler(delay=1.0, snapshot={"id": "task-1", "state": "working"})
    handler = WaitWindowedRequestHandler(
        inner, execution_wait_s=0.05, consume_wait_s=1.0
    )

    loop = asyncio.get_running_loop()
    started = loop.time()
    await handler.on_message_send(_Params())
    elapsed = loop.time() - started

    assert elapsed < 0.5, (
        f"窗口 0.05 秒，实际等了 {elapsed:.2f} 秒——执行等待窗口对阻塞调用没有约束力"
    )


@pytest.mark.anyio
async def test_the_first_turn_gets_a_snapshot_too() -> None:
    """**首轮**阻塞调用超窗时同样拿到快照，不是内部错误。

    首轮报文里没有任务标识（那个标识由执行器受理后才生成），故快照只能从会话
    这一头找。上一版只认报文里的任务标识，于是最常见的那条路——新会话、阻塞调用、
    执行超过窗口——落进「取不到快照就抛」，经协议库转成内部错误，
    而权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:146`
    给执行窗口的是「**可以**返回当前 Task 快照」这一档，不是消费窗口的「必须报错」。

    客户端还因此拿不到任务标识，连回查那个仍在后台跑的任务都做不到。

    **这条判据能失败**：让首轮不按会话取快照立刻转红。
    """
    inner = _ListingHandler(snapshot={"id": "task-9", "state": "working"})
    handler = WaitWindowedRequestHandler(
        inner, execution_wait_s=0.05, consume_wait_s=1.0
    )

    result = await handler.on_message_send(_fresh_params())

    assert result is not None, "首轮超窗没拿到快照——落进了抛出那一支"
    # **返回的是真正的 Task**，客户端据此拿到任务标识去回查那个仍在后台跑的任务。
    assert getattr(result, "id", "") == "task-9", f"快照里没有任务标识：{result!r}"
    assert inner.list_calls == 1, "应经协议库自己的列举路径按会话找"


@pytest.mark.anyio
async def test_a_brand_new_conversation_still_does_not_hang() -> None:
    """连会话标识都没有时**仍在窗口内返回**（以错误形态），不挂起。

    两个标识都由协议库现生成、客户端 SDK 不代填，故这条路上无从关联任何 Task，
    也不能列举全部非终态任务给出去——那会串到别的会话。

    权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:146`
    的两档措辞不同：执行窗口「**可以**返回当前 Task 快照」是允许而非强制，
    消费窗口才是「**必须**返回 JSON-RPC error」。该句的硬要求是
    「阻塞等待**不能无限挂起**」——本条锁的正是它。

    **这条判据能失败**：这条路上退回无限等待立刻转红（超时）。
    """
    from a2a.types.a2a_pb2 import Message, SendMessageRequest

    inner = _ListingHandler(delay=5.0)
    handler = WaitWindowedRequestHandler(
        inner, execution_wait_s=0.05, consume_wait_s=1.0
    )
    params = SendMessageRequest(message=Message())
    assert params.message.task_id == "" and params.message.context_id == "", "前提被破坏"

    loop = asyncio.get_running_loop()
    started = loop.time()
    with pytest.raises(WaitWindowExceeded):
        await handler.on_message_send(params)
    elapsed = loop.time() - started

    assert elapsed < 0.5, (
        f"窗口 0.05 秒，实际等了 {elapsed:.2f} 秒——这条路上仍会挂满智能体的全程"
    )


@pytest.mark.anyio
async def test_consume_window_raises_not_returns() -> None:
    """消费窗口到时**必须抛出**，不能静默结束流。

    权威用的是「必须返回 JSON-RPC error」。静默结束会让调用方以为流正常完成，
    而实际是消费不下去了——那是异常，不是完成。

    **这条判据能失败**：改成静默 return 立刻转红。
    """
    handler = WaitWindowedRequestHandler(
        _SlowHandler(), execution_wait_s=0.05, consume_wait_s=0.1
    )
    with pytest.raises(WaitWindowExceeded):
        async for _ in handler.on_message_send_stream(_Params()):
            pass


@pytest.mark.anyio
async def test_execution_window_without_snapshot_falls_back_to_error() -> None:
    """取不到快照时按消费窗口那一档处置——报错，不静默返回空。

    快照取不到说明任务尚未落库，此时没有「当前状态」可给。
    返回空会让调用方拿到一个语义不明的成功响应。
    """
    handler = WaitWindowedRequestHandler(
        _SlowHandler(snapshot=None), execution_wait_s=0.05, consume_wait_s=1.0
    )
    with pytest.raises(WaitWindowExceeded):
        await handler.on_message_send(_Params())


# ── 两窗口的约束关系 ────────────────────────────────────────

def test_consume_window_must_exceed_execution_window() -> None:
    """消费窗口须**严格大于**执行窗口，构造期即校验。

    否则消费永远先于执行超时，执行窗口形同虚设——那时「可以给快照」这条
    永远走不到，权威的两档处置退化成一档。

    **这条判据能失败**：去掉构造期校验立刻转红。
    """
    for consume in (0.05, 0.1):
        with pytest.raises(ValueError, match="严格大于"):
            WaitWindowedRequestHandler(
                _SlowHandler(), execution_wait_s=0.1, consume_wait_s=consume
            )


def test_default_values_satisfy_the_constraint() -> None:
    """默认值本身满足该约束。

    默认值是部署方不配时的实际行为，它若违反约束，装配即失败。
    """
    assert DEFAULT_CONSUME_WAIT_S > DEFAULT_EXECUTION_WAIT_S


# ── 组合而非继承 ────────────────────────────────────────────

def test_wraps_by_composition_not_inheritance() -> None:
    """包装件**不继承**协议库的处理器。

    §13 已登记「以继承方式耦合 SDK 内部结构」是既知风险；本件用组合，
    未覆写的方法经属性转发直达内层。

    **这条判据能失败**：改成继承 DefaultRequestHandler 立刻转红。
    """
    from a2a.server.request_handlers import DefaultRequestHandler

    assert not issubclass(WaitWindowedRequestHandler, DefaultRequestHandler)
    handler = WaitWindowedRequestHandler(_SlowHandler())
    assert handler.some_other_method() == "内层的", "未覆写的方法应转发到内层"


# ── 事实核对：协议库确实没有整体上限 ────────────────────────

def test_sdk_consumer_has_no_overall_limit() -> None:
    """**直接从协议库源码核实**它只有单次出队超时、无整体上限。

    这是本项存在的前提。若协议库某个版本加了整体上限，本件就成了多余的一层——
    本条会在那时转红，提醒重新评估。

    读源码而非引用我方文档的转述：文档可能过时，源码不会。
    """
    import a2a

    consumer_src = (
        pathlib.Path(a2a.__file__).parent / "server/events/event_consumer.py"
    ).read_text(encoding="utf-8")

    assert re.search(r"self\._timeout\s*=\s*0\.5", consumer_src), (
        "协议库的单次出队超时不再是 0.5 秒——本件的前提事实已变"
    )
    consume_at = consumer_src.index("async def consume_all")
    consume_all = consumer_src[consume_at:]
    assert "while True:" in consume_all, (
        "协议库的消费循环不再是无界的——若已加整体上限，本件可能多余"
    )
