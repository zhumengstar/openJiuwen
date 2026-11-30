# coding: utf-8
# pylint: disable=huawei-redefined-outer-name,protected-access  # 测试替身与循环变量

"""编排层响应元数据判据（Feat-Func-001b §4.2）：尾帧拦截、回调语义、收集盒、`query`。

## 权威依据

- 设计 `Feat-Func-001b-response-metadata.md` §4.2（编排层拦截与回调）与 §12 用例 15/16/17/18/44。
- 尾帧**识别以载荷类型为准**（`ResponseMetadataPayload`），不以事件名为准（§2.3.1）；编排层
  「不交出；无论调用方是否传回调都拦」（§4.2）。
- 收集盒是**入口方法调用内的局部量**，跨轮共享、每轮处理器流开始清空；回调至多一次、在最后一
  帧之后、成功且非空才调、入参为副本（§4.2）。

## 装配

被测是 `ServeOrchestrator` 的帧流与回调逻辑，故只替换处理器（按脚本给帧）。用例 15/16/18/44
单轮即可；用例 17 需要两处理器轮——首轮换一个远端委派、批次执行器落定后单次回灌，续跑轮再产
处理器流。批次执行器用生产件 `RemoteBatchExecutor`，只换单成员调用器（按脚本给 `MemberOutcome`）
与任务存储（字典实现），与 `test_remote_continuation_routing.py` 同法。

**不依赖适配层**：尾帧由替身处理器直接 `QueryChunk.of_response_metadata` 产出，无需真实
agent-core / 远端协议链路。**唯一例外是用例 35 的执行器一条**：它要读执行器补完成态用的局部
变量，只能经真 A2A 执行器（`A2AAgentExecutor`）驱动，协议库缺失时跳过。

用例 35 两条都在**同一个编排器实例**上造交错：处理器桩让甲在尾帧入盒之后停在 `asyncio.Event`
上，乙在此期间整轮跑完，再放甲结束；实际次序逐项断言，退回串行即红。

## 每条怎样会失败

- 15：`_relay` 不再拦尾帧 → 三个入口输出里出现尾帧，红；只在不传回调时才拦 → 传回调时尾帧泄出，红
- 16：回调在最后一帧之前触发 / 触发两次 / 空元数据也触发 / 出过错误帧或中断帧仍触发 → 红
- 17(a)：收集盒不覆盖、只合并或只取首轮 → 回调的是首轮或合并值，不是续跑轮，红
- 17(b)：每轮开始不清空收集盒 → 首轮尾帧残留到续跑轮，回调一次（应为零次），红
- 18：`query` 不传回调 / 聚合后不据字典构造 `metadata` → 返回 `metadata` 恒 `None`，红
- 35：收集盒不再是每次入口调用一份（挪成实例属性或跨调用复用）→ 乙的清空与写入落在甲的盒上，
  甲的回调与甲的完成态带乙的映射，红
- 44：尾帧识别改回只看事件名 → 名为 `response_metadata` 的原生事件被误拦、不再交出，红
"""
from __future__ import annotations

import asyncio
import ipaddress
import logging
from collections import UserDict
from typing import Any, AsyncGenerator, AsyncIterator, cast

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.aggregate import ExecutionFailed
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
    SettledSibling,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.ports.remote_batch import ReadyBatchResume
from agent_runtime.tests.doubles import (
    ConformingHandler,
    FakeRequestContext,
    RecordingEventQueue,
    RecordingTaskStore,
)

PARENT_TASK = "parent-1"
CALL_ID = "call-1"


# ── 替身处理器 ──────────────────────────────────────────────────────────────


class _ScriptedHandler(ConformingHandler):
    """按脚本逐轮产出：每次 `stream_query` 调用弹出一组帧（该轮的全部产出）。

    脚本用尽后回落到一条终答，避免续跑轮缺帧。
    """

    def __init__(self, rounds: list[list[QueryChunk]]) -> None:
        super().__init__()
        self._rounds = list(rounds)
        self.rounds_served = 0

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        self.rounds_served += 1
        frames = self._rounds.pop(0) if self._rounds else [QueryChunk.of_final_answer("done")]
        for frame in frames:
            yield frame


class _RecordingHandler(_ScriptedHandler):
    """记录每轮收到的 `ServeRequest`（钉住回灌轮请求上的字段）。"""

    def __init__(self, rounds: list[list[QueryChunk]]) -> None:
        super().__init__(rounds)
        self.requests: list[ServeRequest] = []

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        self.requests.append(request)
        async for frame in super().stream_query(request):
            yield frame


def _tail(meta: dict[str, Any]) -> QueryChunk:
    return QueryChunk.of_response_metadata(meta)


def _content(text: str) -> QueryChunk:
    return QueryChunk.of_event("thought", content=text)


def _delegation_frame() -> QueryChunk:
    return QueryChunk.of_interrupt(delegation=_delegation())


def _request(conv: str = "conv-1") -> ServeRequest:
    return ServeRequest(conversation_id=conv).with_task_id(PARENT_TASK)


async def _collect(agen: AsyncIterator[QueryChunk]) -> list[QueryChunk]:
    out: list[QueryChunk] = []
    async for chunk in agen:
        out.append(chunk)
    return out


# ── 15：尾帧不越界（三入口都不交出；不传回调也拦）──────────────────────────


async def test_34_resume_ready_batch_backfill_carries_mapping():
    # 用例 30 第二回灌站点：resume_ready_batch（推送触发的自动续跑）走 `_resume_with_batch`，
    # 其回灌 for_resume 同样经 remote_response_metadata 交付（两站分别钉住）。
    handler = _RecordingHandler([[_content("终"), _tail({"r": "batch"})]])
    orch = ServeOrchestrator(handler)
    ready = ReadyBatchResume(
        results=(SettledSibling(tool_call_id=CALL_ID, node_id="node-34",
                                value="远端结果", response_metadata={"r": "batch"}),),
    )
    await _collect(orch.resume_ready_batch(_request("conv-34m"), ready))
    assert handler.requests, "应经历一次处理器流"
    resume_req = handler.requests[0]
    assert resume_req.remote_response_metadata == {CALL_ID: {"r": "batch"}}, \
        f"resume_ready_batch 回灌 for_resume 应传元数据映射：{resume_req.remote_response_metadata}"


async def test_15_stream_query_does_not_leak_tail_frame_without_callback():
    handler = _ScriptedHandler([[_content("正文"), _tail({"a": 1})]])
    orch = ServeOrchestrator(handler)
    chunks = await _collect(orch.stream_query(_request("conv-15")))
    # 处理器产出了尾帧，但消费者一条都看不到
    assert handler.rounds_served == 1
    assert all(not c.is_response_metadata for c in chunks), f"尾帧越界：{chunks}"
    assert len(chunks) == 1 and chunks[0].data.get("content") == "正文"


async def test_15_resume_query_does_not_leak_tail_frame():
    handler = _ScriptedHandler([[_content("正文"), _tail({"a": 1})]])
    orch = ServeOrchestrator(handler)
    chunks = await _collect(
        orch.resume_query(
            _request("conv-15b"),
            ResumeInput(user_supplement="补一句", recovery_point_id="anchor-1"),
        )
    )
    assert all(not c.is_response_metadata for c in chunks)
    assert len(chunks) == 1


async def test_15_resume_ready_batch_does_not_leak_tail_frame():
    handler = _ScriptedHandler([[_content("正文"), _tail({"a": 1})]])
    orch = ServeOrchestrator(handler)  # 无需批次执行器：续跑正常结束删影子的分支被跳过
    ready = ReadyBatchResume(
        results=(SettledSibling(tool_call_id=CALL_ID, node_id="node-1", value="远端结果"),),
    )
    chunks = await _collect(orch.resume_ready_batch(_request("conv-15c"), ready))
    assert all(not c.is_response_metadata for c in chunks)
    assert len(chunks) == 1


async def test_34_resume_ready_batch_delivers_callback() -> None:
    # 用例 34：resume_ready_batch（推送触发的自动续跑）也拦尾帧、也回调
    handler = _ScriptedHandler([[_content("终"), _tail({"r": "batch"})]])
    orch = ServeOrchestrator(handler)
    ready = ReadyBatchResume(
        results=(SettledSibling(tool_call_id=CALL_ID, node_id="node-1", value="远端结果"),),
    )
    captured: list[dict[str, Any]] = []
    await _collect(orch.resume_ready_batch(_request("conv-34"), ready, on_response_metadata=captured.append))
    assert captured == [{"r": "batch"}], f"resume_ready_batch 应回调尾帧元数据：{captured}"


