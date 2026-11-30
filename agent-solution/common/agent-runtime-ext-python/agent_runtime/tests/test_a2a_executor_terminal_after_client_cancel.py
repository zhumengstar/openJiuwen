# coding: utf-8
"""客户端取消与错误帧争终态：按协议库真实的取消次序判（Feat-DFX-003b §4.2.1 状态表「取消终态」一行、§4.2.6）。

协议库的取消入口 `ActiveTask.cancel` 先 `self._producer_task.cancel()`，再 `await self._agent_executor.cancel(...)`
（a2a-sdk `server/agent_execution/active_task.py`）：生产者（执行器的 `execute`）一被取消，消费循环在下一个
挂起点就收到 `CancelledError`，取消之后的帧根本到不了执行器。上游 `A2AAgentExecutor` 用本轮的 `decided()`
守卫挡后到的错误帧；本仓由协议库的取消次序加编排层的协作式停流达到同一结果，执行器的错误帧分支不另查标志。

判什么：

1. 客户端取消先落、错误帧后到 → 终态只有一条 `CANCELED`，不出现 `FAILED`；
2. 客户端取消先落、内容帧后到 → 取消之后不再出现内容事件；
3. 错误帧的 `FAILED` 正卡在入队（有界队列背压）时，按协议库次序取消（先取消生产者、再调执行器取消）→ 终态恰为
   一条 `CANCELED`，不会一个终态都不落；
4. 同一执行器、同一会话下两个任务：A 先落 `FAILED` 且尚未收尾，B 再出错误帧 → B 同样落 `FAILED`，不被当成
   「本轮终态已发出」吞掉、也不在流结束后被补成 `COMPLETED`；
5. 同一次执行连出两个错误帧 → 只落一条 `FAILED`，且是第一条（上游 `StreamingState.decided()`：失败之后的帧
   一律不处理）。判的是本次执行的局部状态、入队成功之后才算落定，与 3、4 两条不冲突。

来历：!881 检视 A3 一度在错误帧分支加了「入队前查共享标志、入队前置位」。那次修复只由一条直接调执行器取消、
不先取消生产者的替身用例转红，与协议库次序相反；差分检视（2026-10-24）在真实路径上复现出它引入的两处回归——
第 3 条（入队被取消打断、标志却留着，执行器取消提前返回，任务停在 `WORKING`）与第 4 条（按会话标识查共享集合，
吞掉同会话另一个任务的失败、补成完成）。修复已撤回；3、4 两条在那次修复的提交上转红，撤回后转绿。撤回之后增量镜像
又实测出第 5 条（第二个 `FAILED` 覆盖第一条的失败消息与结构化错误），改为按本次执行的局部状态挡后到的错误帧。1、2 两条
在那次修复之前就绿，守的是协议库次序加协作式停流这条既有行为。期望值来源：详设状态表与 §4.2.6「取消标志与
`emitted_terminal` 是一次 `_execute` 内的局部状态……不跨任务共享」、上游执行器的守卫，不来自实现。
"""
from __future__ import annotations

import asyncio
from typing import Any, cast

from a2a.types import TaskArtifactUpdateEvent
from a2a.types.a2a_pb2 import TASK_STATE_CANCELED, TASK_STATE_COMPLETED, TASK_STATE_FAILED

from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler, RecordingEventQueue
from agent_runtime.tests.test_a2a_executor_cancel_dispatch import (
    _context,
    _GatedStream,
    _RecordingOrchestrator,
    _run,
    _status_states,
)

_TERMINALS = (TASK_STATE_FAILED, TASK_STATE_CANCELED, TASK_STATE_COMPLETED)


async def _wait_for(pred, limit: int = 10000) -> None:  # noqa: ANN001
    for _ in range(limit):
        if pred():
            return
        await asyncio.sleep(0)
    raise AssertionError("等待条件超时")


async def _client_cancel_then(after: list) -> RecordingEventQueue:
    """执行在途（首帧已出、扣在 gate 上）时客户端取消先落终态，然后再放出 `after` 里的帧。"""
    queue = RecordingEventQueue()
    gate = asyncio.Event()
    handler = _GatedStream([QueryChunk.of_final_answer("A")], gate, after)
    executor = A2AAgentExecutor(_RecordingOrchestrator(handler))
    context = _context()
    exec_task = asyncio.create_task(executor.execute(cast(Any, context), cast(Any, queue)))
    await _wait_for(lambda: any(isinstance(e, TaskArtifactUpdateEvent) for e in queue.events))
    await executor.cancel(cast(Any, context), cast(Any, queue))
    assert TASK_STATE_CANCELED in _status_states(queue)
    gate.set()
    await exec_task
    return queue


def test_an_error_frame_after_a_landed_client_cancel_does_not_land_failed() -> None:
    states = _status_states(asyncio.run(_client_cancel_then([QueryChunk.of_error("炸了")])))
    assert TASK_STATE_FAILED not in states, f"客户端取消落终态之后错误帧又落了失败：{states}"
    assert states.count(TASK_STATE_CANCELED) == 1 and states[-1] == TASK_STATE_CANCELED, states


def test_content_after_a_landed_client_cancel_is_ignored() -> None:
    queue = asyncio.run(_client_cancel_then([QueryChunk.of_final_answer("迟到的终答")]))
    cancel_at = next(i for i, e in enumerate(queue.events)
                     if getattr(getattr(e, "status", None), "state", None) == TASK_STATE_CANCELED)
    late = [e for e in queue.events[cancel_at + 1:] if isinstance(e, TaskArtifactUpdateEvent)]
    assert not late, f"取消终态之后又出了内容事件：{late}"


