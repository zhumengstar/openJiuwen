# coding: utf-8
"""A2A 执行器的取消帧分派（Feat-DFX-003b §4.2.2 第 5 行，判据 T07/T09/T85）。

判据对象：`A2AAgentExecutor._execute` 主循环里**新增**的 `cancel` 分支——它排在中断、
内容帧、远端输出与 `else` 之前，动作与客户端 `CancelTask` 同一份（`_land_cancel`）。

**期望值只从详设取**（§4.2.2 第 5 行）：「`cancel`：置取消标志；`await
orchestrator.cancel_active(会话标识, reason=InterruptReason.USER_REQUEST)`（显式写出理由）；
入队 `canceled_status_event`；记 `emitted_terminal`；此后的帧全部排空忽略；等待点不再发；
尾部不补 `COMPLETED`」。

**为什么拦截点必须在映射件之前**（同节第 2 行）：`chunk_mapper.result_to_status_event`
只认错误与中断、对取消帧返回空，落到 `else` 分支等于这一帧被静默丢弃，流结束后再补
一个 `COMPLETED`——取消在生产上表现为「跑完了」。

**这组判据必须能红**：删掉 cancel 分支（Task 落完成态）、把 `continue` 去掉
（取消后的帧仍被投影）、不调 `_land_cancel`（不入队取消事件、不通知编排层）。
"""
from __future__ import annotations

import asyncio
from typing import Any, cast

from a2a.types import TaskArtifactUpdateEvent, TaskStatusUpdateEvent
from a2a.types.a2a_pb2 import (
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
)

from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler, FakeRequestContext, RecordingEventQueue


def _context(*, task_id: str = "task-1", context_id: str = "conv-1") -> FakeRequestContext:
    return FakeRequestContext(user_input="查余额", task_id=task_id, context_id=context_id)


class _Stream(ConformingHandler):
    agent_id = "agent-x"
    priority = 0

    def __init__(self, chunks) -> None:  # noqa: ANN001
        super().__init__()
        self.chunks = list(chunks)

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        for chunk in self.chunks:
            yield chunk

    async def start(self):
        return None

    async def stop(self):
        return None


class _RecordingOrchestrator(ServeOrchestrator):
    def __init__(self, handler) -> None:  # noqa: ANN001
        super().__init__(handler)
        self.cancel_calls: list[tuple] = []

    async def cancel_active(self, conversation_id, *, reason=None):  # noqa: ANN001, ANN201
        self.cancel_calls.append((conversation_id, reason))
        return await super().cancel_active(conversation_id, reason=reason)


def _run(chunks):
    handler = _Stream(chunks)
    orchestrator = _RecordingOrchestrator(handler)
    executor = A2AAgentExecutor(orchestrator)
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(_context(), queue))
    return queue, orchestrator


def _status_states(queue) -> list:  # noqa: ANN001
    return [e.status.state for e in queue.events if isinstance(e, TaskStatusUpdateEvent)]


def test_a_cancel_frame_lands_the_cancelled_terminal_state() -> None:
    """取消帧 → Task 落取消终态，且**不补** `COMPLETED`（§4.2.2 第 5 行末句）。"""
    queue, _ = _run([QueryChunk.of_final_answer("A"), QueryChunk.of_cancel("终止")])

    states = _status_states(queue)
    assert TASK_STATE_CANCELED in states, f"取消帧没有落取消终态：{states}"
    assert states[-1] == TASK_STATE_CANCELED, f"取消不是最后一个终态：{states}"
    assert TASK_STATE_COMPLETED not in states, f"取消之后仍补了完成态：{states}"


def test_a_cancel_frame_notifies_the_orchestrator_with_the_user_request_reason() -> None:
    """取消动作与客户端 `CancelTask` 同一份：通知编排层停流，理由显式写用户请求。"""
    from agent_runtime.ports.interrupt import InterruptReason

    _, orchestrator = _run([QueryChunk.of_cancel("终止")])

    assert orchestrator.cancel_calls == [("conv-1", InterruptReason.USER_REQUEST)], (
        f"取消帧没有按客户端取消的方式通知编排层：{orchestrator.cancel_calls}"
    )