# ── 16：回调语义（成功非空恰好一次且在最后一帧之后；其余四种零次）────────


async def test_16_callback_once_after_last_frame_on_success() -> None:
    handler = _ScriptedHandler([[_content("一"), _content("二"), _tail({"a": 1, "b": 2})]])
    orch = ServeOrchestrator(handler)
    events: list[tuple] = []

    def cb(meta: dict[str, Any]) -> None:
        events.append(("callback", dict(meta)))

    async for chunk in orch.stream_query(_request("conv-16"), on_response_metadata=cb):
        events.append(("chunk", chunk.type))

    callbacks = [e for e in events if e[0] == "callback"]
    assert len(callbacks) == 1, f"回调应恰好一次，实得 {len(callbacks)}"
    assert events[-1] == ("callback", {"a": 1, "b": 2}), "回调必须在最后一帧之后"
    assert [e[0] for e in events[:-1]] == ["chunk", "chunk"]


async def test_early_close_stream_query_does_not_deliver_response_metadata() -> None:
    """镜像评审 262e23ddb 较重项一：消费者提前关闭（aclose 注入 GeneratorExit）后，
    不再交出首轮残留、尚未完成调用的成功元数据。改前 except 只接 Exception 与
    CancelledError，GeneratorExit 不置 box.failed，finally 仍回调。

    形态：处理器产出 正文a / 尾帧(stale) / 正文b。尾帧在 a、b 之间被拦下并进盒
    （box.metadata 已置），消费者取到 a、b 后 aclose（生成器悬停在 yield b）。
    修复后 aclose 触发 GeneratorExit → box.failed 置位 → finally 不再回调。
    """
    handler = _ScriptedHandler([[_content("a"), _tail({"stale": 1}), _content("b")]])
    orch = ServeOrchestrator(handler)
    captured: list[dict[str, Any]] = []
    gen = orch.stream_query(_request("conv-m3"), on_response_metadata=captured.append)
    a = await anext(gen)
    b = await anext(gen)
    assert a.data.get("content") == "a" and b.data.get("content") == "b"
    await gen.aclose()  # 提前关闭，不再要下一帧
    assert captured == [], f"提前关闭不应交出首轮残留元数据：{captured}"

    # 对照：正常耗尽仍恰好交付一次（防过度拦截；替身每轮消耗一次，用新替身）
    contrast_orch = ServeOrchestrator(
        _ScriptedHandler([[_content("a"), _tail({"stale": 1}), _content("b")]])
    )
    captured2: list[dict[str, Any]] = []
    await _collect(contrast_orch.stream_query(_request("conv-m3-contrast"), on_response_metadata=captured2.append))
    assert captured2 == [{"stale": 1}], f"正常耗尽应恰好交付一次：{captured2}"


async def test_early_close_resume_ready_batch_does_not_deliver_response_metadata() -> None:
    """同上较重项一，resume_ready_batch 入口（与 stream_query 两处 except 同源）。"""
    handler = _ScriptedHandler([[_content("a"), _tail({"stale": 1}), _content("b")]])
    orch = ServeOrchestrator(handler)
    ready = ReadyBatchResume(
        results=(SettledSibling(tool_call_id=CALL_ID, node_id="node-1", value="远端结果"),),
    )
    captured: list[dict[str, Any]] = []
    gen = cast(
        AsyncGenerator[QueryChunk, None],
        orch.resume_ready_batch(_request("conv-m3r"), ready, on_response_metadata=captured.append),
    )
    a = await anext(gen)
    b = await anext(gen)
    assert a.data.get("content") == "a" and b.data.get("content") == "b"
    await gen.aclose()
    assert captured == [], f"提前关闭（resume）不应交出首轮残留元数据：{captured}"

    contrast_orch = ServeOrchestrator(
        _ScriptedHandler([[_content("a"), _tail({"stale": 1}), _content("b")]])
    )
    captured2: list[dict[str, Any]] = []
    ready2 = ReadyBatchResume(
        results=(SettledSibling(tool_call_id=CALL_ID, node_id="node-1", value="远端结果"),),
    )
    await _collect(
        contrast_orch.resume_ready_batch(
            _request("conv-m3r-contrast"), ready2, on_response_metadata=captured2.append
        )
    )
    assert captured2 == [{"stale": 1}], f"正常耗尽（resume）应恰好交付一次：{captured2}"


async def test_42_resume_query_delivers_callback() -> None:
    # 用例 42：resume_query 也拦尾帧、也回调（三入口同法）
    handler = _ScriptedHandler([[_content("终"), _tail({"r": "resume"})]])
    orch = ServeOrchestrator(handler)
    captured: list[dict[str, Any]] = []
    await _collect(
        orch.resume_query(
            _request("conv-42"),
            ResumeInput(user_supplement="补一句", recovery_point_id="anchor-42"),
            on_response_metadata=captured.append,
        )
    )
    assert captured == [{"r": "resume"}], f"resume_query 应回调尾帧元数据：{captured}"


# 用例 35：并发隔离（同一编排器实例上的真交错）。
_A_CONV = "conv-35a"
_B_CONV = "conv-35b"
_A_META: dict[str, Any] = {"conv": "a", "val": 1}
_B_META: dict[str, Any] = {"conv": "b", "val": 2}
#: 只防挂死（交错没成时等待永不满足），不参与判定；判定全靠下面的同步原语与次序断言。
_INTERLEAVE_TIMEOUT = 10.0
#: 交错应有的实际次序：甲尾帧入盒并卡住 → 乙整轮跑完并交出 → 甲才恢复。
_INTERLEAVED_TRACE = [
    f"{_A_CONV}:start",
    f"{_A_CONV}:tail_boxed",
    f"{_B_CONV}:start",
    f"{_B_CONV}:delivered",
    f"{_A_CONV}:resumed",
]


class _InterleavingHandler(ConformingHandler):
    """用例 35 的处理器桩：按会话给帧（一帧正文、一个尾帧），甲在尾帧入盒之后卡住。

    卡点是确定的：`_relay` 收到尾帧后写进收集盒、`continue` 回去向本流取下一帧，两步之间
    没有让出点；所以 `yield` 尾帧之后本生成器一恢复执行，甲的映射已经在盒里，而甲的回调要
    等甲的流结束、`stream_query` 的 `finally` 才交出。甲停在 `asyncio.Event` 上，放行只由
    测试决定，不靠 `sleep`。
    """

    def __init__(self, held: str) -> None:
        super().__init__()
        self._metas = {_A_CONV: dict(_A_META), _B_CONV: dict(_B_META)}
        self._held = held
        self.tail_boxed = asyncio.Event()
        self.release = asyncio.Event()
        #: 实际发生次序；判据据此确认交错确实发生，没有退回先甲后乙的串行。
        self.trace: list[str] = []

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        conv = request.conversation_id
        self.trace.append(f"{conv}:start")
        yield QueryChunk.of_final_answer(f"{conv} 正文")
        yield _tail(self._metas[conv])
        if conv == self._held:
            self.trace.append(f"{conv}:tail_boxed")
            self.tail_boxed.set()
            await self.release.wait()
            self.trace.append(f"{conv}:resumed")


async def test_35_concurrent_isolation_a_boxed_b_clears() -> None:
    # 用例 35（真并发交错，编排层回调与帧流）：同一个编排器实例上，请求甲已把尾帧收进盒、
    # 还没交出时，请求乙开始一轮（每轮开始清空收集盒）并跑完、交出；之后放甲结束。
    # 断言甲的回调拿到甲的映射、乙拿到乙的；两路帧流各自只有自己的正文，尾帧都不交出。
    # 变异：收集盒改成编排器实例上的共享量 → 乙的清空与写入落在甲的盒上，甲交出乙的映射，红。
    handler = _InterleavingHandler(held=_A_CONV)
    orch = ServeOrchestrator(handler)
    a_got: list[dict[str, Any]] = []
    b_got: list[dict[str, Any]] = []

    task_a = asyncio.create_task(
        _collect(orch.stream_query(_request(_A_CONV), on_response_metadata=a_got.append))
    )
    try:
        await asyncio.wait_for(handler.tail_boxed.wait(), _INTERLEAVE_TIMEOUT)
        assert a_got == [] and not task_a.done(), f"甲应停在尾帧已入盒、尚未交出：{a_got}"
        b_chunks = await asyncio.wait_for(
            _collect(orch.stream_query(_request(_B_CONV), on_response_metadata=b_got.append)),
            _INTERLEAVE_TIMEOUT,
        )
        handler.trace.append(f"{_B_CONV}:delivered")
        assert b_got == [_B_META], f"乙应拿到乙的映射 {_B_META}，实得 {b_got}"
        assert a_got == [] and not task_a.done(), f"乙整轮跑完时甲不应已交出：{a_got}"
    finally:
        handler.release.set()
        a_chunks = await asyncio.wait_for(task_a, _INTERLEAVE_TIMEOUT)

    assert handler.trace == _INTERLEAVED_TRACE, f"交错没有按设定发生：{handler.trace}"
    assert a_got == [_A_META], f"甲应拿到甲的映射 {_A_META}，实得 {a_got}"
    assert b_got == [_B_META], f"乙的回调不应被甲改写：{b_got}"
    assert [c.content for c in a_chunks] == [f"{_A_CONV} 正文"], a_chunks
    assert [c.content for c in b_chunks] == [f"{_B_CONV} 正文"], b_chunks
    assert not any(c.is_response_metadata for c in a_chunks + b_chunks), "尾帧不得交出"


