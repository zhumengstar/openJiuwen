# coding: utf-8
"""编排器 `_relay` 对取消帧的处置（Feat-DFX-003b §4.2.5 第 16 行）。

判据对象：装配了批次执行器时，`_relay` 把委派之外的中断扣到流结束再定放不放出；
本轮出过取消帧 → 扣住的中断不再放出，而**取消帧本身照常向下游放行**。

**期望值只从详设取**：「`serve._relay` … **新增**：`cancel` 置 `cancel_seen`，与 `error_seen`
同样使扣住的中断在收尾时不再放出；`cancel` 帧本身照常向下游放行」。

与 `error_seen` 的差别也来自同一行：错误帧那一支连帧带中断一起不交，取消帧只扣中断。

**这组判据必须能红**：把分支里那句 `cancel_seen = True` 删掉（扣住的中断又被放出）、
把取消帧在有批次执行器时吞掉（入口层收不到取消事实）、把 `cancel_seen` 从收尾条件里去掉、
从 `resumed_to_the_end` 或「处置新委派」的守卫里去掉 `cancel_seen`。

## 为什么取消帧要进那两处守卫（详设 §4.2.5 第 16 行的传播面）

`_relay` 每轮收尾有两处判定沿用了「只有 `handle.cancelled` 算取消」的旧口径：
续跑轮是否删批次影子、以及是否处置本轮新收的委派。**阻塞入口上那个旧口径是漏的**——
它先 drain 完整条流再逐帧处置，而 `handle.cancelled` 要等入口层执行 `_perform_cancel`
才置位，那时这两处判定早已求值完毕。流式入口见帧即停、走不到这两处，故两条入口会分叉。
取消帧是本特性新引入的取消源，两处都得认它。
"""
from __future__ import annotations

import asyncio
from typing import Iterable

from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.remote.delegation import SettledSibling
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.remote_batch import MemberOutcome, ReadyBatchResume
from agent_runtime.tests.doubles import ConformingHandler


class _BatchRunner:
    """批次执行件替身：方法面照端口写，够过装配期契约校验即可。

    记下 `complete_resume` 与 `run_batch` 的调用，供「取消帧之后这两件事都不该发生」的判据读。
    """

    def __init__(self) -> None:
        self.completed: list[tuple] = []
        self.dispatched: list[int] = []

    async def complete_resume(self, **kwargs) -> None:  # noqa: ANN003
        self.completed.append(tuple(kwargs.get("tool_call_ids") or ()))

    async def run_batch(
        self,
        delegations: Iterable,
        *,
        parent_context_id: str = "",
        parent_task_id: str = "",
        parent_trace_id: str = "",
        agent_id: str = "",
        call_depth: int = 0,
        on_member_output=None,
        cancel_signal=None,
        parent_request=None,
    ) -> dict[str, MemberOutcome]:
        # 此前本类定义了两次 `run_batch`，生效的是后一个且不记派发，`dispatched == []` 的断言恒真。
        self.dispatched.append(len(list(delegations)))
        return {}

    async def waiting_member(self, **_kwargs):  # noqa: ANN003, ANN202
        return None


class _Stream(ConformingHandler):
    agent_id = "stub"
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


def _collect(orchestrator, ctx):
    async def drain():
        return [chunk async for chunk in orchestrator.stream_query(ctx)]

    return asyncio.run(drain())


def _request():
    from agent_runtime.domain.context import ServeRequest

    return ServeRequest.of_text("go", conversation_id="conv-1")


def _types(chunks):
    return [chunk.type for chunk in chunks]


def test_the_cancel_frame_is_forwarded_even_when_interrupts_are_held() -> None:
    """取消帧照常向下游放行——它要被入口层看见才能迁终态（§4.2.5 第 16 行后半）。"""
    handler = _Stream([QueryChunk.of_cancel("终止")])
    orchestrator = ServeOrchestrator(handler, batch_runner=_BatchRunner())

    emitted = _collect(orchestrator, _request())

    assert QueryChunk.TYPE_CANCEL in _types(emitted), (
        f"取消帧没有放行，入口层收不到取消事实：{[c.type for c in emitted]}"
    )