class _NaiveOrchestrator:
    """不看取消标志的编排层替身：取消之后照常把余下的帧吐完。

    **为什么要这个形态**：执行器与编排层之间是端口契约，宿主可以注入别的实现
    （`A2AAgentExecutor` 的形参就是编排层而不是具体类）。本仓的 `ServeOrchestrator`
    在 `cancel_active` 之后会自己 `break`，于是「取消之后的帧」永远到不了执行器——
    那条路上执行器的排空守卫是第二道，判据抓不到它。这里注入一个「不看标志」的编排层，
    让排空守卫成为唯一一道，判据才真的钉住详设那句「此后的帧全部排空忽略」。
    """

    def __init__(self, chunks) -> None:  # noqa: ANN001
        self.chunks = list(chunks)
        self.cancel_calls: list[tuple] = []

    async def stream_query(self, _ctx, **_kwargs):  # noqa: ANN003, ANN202
        for chunk in self.chunks:
            yield chunk

    async def cancel_active(self, conversation_id, *, reason=None):  # noqa: ANN001, ANN201
        self.cancel_calls.append((conversation_id, reason))
        return 1

    async def mark_cancelled(self, _conversation_id: str) -> None:
        return None


def test_frames_after_the_cancel_frame_are_drained_and_ignored() -> None:
    """取消之后到达的帧不再投影：内容帧不出 artifact、中断不再成等待点（同节末句）。

    用「不看取消标志」的编排层替身，让执行器的排空守卫成为唯一一道（理由见该类文档串）。
    """
    orchestrator = _NaiveOrchestrator(
        [
            QueryChunk.of_cancel("终止"),
            QueryChunk.of_final_answer("迟到的终答"),
            QueryChunk.of_interrupt(content="q1?", interaction_id="n1"),
        ]
    )
    queue = RecordingEventQueue()
    asyncio.run(A2AAgentExecutor(orchestrator).execute(cast(Any, _context()), cast(Any, queue)))

    assert not [e for e in queue.events if isinstance(e, TaskArtifactUpdateEvent)], (
        "取消之后的内容帧仍被投影成 artifact"
    )
    states = _status_states(queue)
    assert TASK_STATE_INPUT_REQUIRED not in states, f"取消之后的帧仍被投影成等待点：{states}"


def test_without_a_cancel_frame_the_run_still_completes() -> None:
    """对照格：没有取消帧时照常补 `COMPLETED`——证明上几条不是「一律不完成」。"""
    queue, orchestrator = _run([QueryChunk.of_final_answer("A")])

    assert _status_states(queue)[-1] == TASK_STATE_COMPLETED
    assert orchestrator.cancel_calls == [], "正常轮次不该有取消动作"


# ── T03：同一次执行发两次取消，终态事件只有一个 ──────────────────────────


def test_two_cancel_frames_land_exactly_one_cancelled_terminal() -> None:
    """两帧取消 → 恰一条 `CANCELED` 状态事件，且没有 `COMPLETED`。

    怎样才会失败：第二帧也走一遍落态（出两条 `CANCELED`）、或落态之后又补完成态。
    """
    # 用「不看取消标志」的编排层替身：真的 `ServeOrchestrator` 在 `cancel_active` 之后
    # 自己就 `break` 了，第二帧永远到不了执行器——那样本格测不到排空守卫（理由同
    # `_NaiveOrchestrator` 的文档串）。
    orchestrator = _NaiveOrchestrator(
        [QueryChunk.of_cancel("第一次"), QueryChunk.of_cancel("第二次")]
    )
    queue = RecordingEventQueue()
    asyncio.run(A2AAgentExecutor(orchestrator).execute(cast(Any, _context()), cast(Any, queue)))

    states = _status_states(queue)
    assert states.count(TASK_STATE_CANCELED) == 1, f"取消终态事件不止一条：{states}"
    assert TASK_STATE_COMPLETED not in states, f"取消之后仍补了完成态：{states}"
    # 落态之后对编排层的「停流」通知也只发生一次：取消生效后的帧是被**排空忽略**的，
    # 不是每一帧再喊一次停。这一条让本格与「已发终态守卫」区分开——那个守卫只挡落态。
    assert len(orchestrator.cancel_calls) == 1, (
        f"对编排层的取消通知不止一次：{orchestrator.cancel_calls}"
    )


# ── T04：先收齐中断帧、后到取消帧 → 终态取消，不出等待点 ────────────────