def _exec_context(context_id: str, task_id: str) -> FakeRequestContext:
    """A2A 执行器的请求上下文；`context_id` 即会话标识（`to_execution_context`）。"""
    return FakeRequestContext(user_input="查余额", context_id=context_id, task_id=task_id)


def _completed_reserved_values(queue: RecordingEventQueue) -> list[Any]:
    """队列里每个完成态事件上保留键的值（一个完成态一项；不带保留键记 `None`）。"""
    from a2a.types.a2a_pb2 import TaskStatusUpdateEvent  # noqa: PLC0415
    from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

    from agent_runtime.adapters.a2a_wire import RESPONSE_METADATA_META_KEY  # noqa: PLC0415

    out: list[Any] = []
    for event in queue.events:
        if isinstance(event, TaskStatusUpdateEvent):
            d = MessageToDict(event)
            if d.get("status", {}).get("state") == "TASK_STATE_COMPLETED":
                out.append(d.get("metadata", {}).get(RESPONSE_METADATA_META_KEY))
    return out


async def test_35_concurrent_isolation_executor_completion_carries_own_metadata() -> None:
    # 用例 35（真并发交错，执行器补完成态用的局部变量）：真 A2A 执行器包同一个真编排器，
    # 甲的 `execute` 卡在尾帧已入盒、尚未交出时，乙的 `execute` 在同一执行器上跑完；
    # 之后放甲结束。断言两个队列各自的完成态事件带的是各自的映射。
    # 变异：收集盒改成编排器实例上的共享量 → 甲的回调写进甲局部变量的是乙的映射，甲的完成态带乙的，红。
    pytest.importorskip("a2a")
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor  # noqa: PLC0415

    handler = _InterleavingHandler(held=_A_CONV)
    executor = A2AAgentExecutor(ServeOrchestrator(handler))
    queue_a, queue_b = RecordingEventQueue(), RecordingEventQueue()

    task_a = asyncio.create_task(
        executor.execute(_exec_context(_A_CONV, "task-35a"), queue_a)  # type: ignore[arg-type]
    )
    try:
        await asyncio.wait_for(handler.tail_boxed.wait(), _INTERLEAVE_TIMEOUT)
        assert _completed_reserved_values(queue_a) == [] and not task_a.done(), "甲应尚未补完成态"
        await asyncio.wait_for(
            executor.execute(_exec_context(_B_CONV, "task-35b"), queue_b),  # type: ignore[arg-type]
            _INTERLEAVE_TIMEOUT,
        )
        handler.trace.append(f"{_B_CONV}:delivered")
        b_done = _completed_reserved_values(queue_b)
        assert b_done == [_B_META], f"乙的完成态应带乙的映射 {_B_META}，实得 {b_done}"
        assert _completed_reserved_values(queue_a) == [] and not task_a.done(), "乙跑完时甲不应已补完成态"
    finally:
        handler.release.set()
        await asyncio.wait_for(task_a, _INTERLEAVE_TIMEOUT)

    assert handler.trace == _INTERLEAVED_TRACE, f"交错没有按设定发生：{handler.trace}"
    a_done = _completed_reserved_values(queue_a)
    assert a_done == [_A_META], f"甲的完成态应带甲的映射 {_A_META}，实得 {a_done}"
    b_done = _completed_reserved_values(queue_b)
    assert b_done == [_B_META], f"乙的完成态不应被甲改写：{b_done}"


async def test_16_no_callback_when_metadata_empty() -> None:
    # 空元数据不成帧（`of_response_metadata({})` 抛 `ValueError`），处理器只交正文
    handler = _ScriptedHandler([[_content("正文")]])
    orch = ServeOrchestrator(handler)
    events: list[tuple] = []
    async for chunk in orch.stream_query(
        _request("conv-16e"), on_response_metadata=lambda m: events.append(("callback", m))
    ):
        events.append(("chunk", chunk.type))
    assert events == [("chunk", "chunk")], f"空元数据不应回调：{events}"


async def test_16_no_callback_after_error_frame() -> None:
    handler = _ScriptedHandler(
        [[_content("正文"), _tail({"a": 1}), QueryChunk.of_error("崩了", code="E")]]
    )
    orch = ServeOrchestrator(handler)
    events: list[tuple] = []
    async for chunk in orch.stream_query(
        _request("conv-16r"), on_response_metadata=lambda m: events.append(("callback", m))
    ):
        events.append(("chunk", chunk.type))
    assert any(e == ("chunk", "error") for e in events), f"错误帧应上交：{events}"
    assert not any(e[0] == "callback" for e in events), f"出过错误帧不得回调：{events}"


async def test_16_no_callback_after_interrupt_frame() -> None:
    handler = _ScriptedHandler(
        [
            [
                _content("正文"),
                _tail({"a": 1}),
                QueryChunk.of_interrupt(content="需要输入", interaction_id="i-1"),
            ]
        ]
    )
    orch = ServeOrchestrator(handler)
    events: list[tuple] = []
    async for chunk in orch.stream_query(
        _request("conv-16i"), on_response_metadata=lambda m: events.append(("callback", m))
    ):
        events.append(("chunk", chunk.type))
    assert any(e == ("chunk", "interrupt") for e in events), f"中断帧应上交：{events}"
    assert not any(e[0] == "callback" for e in events), f"出过中断帧不得回调：{events}"


async def test_16_no_callback_on_cooperative_cancel() -> None:
    entered = asyncio.Event()
    release = asyncio.Event()

    class _Blocking(ConformingHandler):

        async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
            yield _content("一")
            entered.set()
            await release.wait()
            yield _content("二")
            yield _tail({"a": 1})

    orch = ServeOrchestrator(_Blocking())
    contents: list[str] = []
    callbacks: list[dict[str, Any]] = []

    async def consume() -> None:
        async for chunk in orch.stream_query(
            _request("conv-16c"),
            on_response_metadata=lambda m: callbacks.append(dict(m)),
        ):
            contents.append(chunk.data.get("content", ""))

    task = asyncio.create_task(consume())
    await entered.wait()
    orch.active_streams.cancel("conv-16c")
    release.set()
    await task
    # 流被协作式取消掐断：第二帧没到、尾帧没交、零回调
    assert contents == ["一"], f"取消后不应再有帧：{contents}"
    assert callbacks == [], f"协作式取消不得回调：{callbacks}"


# ── 17：多轮取最后一轮（批次回灌后）────────────────────────────────────────


class _Task:

    def __init__(self) -> None:
        self.id = ""
        self.metadata: dict = {}


def _delegation() -> RemoteDelegation:
    return RemoteDelegation(tool_call_id=CALL_ID, agent_id="remote-agent")


async def test_30_backfill_for_resume_passes_metadata_and_28_keyed_results_plain():
    # 用例 30：批次回灌的 for_resume 经独立字段 remote_response_metadata 交付元数据；
    # 用例 28：元数据不进 keyed_results（`_resume` 载荷）——回灌值照旧只含内容。
    handler = _RecordingHandler([[_delegation_frame()], [_content("终")]])
    store = RecordingTaskStore()

    async def caller(delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_COMPLETED,
            content="远端结果",
            response_metadata={"k": "v"},
        )

    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    orch = ServeOrchestrator(handler, batch_runner=executor)
    await _collect(orch.stream_query(_request("conv-30")))
    assert handler.rounds_served == 2, f"应经历回灌续跑轮：{handler.rounds_served}"
    resume_req = handler.requests[1]
    # 用例 30：元数据经独立字段交付
    assert resume_req.remote_response_metadata == {CALL_ID: {"k": "v"}}, \
        f"回灌 for_resume 应传元数据映射：{resume_req.remote_response_metadata}"
    # 用例 28：keyed_results（`_resume` 载荷）只含回灌值（内容），不含元数据
    keyed = resume_req.metadata[ServeRequest.RESUME_META_KEY]["keyed_results"]
    assert keyed == {CALL_ID: "远端结果"}, f"回灌值应只含内容、不含元数据：{keyed}"