def test_held_interrupts_are_dropped_once_a_cancel_frame_arrives() -> None:
    """本轮出过取消帧 → 扣住的中断不再放出（否则客户端会去回答一个已取消的交互）。"""
    handler = _Stream(
        [
            QueryChunk.of_interrupt(content="q1?", interaction_id="n1"),
            QueryChunk.of_cancel("终止"),
        ]
    )
    orchestrator = ServeOrchestrator(handler, batch_runner=_BatchRunner())

    emitted = _collect(orchestrator, _request())

    assert QueryChunk.TYPE_INTERRUPT not in _types(emitted), (
        f"取消之后扣住的中断仍被放出：{[c.type for c in emitted]}"
    )
    assert QueryChunk.TYPE_CANCEL in _types(emitted), "取消帧本身必须放行"


def test_held_interrupts_are_still_released_without_a_cancel_frame() -> None:
    """对照格：没有取消帧时扣住的中断照常放出——证明上一条不是「一律不放」。"""
    handler = _Stream([QueryChunk.of_interrupt(content="q1?", interaction_id="n1")])
    orchestrator = ServeOrchestrator(handler, batch_runner=_BatchRunner())

    emitted = _collect(orchestrator, _request())

    assert QueryChunk.TYPE_INTERRUPT in _types(emitted), (
        f"没有取消帧时扣住的中断也没放出：{[c.type for c in emitted]}"
    )


def _collect_resumed(orchestrator, ctx, members):
    """以批次结果续跑一轮：经编排器的公开入口 `resume_ready_batch`。

    这条入口与客户端续接拿到就绪批次走同一条恢复，中继时带着该批次全部成员
    （`resumed_batch` = 就绪批次的 `tool_call_ids`）——正是本组两格要判的「续跑轮」。
    在途流登记、注销都由入口自己做，判据不碰编排器内部的登记表。
    """
    ready = ReadyBatchResume(
        results=tuple(
            SettledSibling(tool_call_id=member, node_id=f"node-{member}", value="远端结果")
            for member in members
        ),
    )

    async def drain():
        return [chunk async for chunk in orchestrator.resume_ready_batch(ctx, ready)]

    return asyncio.run(drain())


def test_a_cancel_frame_stops_the_batch_shadow_from_being_deleted() -> None:
    """续跑轮见取消帧 → 不调 `complete_resume`（批次影子保留，上游 `abortResume` 同向）。

    阻塞入口上 `handle.cancelled` 这时还是假（`cancel_active` 尚未执行），
    没有 `cancel_seen` 这一项就会照常删影子。
    """
    handler = _Stream([QueryChunk.of_final_answer("续跑完成"), QueryChunk.of_cancel("终止")])
    batch = _BatchRunner()
    orchestrator = ServeOrchestrator(handler, batch_runner=batch)

    _collect_resumed(orchestrator, _request(), ("call-1",))

    assert batch.completed == [], f"取消帧之后仍删了批次影子：{batch.completed}"


def test_without_a_cancel_frame_the_batch_shadow_is_still_deleted() -> None:
    """对照格：续跑轮正常收尾时照常调 `complete_resume`——证明上一条不是「一律不删」。"""
    handler = _Stream([QueryChunk.of_final_answer("续跑完成")])
    batch = _BatchRunner()
    orchestrator = ServeOrchestrator(handler, batch_runner=batch)

    _collect_resumed(orchestrator, _request(), ("call-1",))

    assert batch.completed == [("call-1",)], f"正常续跑轮没删批次影子：{batch.completed}"


def test_a_cancel_frame_stops_new_delegations_from_being_dispatched() -> None:
    """本轮见取消帧 → 新收的委派不再派发（取消生效后不再推进，详设 §2.3.5 状态表）。

    **阻塞入口上的真实漏洞**：`handle.cancelled` 要到入口层才置位，而委派处置在本循环里
    就已决定；没有 `cancel_seen` 这一项，取消帧之后远端照常被调用。
    """
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    delegation = RemoteDelegation(tool_call_id="call-9", agent_id="remote-a")
    handler = _Stream(
        [
            QueryChunk.of_interrupt(content="", interaction_id="", delegation=delegation),
            QueryChunk.of_cancel("终止"),
        ]
    )
    batch = _BatchRunner()
    orchestrator = ServeOrchestrator(handler, batch_runner=batch)

    _collect(orchestrator, _request())

    assert batch.dispatched == [], f"取消帧之后仍派发了远端委派：{batch.dispatched}"