def test_an_interrupt_collected_before_the_cancel_frame_is_not_projected() -> None:
    """中断先到、取消后到：终态取消，且**不**再发 `INPUT_REQUIRED` 等待点。

    怎样才会失败：收齐的中断在流结束处照常投影成等待点，Task 从取消态被改成要求输入。
    """
    queue, _ = _run(
        [
            QueryChunk.of_interrupt(content="要哪个城市？", interaction_id="rp-1"),
            QueryChunk.of_cancel("终止"),
        ]
    )

    states = _status_states(queue)
    assert TASK_STATE_INPUT_REQUIRED not in states, f"取消之后仍出了等待点：{states}"
    assert states[-1] == TASK_STATE_CANCELED, f"终态不是取消：{states}"


# ── T05：失败终态已发出后到取消帧 → 终态保持失败 ────────────────────────


def test_a_cancel_frame_after_a_failed_terminal_does_not_overwrite_it() -> None:
    """错误帧已落失败终态、其后到取消帧 → 终态保持 `FAILED`，不抛，记警告。

    详设 §2.3.5：取消压过尚未落盘的中断，**输给已发出的终态**。
    怎样才会失败：取消分支不看已发终态，照样入队一条 `CANCELED`——客户端按最后一个事件
    读到取消，而这一轮其实是失败的。
    """
    queue, _ = _run([QueryChunk.of_error("炸了"), QueryChunk.of_cancel("终止")])

    states = _status_states(queue)
    assert TASK_STATE_FAILED in states, f"失败终态没落：{states}"
    assert TASK_STATE_CANCELED not in states, f"取消覆盖了已发出的失败终态：{states}"
    assert states[-1] == TASK_STATE_FAILED, f"最后一个终态不是失败：{states}"


# ── T05 第二格：客户端取消与取消帧竞态，终态已先发出 → 保持先发出者、不双发 ──


class _GatedStream(ConformingHandler):
    """取消帧之后还有一个让出点（gate）的处理器流：让执行保持「在途」，好把客户端
    取消卡在取消帧已落态之后、执行收尾之前。
    """

    agent_id = "agent-x"
    priority = 0

    def __init__(self, before: list, gate, after: list) -> None:  # noqa: ANN001
        super().__init__()
        self.before = list(before)
        self.gate = gate
        self.after = list(after)

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        for chunk in self.before:
            yield chunk
        await self.gate.wait()
        for chunk in self.after:
            yield chunk

    async def start(self):
        return None

    async def stop(self):
        return None


async def _client_cancel_loses_to_the_cancel_frame() -> "RecordingEventQueue":  # noqa: ANN201
    """取消帧先落取消终态、执行仍在途（扣在 gate 上），此时客户端取消才到。

    这是详设 §2.3.5 的第二格：两条取消通道（客户端 `CancelTask` 与执行方取消帧）竞态，
    终态已先发出者生效，后到者忽略并记警告、不抛、不再落一条终态。
    """
    queue = RecordingEventQueue()
    gate = asyncio.Event()
    handler = _GatedStream(
        [QueryChunk.of_final_answer("A"), QueryChunk.of_cancel("终止")],
        gate,
        [QueryChunk.of_final_answer("迟到的终答")],
    )
    orchestrator = _RecordingOrchestrator(handler)
    executor = A2AAgentExecutor(orchestrator)
    context = _context()
    exec_task = asyncio.create_task(executor.execute(cast(Any, context), cast(Any, queue)))
    # 等执行器把取消帧落进取消终态（CANCELED 已入队）——取消帧赢了竞态。
    for _ in range(10000):
        if TASK_STATE_CANCELED in _status_states(queue):
            break
        await asyncio.sleep(0)
    # 执行仍在途（扣在 gate 上）。此刻客户端取消才到，输给已发出的取消终态。
    await executor.cancel(cast(Any, context), cast(Any, queue))
    gate.set()
    await exec_task
    return queue