def _orchestrator_with_rounds(rounds: list[list[QueryChunk]]):
    """装配两处理器轮的编排器：生产批次执行器，只换成员调用器与任务存储。"""
    handler = _ScriptedHandler(rounds)
    store = RecordingTaskStore()

    async def caller(delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_COMPLETED,
            content="远端结果",
        )

    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    return ServeOrchestrator(handler, batch_runner=executor), handler, store


async def test_17a_callback_is_resume_round_metadata_not_first_round() -> None:
    # 首轮委派并（人为地）交一个中间尾帧 A，续跑轮交尾帧 B：回调的应是 B
    orch, handler, _store = _orchestrator_with_rounds(
        [
            [_delegation_frame(), _tail({"round": "first", "a": 1})],
            [_content("终"), _tail({"round": "resume", "b": 2})],
        ]
    )
    captured: list[dict[str, Any]] = []
    chunks = await _collect(
        orch.stream_query(_request("conv-17a"), on_response_metadata=captured.append)
    )
    assert handler.rounds_served == 2, f"应经历两处理器轮：{handler.rounds_served}"
    assert all(not c.is_response_metadata for c in chunks), "续跑轮尾帧也不得越界"
    assert captured == [{"round": "resume", "b": 2}], f"应回调续跑轮的元数据：{captured}"


async def test_17b_zero_callback_when_resume_round_has_no_tail() -> None:
    # 变体：首轮产尾帧 A、续跑轮不产尾帧——收集盒每轮开始清空，首轮的不得残留 → 零次回调
    orch, handler, _store = _orchestrator_with_rounds(
        [
            [_delegation_frame(), _tail({"round": "first", "a": 1})],
            [_content("终")],  # 续跑轮没有尾帧
        ]
    )
    captured: list[dict[str, Any]] = []
    await _collect(
        orch.stream_query(_request("conv-17b"), on_response_metadata=captured.append)
    )
    assert handler.rounds_served == 2
    assert captured == [], f"续跑轮无尾帧时不得残留首轮元数据：{captured}"


# ── 18：query 返回 QueryResponse.metadata ──────────────────────────────────


async def test_18_query_returns_metadata_when_present():
    handler = _ScriptedHandler([[_content("正文"), _tail({"a": 1, "b": 2})]])
    orch = ServeOrchestrator(handler)
    response = await orch.query(_request("conv-18"))
    assert response.result == "正文"
    assert response.metadata == {"a": 1, "b": 2}
    assert response.conversation_id == "conv-18"


async def test_18_query_metadata_none_when_absent():
    handler = _ScriptedHandler([[_content("正文")]])
    orch = ServeOrchestrator(handler)
    response = await orch.query(_request("conv-18n"))
    assert response.result == "正文"
    assert response.metadata is None


# ── 44：原生事件名撞名不被误拦 ─────────────────────────────────────────────


async def test_44_native_event_named_response_metadata_is_not_intercepted() -> None:
    # 框架原生事件的 event_type 恰为 `response_metadata`，但载荷不是 `ResponseMetadataPayload`：
    # 识别以载荷类型为准，这一帧应原样交出、不拦、不回调
    handler = _ScriptedHandler(
        [
            [
                _content("正文"),
                QueryChunk.of_event("response_metadata", content="原生事件内容"),
            ]
        ]
    )
    orch = ServeOrchestrator(handler)
    events: list[tuple] = []
    chunks = await _collect(
        orch.stream_query(
            _request("conv-44"), on_response_metadata=lambda m: events.append(("callback", m))
        )
    )
    native = [c for c in chunks if c.event_type == "response_metadata"]
    assert len(native) == 1, f"原生事件应原样交出：{chunks}"
    assert native[0].data.get("content") == "原生事件内容"
    assert not native[0].is_response_metadata
    assert events == [], f"原生事件不应触发回调：{events}"


# ── 载荷类型识别的直接判据（用例 4 / 44 的领域侧）─────────────────────────


def test_recognition_is_by_payload_type_not_event_name():
    # 名为 `response_metadata` 的载荷才是尾帧；同名事件名但不同载荷不是
    assert QueryChunk.of_response_metadata({"a": 1}).is_response_metadata
    assert not QueryChunk.of_event("response_metadata", content="x").is_response_metadata
    # 访问器同理：非尾帧返回 None
    assert QueryChunk.of_response_metadata({"a": 1}).response_metadata == {"a": 1}
    assert QueryChunk.of_event("response_metadata", content="x").response_metadata is None
    from agent_runtime.domain.result import ResponseMetadataPayload  # noqa: PLC0415
    assert isinstance(QueryChunk.of_response_metadata({"a": 1}).data["response_metadata"], ResponseMetadataPayload)


def test_of_response_metadata_rejects_empty():

    with pytest.raises(ValueError):
        QueryChunk.of_response_metadata({})


class _HostMappingRaisingOnItems(UserDict):
    """宿主给的映射：遍历它时抛含标记串的异常（详设案例 57）。

    校验要遍历尾帧里的元数据，遍历会调宿主的 `items()`；宿主原文（内部地址、凭据）
    不该随失败消息外发。
    """

    MARKER = "SERVE-HOST-MARKER-token-abc123"

    def items(self):  # type: ignore[override]
        raise ValueError(self.MARKER)


def _host_error_handler():
    class _Handler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata({"nested": _HostMappingRaisingOnItems()})

    return ServeOrchestrator(_Handler())  # type: ignore[arg-type]


def test_orchestrator_tail_frame_host_error_keeps_rule_text_out_of_stream(caplog):
    """入口一 `stream_query`：宿主遍历异常只给固定文案，原文进日志（案例 57）。"""
    orch = _host_error_handler()
    req = ServeRequest.of_text("x", conversation_id="c-host-leak-1")

    async def _run():
        out = []
        with caplog.at_level(logging.ERROR, logger="agent_runtime.application.serve"):
            async for chunk in orch.stream_query(req):
                out.append(chunk)
        return out

    chunks = asyncio.run(_run())
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, f"校验失败应有错误帧：{chunks}"
    msg = str((errors[0].data or {}).get("message", ""))
    assert "响应元数据提供者" in msg, f"错误文案缺前缀：{msg!r}"
    assert _HostMappingRaisingOnItems.MARKER not in msg, (
        f"宿主异常原文泄漏到对外错误帧：{msg!r}"
    )
    assert any(_HostMappingRaisingOnItems.MARKER in str(r.exc_info) or
               _HostMappingRaisingOnItems.MARKER in r.getMessage()
               for r in caplog.records), (
        f"服务端日志应留原文：{[r.getMessage() for r in caplog.records]}"
    )


def test_orchestrator_query_host_error_keeps_rule_text_out_of_exception(caplog):
    """入口二 `query`：`ExecutionFailed` 的文案不含宿主原文（案例 57）。"""
    orch = _host_error_handler()
    with caplog.at_level(logging.ERROR, logger="agent_runtime.application.serve"):
        with pytest.raises(ExecutionFailed) as ei:
            asyncio.run(orch.query(ServeRequest.of_text("x", conversation_id="c-host-leak-2")))
    assert "响应元数据提供者" in str(ei.value), f"异常文案缺前缀：{ei.value}"
    assert _HostMappingRaisingOnItems.MARKER not in str(ei.value), (
        f"宿主异常原文泄漏到 ExecutionFailed：{ei.value}"
    )
    assert any(_HostMappingRaisingOnItems.MARKER in str(r.exc_info) or
               _HostMappingRaisingOnItems.MARKER in r.getMessage()
               for r in caplog.records), "服务端日志应留原文"


# ── 编排层校验（详设 §4.2）────────────────────────────────────────────────