class _BackpressuredFailQueue(RecordingEventQueue):
    """入队 `FAILED` 时卡住、直到被取消：模拟有界队列满载时生产者挂在入队上（消费方保存慢）。"""

    def __init__(self) -> None:
        super().__init__()
        self.failed_entered = asyncio.Event()
        self.never = asyncio.Event()

    async def enqueue_event(self, event) -> None:  # noqa: ANN001
        if getattr(getattr(event, "status", None), "state", None) == TASK_STATE_FAILED:
            self.failed_entered.set()
            await self.never.wait()
        await super().enqueue_event(event)


def test_a_cancel_in_protocol_order_while_failed_is_backpressured_lands_exactly_one_canceled() -> None:
    async def scenario() -> RecordingEventQueue:
        queue = _BackpressuredFailQueue()
        gate = asyncio.Event()
        gate.set()
        handler = _GatedStream([QueryChunk.of_error("炸了")], gate, [])
        executor = A2AAgentExecutor(_RecordingOrchestrator(handler))
        context = _context()
        producer = asyncio.create_task(executor.execute(cast(Any, context), queue))
        await asyncio.wait_for(queue.failed_entered.wait(), 5)
        # 协议库 `ActiveTask.cancel` 的次序：先取消生产者，再调执行器的取消。
        producer.cancel()
        await executor.cancel(cast(Any, context), queue)
        try:
            await producer
        except asyncio.CancelledError:
            pass
        return queue

    states = _status_states(asyncio.run(scenario()))
    terminals = [s for s in states if s in _TERMINALS]
    assert terminals == [TASK_STATE_CANCELED], f"按协议库次序取消后终态不是恰一条取消：{states}"


class _TwoTasksSameContext(ConformingHandler):
    """同一会话的两次执行：两次都先停在各自的门上（都已启动），再按测试给的次序各出一个错误帧。

    A 出错误帧之后还停在第二道门上（流尚未收尾）——与检视复现同形：两个任务都启动后，A 先发 `FAILED`、
    执行流尚未收尾，B 随后发自己的错误帧。
    """

    agent_id = "agent-x"
    priority = 0

    def __init__(self) -> None:
        super().__init__()
        self.call_count = 0
        self.started = [asyncio.Event(), asyncio.Event()]
        self.go = [asyncio.Event(), asyncio.Event()]
        self.a_failed_out = asyncio.Event()
        self.release_a = asyncio.Event()

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        index = self.call_count
        self.call_count += 1
        self.started[index].set()
        await self.go[index].wait()
        yield QueryChunk.of_error("A 失败" if index == 0 else "B 失败")
        if index == 0:
            self.a_failed_out.set()
            await self.release_a.wait()

    async def start(self):
        return None


def test_a_failure_of_one_task_does_not_swallow_the_failure_of_another_task_in_the_same_context() -> None:
    async def scenario() -> tuple[RecordingEventQueue, RecordingEventQueue]:
        handler = _TwoTasksSameContext()
        executor = A2AAgentExecutor(_RecordingOrchestrator(handler))
        queue_a, queue_b = RecordingEventQueue(), RecordingEventQueue()
        task_a = asyncio.create_task(
            executor.execute(cast(Any, _context(task_id="task-a", context_id="conv-1")), cast(Any, queue_a))
        )
        await asyncio.wait_for(handler.started[0].wait(), 5)
        task_b = asyncio.create_task(
            executor.execute(cast(Any, _context(task_id="task-b", context_id="conv-1")), cast(Any, queue_b))
        )
        await asyncio.wait_for(handler.started[1].wait(), 5)
        handler.go[0].set()                                   # A 先出错误帧、落 FAILED，流不收尾
        await asyncio.wait_for(handler.a_failed_out.wait(), 5)
        await _wait_for(lambda: TASK_STATE_FAILED in _status_states(queue_a))
        handler.go[1].set()                                   # B 随后出自己的错误帧
        await asyncio.wait_for(task_b, 5)
        handler.release_a.set()
        await asyncio.wait_for(task_a, 5)
        return queue_a, queue_b

    queue_a, queue_b = asyncio.run(scenario())
    a = [s for s in _status_states(queue_a) if s in _TERMINALS]
    b = [s for s in _status_states(queue_b) if s in _TERMINALS]
    assert a == [TASK_STATE_FAILED], f"A 的终态不对：{_status_states(queue_a)}"
    assert b == [TASK_STATE_FAILED], f"B 的失败被同会话 A 的终态吞掉：{_status_states(queue_b)}"


def test_a_second_error_frame_in_the_same_execution_does_not_override_the_first_failure() -> None:
    queue, _ = _run([
        QueryChunk.of_error("downstream denied", code="DOWNSTREAM_DENIED", numeric_code=451),
        QueryChunk.of_error("late local failure"),
    ])
    failed = [e for e in queue.events if getattr(getattr(e, "status", None), "state", None) == TASK_STATE_FAILED]
    assert len(failed) == 1, f"同一次执行落了不止一条失败：{_status_states(queue)}"
    shown = str(failed[0].status.message)
    assert "downstream denied" in shown and "late local failure" not in shown, shown