def test_a_late_client_cancel_after_the_cancel_frame_keeps_exactly_one_terminal(caplog) -> None:
    """取消帧先落取消终态、其后客户端取消才到 → 终态仍只有一条 `CANCELED`，记警告、不抛。

    详设 §2.3.5 / T05 第二格。怎样才会失败：客户端取消那条路（`cancel` 端点 →
    `_land_cancel`）不看「取消终态已发出」，再入队一条 `CANCELED`——客户端按最后事件
    读到两条取消终态，或落态被重复。
    """
    import logging

    with caplog.at_level(logging.WARNING, logger="agent_runtime.adapters.inbound.a2a.executor"):
        queue = asyncio.run(_client_cancel_loses_to_the_cancel_frame())

    states = _status_states(queue)
    assert states.count(TASK_STATE_CANCELED) == 1, f"取消终态事件不止一条：{states}"
    assert TASK_STATE_FAILED not in states, f"竞态里不该出现失败终态：{states}"
    assert states[-1] == TASK_STATE_CANCELED, f"最后一个终态不是取消：{states}"
    # 后到者被忽略时记警告（详设「忽略并记警告」）：警告里要点名「终态已发出」。
    warnings = [r.message for r in caplog.records if r.levelno >= logging.WARNING]
    assert any("终态已发出" in m for m in warnings), (
        f"客户端取消输给已发终态时没有记警告：{warnings}"
    )


# ── T05 第一格补警告断言：错误帧先落失败、其后取消帧 → 记警告 ────────────


def test_a_cancel_frame_after_a_failed_terminal_logs_a_warning(caplog) -> None:
    """T05 第一格的「记警告」半格：错误帧已落失败终态、其后取消帧 → 记一条点名警告。

    既有判据只断言了状态（终态保持失败），本条补上详设要求的警告可读性。
    """
    import logging

    with caplog.at_level(logging.WARNING, logger="agent_runtime.adapters.inbound.a2a.executor"):
        queue, _ = _run([QueryChunk.of_error("炸了"), QueryChunk.of_cancel("终止")])

    assert TASK_STATE_CANCELED not in _status_states(queue), "取消覆盖了失败终态"
    warnings = [r.message for r in caplog.records if r.levelno >= logging.WARNING]
    assert any("终态已发出" in m for m in warnings), (
        f"取消帧到达时失败终态已发出却没记警告：{warnings}"
    )


class _RelayNoBreakOrchestrator:
    """B2 专用 stub 编排器：取消后中继不中断，让取消帧能到达 executor 主循环，
    验证 executor 自己的「终态已发出」守卫。

    真实编排层在 `_relay` 见到 `handle.cancelled` 即停止消费（取消帧被吞、到不了
    executor）——那是保护的另一半。本 stub 把它剥掉，隔离 executor 的守卫，防住
    「守卫只加在客户端取消路、取消帧分支不查共享标志」这种半修在本判据上全绿。
    """

    def __init__(self, handler) -> None:  # noqa: ANN001
        self.handler = handler
        self.cancel_calls: list[tuple] = []
        self._cancelled_reason = None

    def stream_query(self, ctx, *, on_cooperative_cancel=None, on_response_metadata=None):  # noqa: ANN001
        async def _wrapped():
            async for chunk in self.handler.stream_query(ctx):
                # 真实编排层在 `handle.cancelled` 时于每帧 yield 前回调 `on_cooperative_cancel`
                # （置位入口层的 `cancel_report`，使收尾不补完成态）。本 stub 镜像这一步，
                # 否则取消终态之后会被补一条 COMPLETED（`[CANCELED, COMPLETED]`）。
                if self._cancelled_reason is not None and on_cooperative_cancel is not None:
                    on_cooperative_cancel(self._cancelled_reason)
                yield chunk
        return _wrapped()

    async def cancel_active(self, conversation_id, *, reason=None) -> None:  # noqa: ANN001, ANN201
        self.cancel_calls.append((conversation_id, reason))
        if self._cancelled_reason is None:
            self._cancelled_reason = reason


async def _client_cancel_wins_over_the_later_cancel_frame() -> "RecordingEventQueue":  # noqa: ANN201
    """客户端取消先落取消终态、其后取消帧才到（T05 第二格的另一面）。

    取消帧分支的本地守卫读的是本循环的 `emitted_terminal`，客户端取消端点路落的终态
    它看不到——必须靠共享的「终态已发出」标志挡住第二条。
    """
    queue = RecordingEventQueue()
    gate = asyncio.Event()
    handler = _GatedStream(
        [],
        gate,
        [QueryChunk.of_cancel("终止"), QueryChunk.of_final_answer("取消后的终答")],
    )
    orchestrator = _RelayNoBreakOrchestrator(handler)
    executor = A2AAgentExecutor(orchestrator)
    context = _context()
    exec_task = asyncio.create_task(executor.execute(cast(Any, context), cast(Any, queue)))
    # 让执行启动、处理器进入 gate 阻塞（流尚未产出任何帧）。
    await asyncio.sleep(0)
    # 客户端取消先落取消终态（CANCELED 入队 + 置位共享标志）。
    await executor.cancel(cast(Any, context), cast(Any, queue))
    # 再放行 gate：处理器产出取消帧，取消帧分支必须被共享标志挡住、不再落一条。
    gate.set()
    await exec_task
    return queue