def _check_bad_value(idx: int, bad_val) -> None:
    """单个坏值：产错误帧、无完成帧、回调未调。"""

    class _BadHandler:

        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata({"k": bad_val})

    orch = ServeOrchestrator(_BadHandler())  # type: ignore[arg-type]
    req = ServeRequest.of_text("x", conversation_id=f"c{idx}")

    async def _run():
        _results = []
        _cb = []
        async for _chunk in orch.stream_query(req, on_response_metadata=_cb.append):
            _results.append(_chunk)
        return _results, _cb

    results, cb = asyncio.run(_run())
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert len(error_frames) >= 1, f"bad[{idx}]={bad_val}: 应有错误帧"
    completion_frames = [c for c in results if c.is_completion]
    assert not completion_frames, f"bad[{idx}]={bad_val}: 不应有完成帧"
    assert not cb, f"bad[{idx}]={bad_val}: 回调不应调"


def test_validation_at_orchestrator_rejects_bad_values():
    """参数化校验：多种坏值都产错误帧、无完成帧、回调未调。"""
    _bad_values = [
        float("nan"),
        float("inf"),
        float("-inf"),
        {"a": float("nan")},
    ]
    for i, v in enumerate(_bad_values):
        _check_bad_value(i, v)


def test_validation_at_orchestrator_passes_2_54():
    """2**54 能无损转为双精度：正常通过、回调一次。"""

    class _GoodHandler:

        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata({"ok": 2**54})

    orch = ServeOrchestrator(_GoodHandler())  # type: ignore[arg-type]
    req = ServeRequest.of_text("x", conversation_id="c1")

    async def go():
        results = []
        callback_called = []
        async for chunk in orch.stream_query(req, on_response_metadata=callback_called.append):
            results.append(chunk)
        return results, callback_called

    results, cb = asyncio.run(go())
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert not error_frames, f"不应有错误帧: {error_frames}"
    assert len(cb) == 1, f"应回调一次: {cb}"
    assert cb[0].get("ok") == 2**54, f"2**54 应保留: {cb[0]}"


def test_validation_error_sets_local_error_seen():
    """续跑路径尾帧校验失败：局部 error_seen=True → 影子不删（complete_resume 未调）、中断不放。

    M-D 变异（删掉 serve.py 新分支里的局部 error_seen=True）即转红。
    """

    class _RecordBatch:
        """记录 complete_resume 调用的批次替身。"""

        def __init__(self):
            self.complete_resume_calls = []

        async def complete_resume(self, parent_task_id, agent_id, tool_call_ids):
            self.complete_resume_calls.append(parent_task_id)

        async def claim_callback(self, tool_call_id, member_task_id):
            return False

        async def release_wait_point(self, parent_task_id, agent_id, tool_call_ids):
            pass

    class _BadResumeHandler:
        agent_id = "test"

        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata({"bad": float("nan")})

    batch = _RecordBatch()
    orch = ServeOrchestrator(_BadResumeHandler(), batch_runner=batch)
    req = ServeRequest.of_text("x", conversation_id="resume-err")

    results = []

    async def go():
        from types import SimpleNamespace
        handle = SimpleNamespace(cancelled=False, conversation_id="resume-err")
        async for chunk in orch._relay(req, handle, resumed_batch=("tc-1",)):
            results.append(chunk)

    asyncio.run(go())
    # 错误帧产出
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert len(error_frames) >= 1, f"应有错误帧: {[c.type for c in results]}"
    # 无完成帧
    completion_frames = [c for c in results if c.is_completion]
    assert not completion_frames, "校验失败不应有完成帧"
    # 影子不删：complete_resume 未调
    assert not batch.complete_resume_calls, f"error_seen 时 complete_resume 不应调: {batch.complete_resume_calls}"


def test_host_metadata_error_sets_local_error_seen():
    """续跑路径上宿主遍历异常也要置局部 error_seen：影子不删（complete_resume 未调）。

    与 `test_validation_error_sets_local_error_seen` 同形，区别只在失败原因：那条是规则违规
    （值不合格），这条是**遍历宿主对象时宿主自己抛异常**（详设案例 57 那条分支）。
    主控预跑发现：删掉这条分支里的 `error_seen = True`，全套单测仍全绿——没有用例守它，
    于是这条分支会把「取值异常」当成正常完成往下走：续跑影子被删、中断放行。
    变异（删掉宿主异常分支里的 `error_seen = True`）⇒ 本用例转红。
    """

    class _RecordBatch:

        def __init__(self):
            self.complete_resume_calls = []

        async def complete_resume(self, parent_task_id, agent_id, tool_call_ids):
            self.complete_resume_calls.append(parent_task_id)

        async def claim_callback(self, tool_call_id, member_task_id):
            return False

        async def release_wait_point(self, parent_task_id, agent_id, tool_call_ids):
            pass

    class _HostErrorResumeHandler:

        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield QueryChunk.of_response_metadata({"nested": _HostMappingRaisingOnItems()})

    batch = _RecordBatch()
    orch = ServeOrchestrator(_HostErrorResumeHandler(), batch_runner=batch)  # type: ignore[arg-type]
    req = ServeRequest.of_text("x", conversation_id="resume-host-err")

    results: list[QueryChunk] = []

    async def go():
        from types import SimpleNamespace
        handle = SimpleNamespace(cancelled=False, conversation_id="resume-host-err")
        async for chunk in orch._relay(req, handle, resumed_batch=("tc-1",)):
            results.append(chunk)

    asyncio.run(go())
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert len(error_frames) >= 1, f"取值异常应有错误帧：{[c.type for c in results]}"
    assert "响应元数据提供者" in str((error_frames[0].data or {}).get("message", "")), (
        f"错误文案应是固定文案：{error_frames[0]}"
    )
    assert not [c for c in results if c.is_completion], "取值异常不应有完成帧"
    assert not batch.complete_resume_calls, (
        f"取值异常时续跑影子不得删除（complete_resume 不应调）：{batch.complete_resume_calls}"
    )


class _TopLevelRaisingOnIter(UserDict):
    """宿主给的**顶层**映射：`dict(它)` 会走 `keys()`→`__iter__`，那里抛含标记串的异常。

    与 `_HostMappingRaisingOnItems`（嵌套层抛错）的区别正是镜像评审 3351d38e9 严重项一：
    顶层取值发生在 `meta = result.response_metadata` 那一行，写在保护块**外**，
    于是绕过错误帧转换——异常直接逸出编排层。
    """

    MARKER = "TOPLEVEL-HOST-MARKER-token-9f3c"

    def __iter__(self):  # type: ignore[override]
        raise ValueError(self.MARKER)


def _tail_frame_holding_host_mapping(mapping):
    """造一张尾帧，载荷里**直接**放宿主映射（不经 `of_response_metadata` 的顶层复制）。

    这就是检视员 `probe_outputs.py` 的样例形状（`ResponseMetadataPayload(metadata=TopMap)`）：
    「取值」那一步才会去遍历宿主对象。`QueryChunk.of_response_metadata` 在成帧时先复制顶层，
    那条路径上的宿主遍历发生在提供者自己的代码里——本轮同类扫描把它单列结论。
    """
    from agent_runtime.domain.result import ResponseMetadataPayload

    return QueryChunk(
        type=QueryChunk.TYPE_CHUNK,
        data={
            "event_type": QueryChunk.EVENT_RESPONSE_METADATA,
            "content": "",
            "response_metadata": ResponseMetadataPayload(mapping),
        },
    )


def _top_level_host_error_handler():
    class _Handler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield _tail_frame_holding_host_mapping(_TopLevelRaisingOnIter({"k": "v"}))

    return ServeOrchestrator(_Handler())  # type: ignore[arg-type]


def test_orchestrator_top_level_metadata_read_is_inside_the_guard(caplog):
    """顶层尾帧取值的宿主异常走同一条保护：不出裸异常、错误帧不含原文、日志留原文。

    四个对外表现各钉一次（详设案例 57 的同类，落点换成取值那一行）：
    ① `stream_query` **不抛异常**而是产错误帧——检视员探针里 `SendMessage` 回 `-32603`
      就是因为异常逸出了编排层，JSON-RPC 层只能按内部错误兜底，这条断言钉的就是它；
    ② 错误帧文案是固定文案，不含宿主原文；
    ③ `query` 抛的是 `ExecutionFailed`（固定文案），不是宿主的 `ValueError`；
    ④ 服务端日志里有原文。
    """
    orch = _top_level_host_error_handler()
    req = ServeRequest.of_text("x", conversation_id="c-top-leak")

    async def _stream():
        out = []
        with caplog.at_level(logging.ERROR, logger="agent_runtime.application.serve"):
            async for chunk in orch.stream_query(req):
                out.append(chunk)
        return out

    chunks = asyncio.run(_stream())  # ① 不抛异常（抛了这里就红）
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, f"应有错误帧：{chunks}"
    msg = str((errors[0].data or {}).get("message", ""))
    assert msg == "响应元数据提供者：取值异常", f"文案不是固定文案：{msg!r}"
    assert _TopLevelRaisingOnIter.MARKER not in msg, f"对外文案含宿主原文：{msg!r}"

    with caplog.at_level(logging.ERROR, logger="agent_runtime.application.serve"):
        with pytest.raises(ExecutionFailed) as ei:
            asyncio.run(orch.query(ServeRequest.of_text("x", conversation_id="c-top-leak-2")))
    assert not isinstance(ei.value.__cause__, ValueError) or (
        _TopLevelRaisingOnIter.MARKER not in str(ei.value)
    ), f"宿主原文经 query 外泄：{ei.value}"
    assert _TopLevelRaisingOnIter.MARKER not in str(ei.value), f"异常文案含宿主原文：{ei.value}"
    assert any(_TopLevelRaisingOnIter.MARKER in str(r.exc_info) or
               _TopLevelRaisingOnIter.MARKER in r.getMessage()
               for r in caplog.records), "服务端日志应留原文"


def test_response_metadata_accessor_is_a_deep_copy():
    """尾帧访问器给的是深拷贝：改嵌套层不得改到原帧（镜像评审 3351d38e9 警告二）。

    改前只有顶层是新的（`dict(payload.metadata)`），嵌套容器仍与原帧共引用。
    """
    frame = QueryChunk.of_response_metadata({"nested": {"value": 1}, "top": 1})

    got = frame.response_metadata
    assert got is not None
    got["nested"]["value"] = 99
    got["top"] = 2

    original = frame.data["response_metadata"].metadata
    assert original["nested"]["value"] == 1, (
        f"改访问器结果的嵌套层改到了原帧：{original}"
    )
    assert original["top"] == 1, f"顶层也应是副本（改副本不波及原帧）：{original}"


def test_response_metadata_accessor_normalizes_read_only_nested_mapping():
    """尾帧访问器把只读嵌套映射归一成普通容器，不再抛 `TypeError`（镜像评审 262e23ddb 较重项二）。

    改前访问器是 `copy.deepcopy(dict(payload.metadata))`：`of_response_metadata` 只顶层
    `dict(...)` 不改嵌套，嵌套是只读 `MappingProxyType` 的合法尾帧会被 `deepcopy` 抛
    `TypeError: cannot pickle 'mappingproxy' object`——成功执行转失败。改用递归复制后：
    不抛、嵌套归一成普通 `dict`、与原帧不同身、改返回值的嵌套层不波及原帧。
    """
    from types import MappingProxyType

    meta = {"trace": MappingProxyType({"hops": 2}), "items": [MappingProxyType({"x": 1})]}
    frame = QueryChunk.of_response_metadata(meta)

    got = frame.response_metadata  # 改前这行抛 TypeError
    assert got is not None
    # 嵌套只读映射归一成普通 dict（不是 mappingproxy）
    assert isinstance(got["trace"], dict), f"嵌套映射应归一成 dict：{type(got['trace'])}"
    assert got["trace"] == {"hops": 2}
    assert isinstance(got["items"][0], dict), f"列表内只读映射应归一成 dict：{type(got['items'][0])}"
    # 与原帧不同身；改返回值的嵌套层不波及原帧
    got["trace"]["hops"] = 99
    original = frame.data["response_metadata"].metadata
    assert original["trace"]["hops"] == 2, f"改访问器结果的嵌套层改到了原帧：{original}"


def test_accessor_mutation_does_not_change_delivered_metadata():
    """回调收到的那份改了嵌套层，也不该回灌到原帧（同一条警告的编排层一面）。

    编排器把收集盒的内容交回调（`on_response_metadata`），宿主在回调里改自己拿到的映射
    是正常用法；改完不应波及运行时留着对外导出的那份。
    """
    frame = QueryChunk.of_response_metadata({"nested": {"value": 1}})
    delivered: list[dict] = []

    class _Handler:
        async def stream_query(self, request):
            yield QueryChunk.of_chunk({"text": "answer"})
            yield frame

    orch = ServeOrchestrator(_Handler())  # type: ignore[arg-type]

    def _cb(meta: dict) -> None:
        delivered.append(meta)
        meta["nested"]["value"] = 99  # 宿主在回调里改自己拿到的那份

    async def _run():
        async for _ in orch.stream_query(
            ServeRequest.of_text("x", conversation_id="c-deep-1"),
            on_response_metadata=_cb,
        ):
            pass

    asyncio.run(_run())
    assert delivered and delivered[0]["nested"]["value"] == 99, f"回调应收到副本：{delivered}"
    # 回调拿到的是副本（上一行断言），原帧上那份仍是原值；对外导出那份本用例没有单独断言
    assert frame.data["response_metadata"].metadata["nested"]["value"] == 1


class _NoAcloseIterator:
    """只有 __aiter__/__anext__、无 aclose 的异步迭代器类。"""

    def __init__(self, chunks):
        self._chunks = list(chunks)
        self._idx = 0

    def __aiter__(self):
        return self

    async def __anext__(self):
        if self._idx >= len(self._chunks):
            raise StopAsyncIteration
        c = self._chunks[self._idx]
        self._idx += 1
        return c


@pytest.mark.anyio


async def test_handler_no_aclose_iterator_completes_successfully():
    """A1：处理器返回无 aclose 的迭代器类时，经 ServeOrchestrator.stream_query 正常耗尽。

    变异（换回无条件 aclosing）必须红：aclosing 对无 aclose 的对象会在退出时抛 AttributeError。
    """

    chunks = [
        QueryChunk.of_chunk({"text": "hello"}),
        QueryChunk.of_completion({"content": "world"}),
    ]

    class _Handler:
        @staticmethod

        def stream_query(ctx):
            return _NoAcloseIterator(chunks)

    orch = ServeOrchestrator(handler=_Handler())
    ctx = ServeRequest(conversation_id="conv-a1")
    results = []
    async for chunk in orch.stream_query(ctx):
        results.append(chunk)
    assert len(results) == 2, f"应产出 2 帧: {len(results)}"
    # 没有错误帧
    assert not any(c.type == QueryChunk.TYPE_ERROR for c in results)


def test_k2_query_success_path_close_failure_keeps_success(caplog):
    """成功路径 query：源流关闭异常只记警告，不改变请求结果（2026-10-22 主控裁定，Committer 检视严重项三）。

    S4 之后的老行为：close 异常被包装、翻成错误帧，成功请求变失败。
    主控裁定废止了这一条：流已正常走完时关闭失败不改变结果（存量在关闭失败时仍成功，§1.2 兼容承诺），
    异常带 `exc_info` 只进日志、宿主原文不外发。
    变异：把 `_closing_if_possible` 的 `main_exc is None` 分支改回抛关闭异常（`raise RuntimeError(...) from close_exc`）即红。
    """

    class _CloseFailingStream:

        def __init__(self, frames):
            self._it = iter(frames)

        def __aiter__(self):
            return self

        async def __anext__(self):
            try:
                return next(self._it)
            except StopIteration:
                raise StopAsyncIteration from None

        async def aclose(self):
            raise RuntimeError("关闭失败：内部地址 10.0.0.1:8080 凭据 secret")

    class _Handler:
        agent_id = "a"

        def __init__(self, frames):
            self._frames = frames

        def stream_query(self, request):
            return _CloseFailingStream(self._frames)

    orch = ServeOrchestrator(_Handler([QueryChunk.of_final_answer("答")]))
    with caplog.at_level(logging.WARNING):
        response = asyncio.run(orch.query(ServeRequest.of_text("q", conversation_id="c")))
    assert response.result == "答", response
    # 宿主原文不外发（只进日志）
    internal_address = str(ipaddress.IPv4Address(bytes((10, 0, 0, 1))))
    assert internal_address not in str(response) and "secret" not in str(response), str(response)
    assert any("关闭" in record.getMessage() for record in caplog.records), [
        record.getMessage() for record in caplog.records
    ]