def test_a_client_cancel_landed_first_keeps_exactly_one_terminal_when_the_frame_arrives(caplog) -> None:
    """客户端取消先落取消终态、取消帧后到 → 终态仍只有一条 `CANCELED`，记警告、不抛。

    详设 §2.3.5 / T05 第二格的另一面（B2）。怎样才会失败：取消帧分支的守卫只看本循环
    的本地 `emitted_terminal`，看不到客户端取消端点路落的终态，于是取消帧再落一条
    `CANCELED`——终态双发。
    """
    import logging

    with caplog.at_level(logging.WARNING, logger="agent_runtime.adapters.inbound.a2a.executor"):
        queue = asyncio.run(_client_cancel_wins_over_the_later_cancel_frame())

    states = _status_states(queue)
    assert states.count(TASK_STATE_CANCELED) == 1, f"取消终态事件不止一条：{states}"
    assert states[-1] == TASK_STATE_CANCELED, f"最后一个终态不是取消：{states}"
    warnings = [r.message for r in caplog.records if r.levelno >= logging.WARNING]
    assert any("终态已发出" in m for m in warnings), (
        f"取消帧到达时终态已发出却没记警告：{warnings}"
    )


# ── T05 跨轮泄漏：无轮在跑时的取消不得残留标志、误挡下一轮 ─────────────


async def _cancel_with_no_round_running_then_next_round_cancel_frame_lands() -> tuple:  # noqa: ANN201
    """先于任何轮调 cancel()（无轮在跑、标志置位后无 execute() finally 来清），
    同会话其后的轮里取消帧仍须能落 CANCELED。

    详设 §2.3.5 / T05 的跨轮泄漏面：`cancel()` 可在任务挂在 INPUT_REQUIRED（无轮在跑）
    时被调，那次 `_land_cancel` 置位后没有 finally 来 discard，标志残留，会误挡同一会话
    下一轮的正常取消。每轮起始自清让标志真正按轮。
    """
    handler = _Stream([QueryChunk.of_cancel("终止"), QueryChunk.of_final_answer("终答")])
    orchestrator = _RecordingOrchestrator(handler)
    executor = A2AAgentExecutor(orchestrator)
    context = _context()  # context_id = "conv-1"
    pre_queue = RecordingEventQueue()
    # 无轮在跑：cancel 落 CANCELED、置位残留（没有 execute() 的 finally 来清）。
    await executor.cancel(cast(Any, context), cast(Any, pre_queue))
    # 其后的轮：取消帧仍须落 CANCELED（不被残留标志误挡）。
    round_queue = RecordingEventQueue()
    await executor.execute(cast(Any, context), cast(Any, round_queue))
    return pre_queue, round_queue


def test_a_cancel_with_no_round_running_does_not_poison_the_next_round() -> None:
    """无轮在跑时的一次取消不残留标志、不误挡同会话下一轮的取消（跨轮泄漏，详设 T05）。

    怎样才会失败：缺每轮起始自清——「无轮在跑那次」的取消置的标志残留，其后的轮里
    取消帧被共享检查误挡（不落 CANCELED），或客户端取消在 `_land_cancel` 第一道守卫
    就 early-return。
    """
    pre_queue, round_queue = asyncio.run(
        _cancel_with_no_round_running_then_next_round_cancel_frame_lands()
    )
    # 无轮在跑那次取消落了 CANCELED（既有行为）。
    assert TASK_STATE_CANCELED in _status_states(pre_queue), (
        f"无轮在跑的取消未落终态：{_status_states(pre_queue)}"
    )
    # 其后的轮里，取消帧仍落且只落一条 CANCELED（不被残留标志误挡）。
    states = _status_states(round_queue)
    assert states.count(TASK_STATE_CANCELED) == 1, (
        f"其后的轮取消帧未落终态或双发（跨轮泄漏）：{states}"
    )