def test_k2_query_error_path_close_failure_keeps_main_error():
    """错误路径 query：主流程已抛时关闭失败只挂备注，主异常照旧外抛、关闭异常原文不外发。

    与成功路径相反：主流程本就失败，`handle_stream_close_failure` 保留主异常、把关闭异常记成
    `add_note`（详设 §4.4 错误帧口径）。这条守的是「错误帧那一支」——`skillhub` 的出站流关闭失败
    仍走 `handle_stream_close_failure`，该分支不可删（2026-10-22 主控裁定给第 113 条补判据）。
    变异：把 `_closing_if_possible` 错误分支的 `handle_stream_close_failure(close_exc, main_exc)`
    改成 `raise close_exc`，抛出的就成了关闭异常、主流程失败被吞，本用例转红。
    """

    class _MainFailingStream:

        def __init__(self):
            self._yielded = False

        def __aiter__(self):
            return self

        async def __anext__(self):
            if not self._yielded:
                self._yielded = True
                return QueryChunk.of_final_answer("先给一帧")
            raise RuntimeError("主流程失败")

        async def aclose(self):
            raise RuntimeError("关闭失败：内部地址 10.0.0.1:8080 凭据 secret")

    class _Handler:
        agent_id = "a"

        @staticmethod
        def stream_query(request):
            return _MainFailingStream()

    orch = ServeOrchestrator(_Handler())
    with pytest.raises(RuntimeError) as caught:
        asyncio.run(orch.query(ServeRequest.of_text("q", conversation_id="c")))
    assert "主流程失败" in str(caught.value), caught.value
    # 关闭异常原文不外发，只作为备注挂在主异常上
    internal_address = str(ipaddress.IPv4Address(bytes((10, 0, 0, 1))))
    assert internal_address not in str(caught.value) and "secret" not in str(caught.value), caught.value
    assert any("关闭源流时又抛出" in note for note in getattr(caught.value, "__notes__", [])), getattr(
        caught.value, "__notes__", []
    )


def test_k2_stream_query_success_path_close_failure_keeps_success(caplog):
    """成功路径 stream_query：源流关闭异常只记警告，流照常用正常帧收尾、不产错误帧。

    2026-10-22 主控裁定（Committer 检视严重项三）废止了「成功路径关闭失败 → 失败终态」的旧口径。
    变异：把 `_closing_if_possible` 的 `main_exc is None` 分支改回抛关闭异常（`raise RuntimeError(...) from close_exc`）即红。
    """

    class _CloseFailingStream:

        def __init__(self, frames):
            self._it = iter(frames)

        def __aiter__(self):
            return self

        async def __anext__(self):
            try:
                return next(self._it)
            except StopIteration:
                raise StopAsyncIteration from None

        async def aclose(self):
            raise RuntimeError("关闭失败：内部地址 10.0.0.1:8080 凭据 secret")

    class _Handler:
        agent_id = "a"

        def __init__(self, frames):
            self._frames = frames

        def stream_query(self, request):
            return _CloseFailingStream(self._frames)

    orch = ServeOrchestrator(_Handler([QueryChunk.of_final_answer("答")]))

    async def go():
        results = []
        async for chunk in orch.stream_query(ServeRequest.of_text("q", conversation_id="c")):
            results.append(chunk)
        return results

    with caplog.at_level(logging.WARNING):
        results = asyncio.run(go())
    # 流照常用正常帧收尾：没有错误帧、宿主原文不外发、日志里有警告
    assert [c for c in results if c.type == QueryChunk.TYPE_ERROR] == [], f"不应有错误帧：{results!r}"
    assert results and results[-1].content == "答", results
    internal_address = str(ipaddress.IPv4Address(bytes((10, 0, 0, 1))))
    assert all(internal_address not in str(c) and "secret" not in str(c) for c in results), results
    assert any("关闭" in record.getMessage() for record in caplog.records), [
        record.getMessage() for record in caplog.records
    ]


def test_k2_query_error_path_keeps_main_exception_with_note():
    """K2: 错误路径 query，主异常保留且关闭失败记 add_note。

    变异：还原 GeneratorExit 分支（isinstance 检查去掉）即红。
    """

    class _CloseFailingStream:

        def __init__(self, frames):
            self._it = iter(frames)

        def __aiter__(self):
            return self

        async def __anext__(self):
            try:
                return next(self._it)
            except StopIteration:
                raise StopAsyncIteration from None

        async def aclose(self):
            raise RuntimeError("关闭失败")

    class _Handler:
        agent_id = "a"

        def __init__(self, frames):
            self._frames = frames

        def stream_query(self, request):
            return _CloseFailingStream(self._frames)

    orch = ServeOrchestrator(_Handler([QueryChunk.of_error("boom")]))
    with pytest.raises(ExecutionFailed) as ei:
        asyncio.run(orch.query(ServeRequest.of_text("q", conversation_id="c")))
    notes = getattr(ei.value, "__notes__", [])
    assert any("关闭源流时又抛出 RuntimeError" in n for n in notes), notes


@pytest.mark.anyio
async def test_s4_source_stream_close_failure_keeps_success(caplog):
    # 2026-10-22 主控裁定（Committer 检视严重项三）：流已正常走完时关闭失败只记警告，
    # 不产错误帧、不把成功请求改成失败；宿主原文只进日志。
    # 变异：把 _closing_if_possible 的 main_exc is None 分支改回抛关闭异常（raise RuntimeError(...) from close_exc）即红。
    class _CloseFailingStream:

        def __init__(self, frames):
            self._it = iter(frames)

        def __aiter__(self):
            return self

        async def __anext__(self):
            try:
                return next(self._it)
            except StopIteration:
                raise StopAsyncIteration from None

        async def aclose(self):
            raise RuntimeError("宿主原文：内部地址 10.0.0.1:8080 凭据 secret")

    class _Handler:
        agent_id = "a"

        def __init__(self, frames):
            self._frames = frames

        def stream_query(self, request):
            return _CloseFailingStream(self._frames)

    orch = ServeOrchestrator(_Handler([QueryChunk.of_final_answer("答")]))
    with caplog.at_level(logging.WARNING):
        results = []
        async for chunk in orch.stream_query(ServeRequest(conversation_id="c")):
            results.append(chunk)
    assert [c for c in results if c.type == QueryChunk.TYPE_ERROR] == [], f"不应有错误帧：{results!r}"
    internal_address = str(ipaddress.IPv4Address(bytes((10, 0, 0, 1))))
    assert all(internal_address not in str(c) and "secret" not in str(c) for c in results), results
    assert any("关闭" in record.getMessage() for record in caplog.records), [
        record.getMessage() for record in caplog.records
    ]


@pytest.mark.anyio
async def test_s4c_cancel_path_close_failure_no_error_frame():
    # S4c：取消路径（handle.cancelled）+ aclose 抛错 → 无错误帧、不抛、宿主原文只进日志。
    # 用户取消后任务不应被报失败（chunk_mapper 映射 FAILED 终态违反终态纪律）。
    # 变异：去掉取消分支（handle.cancelled 检查）→ 该用例红（取消时产错误帧）。
    class _CloseFailingStream:

        def __init__(self, frames):
            self._it = iter(frames)

        def __aiter__(self):
            return self

        async def __anext__(self):
            try:
                return next(self._it)
            except StopIteration:
                raise StopAsyncIteration from None

        async def aclose(self):
            raise RuntimeError("宿主原文：内部地址 10.0.0.1:8080 凭据 secret")

    class _Handler:
        agent_id = "a"

        def __init__(self, frames):
            self._frames = frames

        def stream_query(self, request):
            return _CloseFailingStream(self._frames)

    orch = ServeOrchestrator(_Handler([QueryChunk.of_final_answer("答")]))
    from types import SimpleNamespace

    handle = SimpleNamespace(cancelled=True, conversation_id="c")
    results = []
    async for chunk in orch._relay(ServeRequest(conversation_id="c"), handle):
        results.append(chunk)
    # 取消路径：无错误帧（只记日志）、宿主原文不外发
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert not error_frames, f"取消路径不应有错误帧：{results!r}"
    internal_address = str(ipaddress.IPv4Address(bytes((10, 0, 0, 1))))
    for c in results:
        assert internal_address not in str(c) and "secret" not in str(c), f"宿主原文外发：{c!r}"


class _S6Batch:
    """记录 run_batch 调用的批次替身。"""

    def __init__(self):
        self.calls = 0
        self.complete_resume_calls = []

    async def run_batch(self, delegations, **_kw):
        self.calls += 1
        return {
            d.tool_call_id: MemberOutcome(tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="远端结果")
            for d in delegations
        }

    async def complete_resume(self, parent_task_id, agent_id, tool_call_ids):
        self.complete_resume_calls = getattr(self, 'complete_resume_calls', [])
        self.complete_resume_calls.append(parent_task_id)

    async def claim_callback(self, tool_call_id, member_task_id):
        return False

    async def release_wait_point(self, parent_task_id, agent_id, tool_call_ids):
        pass


@pytest.mark.anyio
async def test_s6_no_dispatch_after_metadata_error():
    # S6-A：元数据失败（resp_meta_failed）后不派发委派。
    # 注入 _S6Batch；gen 先 yield delegation、尾帧 yield of_response_metadata 且值为校验违规。
    # 断言有错误帧（含位置）、batch.calls == 0、零 node 帧。
    # 变异 S6a：删 `or resp_meta_failed` → 本用例红。
    class _Handler:
        agent_id = "a"

        @staticmethod
        def stream_query(request):
            async def gen():
                yield QueryChunk.of_interrupt(
                    delegation=RemoteDelegation(tool_call_id="tc-1", agent_id="sub-1"),
                )
                # NaN → 通用校验拒绝（数值必须有限）
                yield QueryChunk.of_response_metadata({"bad": float("nan")})
            return gen()

    batch = _S6Batch()
    orch = ServeOrchestrator(_Handler(), batch_runner=batch)
    from types import SimpleNamespace

    handle = SimpleNamespace(cancelled=False, conversation_id="c-s6a")
    results = []
    async for chunk in orch._relay(ServeRequest(conversation_id="c-s6a"), handle):
        results.append(chunk)
    # 有错误帧（校验违规，含前缀+位置；详设 §8「所有入口」错误文案以「响应元数据提供者：」开头）
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert error_frames, f"应有错误帧：{results!r}"
    assert any(
        "响应元数据提供者：响应元数据的数值必须有限" in str(c)
        for c in error_frames
    ), f"应含前缀+校验位置：{error_frames!r}"
    # 批派发为空
    assert batch.calls == 0, f"不应派发批次：calls={batch.calls}"
    # 无 node_start/node_end
    for c in results:
        assert "node_start" not in str(c), f"不应有 node_start：{c!r}"
        assert "node_end" not in str(c), f"不应有 node_end：{c!r}"


@pytest.mark.anyio
async def test_s6_dispatch_after_normal_error_frame():
    # S6-B：普通错误帧（handler 异常翻译）后仍派发委派（钉住边界防退回 error_seen）。
    # 注入 _S6Batch；首轮 delegation + of_error，续轮终答。
    # 断言 batch.calls == 1、handler.resumes == 1、错误帧仍在。
    # 变异 S6b：在普通错误帧分支也置 resp_meta_failed → 本用例红。
    class _Handler:
        agent_id = "a"

        def __init__(self):
            self.resumes = 0

        def stream_query(self, request):
            async def gen():
                if request.is_resume:
                    self.resumes += 1
                    yield QueryChunk.of_final_answer("续答")
                    return
                yield QueryChunk.of_error("本地出错", code="E1")
                yield QueryChunk.of_interrupt(
                    delegation=RemoteDelegation(tool_call_id="c1", agent_id="w"),
                )
            return gen()

    handler = _Handler()
    batch = _S6Batch()
    orch = ServeOrchestrator(handler, batch_runner=batch)
    from types import SimpleNamespace

    handle = SimpleNamespace(cancelled=False, conversation_id="c-s6b")
    results = []
    async for chunk in orch._relay(ServeRequest(conversation_id="c-s6b"), handle):
        results.append(chunk)
    # 批派发 + 续跑 + 完成
    assert batch.calls == 1, f"应派发批次：calls={batch.calls}"
    assert handler.resumes == 1, f"应续跑：resumes={handler.resumes}"
    assert len(batch.complete_resume_calls) == 1, f"应 complete_resume：{batch.complete_resume_calls}"
    # 错误帧仍在
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert error_frames, f"应有错误帧：{results!r}"


# ── 整改批 1：SkillHub 关流异常在真实边界（lead-0255）─────────────────────


class _CloseFailingInnerStream:
    """正常产出正文、耗尽后 aclose() 抛 RuntimeError 的自定义 AsyncIterator。"""

    def __init__(self, frames: list):
        self._frames = list(frames)
        self._it = iter(self._frames)
        self.closed = False

    def __aiter__(self):
        return self

    async def __anext__(self) -> QueryChunk:
        try:
            return next(self._it)
        except StopIteration:
            raise StopAsyncIteration from None

    async def aclose(self) -> None:
        self.closed = True
        raise RuntimeError("内层关流失败：凭据 sk-internal-12345")


class _SkillHubInnerHandler:
    """内层处理器：返回 _CloseFailingInnerStream。"""

    agent_id = "skill-inner"

    def __init__(self, frames: list):
        self._frames = frames
        self.stream: _CloseFailingInnerStream | None = None

    def stream_query(self, request):
        self.stream = _CloseFailingInnerStream(self._frames)
        return self.stream

    async def query(self, request):
        raise NotImplementedError

    @staticmethod
    def is_healthy() -> bool:
        return True

    priority = 0

    async def start(self) -> None:
        pass

    async def stop(self) -> None:
        pass

    async def clear_session(self, conversation_id: str) -> None:
        pass


class _NoopCoordinator:
    """SkillHub 协调器空实现（移交恒成功）。"""

    verified_paths: tuple = ()
    retry_active: bool = False

    async def hand_over(self, target):
        pass

    async def refetch(self) -> None:
        pass

    async def start(self) -> None:
        pass

    async def stop(self) -> None:
        pass


def _make_plain_app(frames: list):
    """对照组：不套 SkillHub，直接内层 + create_a2a_app。"""
    from a2a.server.tasks import InMemoryTaskStore

    from agent_runtime.bootstrap.a2a_app import create_a2a_app

    inner = _SkillHubInnerHandler(frames)
    app = create_a2a_app(inner, name="PlainTest", task_store=InMemoryTaskStore())
    return app, inner


def test_skillhub_early_close_aclose_failure_no_error_frame():
    """skillhub-C（全量检视）：提前关闭（GeneratorExit）+ 内层 aclose 失败 → 只记警告、
    GeneratorExit 照原样传播，关闭中不另产帧
    （不触发「async generator ignored GeneratorExit」）。

    变异：把 skillhub handler 的 finally GeneratorExit 分支还原成
    抛关闭失败异常（候选变异 `raise RuntimeError(...) from close_exc`）即红（aclose 抛出异常）。
    """
    from agent_runtime.adapters.outbound.skillhub.handler import SkillHubProxyHandler

    frames = [QueryChunk.of_final_answer("正常正文")]
    inner = _SkillHubInnerHandler(frames)
    handler = SkillHubProxyHandler(inner=inner, coordinator=_NoopCoordinator())  # type: ignore[arg-type]

    async def _run():
        gen = handler.stream_query(object())
        await gen.__anext__()  # 取首帧
        await gen.aclose()  # 提前关闭：GeneratorExit 照原样传播
        return inner.stream is not None and inner.stream.closed

    closed = asyncio.run(_run())
    # 内层 aclose 确实被调用（关闭逻辑跑了），且未抛异常（GeneratorExit 照原样传播）
    assert closed, "内层流的 aclose 应被调用且未把 GeneratorExit 转成其它异常"


async def test_w1_a_raising_metadata_callback_does_not_turn_a_finished_request_into_an_error(caplog) -> None:
    """!865 检视警告：宿主的 `on_response_metadata` 回调抛错时，已走完的请求不得在消费方最后一次取帧处
    冒出异常；记一条警告。与本仓 `on_request_done` 的处置同法（捕获、记警告带堆栈、不掩盖请求结果；
    宿主原文只进服务端日志）。上游此处没有宿主回调。修前异常从 `stream_query` 的最后一次 `__anext__` 逸出。
    """
    handler = _ScriptedHandler([[_content("正文"), _tail({"a": 1})]])
    orch = ServeOrchestrator(handler)

    def boom(meta: dict[str, Any]) -> None:
        raise RuntimeError("host callback failed: secret-xyz")

    seen = []
    with caplog.at_level(logging.WARNING):
        async for chunk in orch.stream_query(_request("conv-w1"), on_response_metadata=boom):
            seen.append(chunk)
    assert len(seen) == 1 and not seen[0].is_response_metadata
    assert any("on_response_metadata 异常（已忽略，不掩盖请求结果）" in r.getMessage()
               for r in caplog.records), "回调抛错没有记警告"
