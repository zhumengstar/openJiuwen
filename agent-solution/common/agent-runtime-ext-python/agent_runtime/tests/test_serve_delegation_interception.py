# coding: utf-8

"""编排层拦截委派 → 批次 → 屏障 → 单次回灌 → 续跑（FEAT-004 §4.2/§4.3/§4.4）。

这是"组件存在"与"模型跑通"的分界线：前面几步建了占位工具、委派载荷、批次协调器，
本测试验它们在 ServeOrchestrator 里**串成一条链**——委派被拦下（不上线给客户端）、
远端结果按 toolCallId 归档、屏障满足后一次回灌、handler 续跑产出最终答案。

裸环境可跑（handler 用桩，不触 agent-core）。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
)
from agent_runtime.domain.result import QueryChunk


class _DelegatingHandler:
    """首轮产委派中断，续接轮（带回灌）产最终答案——模拟 agent-core 的中断/恢复。

    **`agent_id` 是端口声明的数据成员**（`agent_runtime/ports/handler.py`），
    本替身此前没有它。编排层原先用属性探测取该值、落空则取空串，于是一个
    不满足端口的替身照样跑得通——而那个值是影子任务的定位键之一。
    探测改为直接取之后，这里当场暴露。**替身比真实实现宽松，测出来的就是假绿。**
    """

    agent_id = "delegating-probe"

    def __init__(self, delegations):
        self._delegations = delegations
        self.resume_requests = []

    async def stream_query(self, request):
        if request.is_resume:
            self.resume_requests.append(request)
            results = request.resume_keyed_results
            yield QueryChunk.of_final_answer("综合结果：" + "|".join(sorted(results.values())))
            return
        for delegation in self._delegations:
            yield QueryChunk.of_interrupt(delegation=delegation)

    @staticmethod
    async def query(request):
        return None

    @staticmethod
    async def start():
        ...

    @staticmethod
    async def stop():
        ...

    @staticmethod
    async def clear_session(conversation_id):
        ...


def _delegation(call_id, node_id):
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    return RemoteDelegation(
        tool_call_id=call_id, agent_id="billing", tool_name="billing",
        arguments={"query": "q"}, node_id=node_id,
    )


def _run(orchestrator, ctx):
    async def go():
        return [c async for c in orchestrator.stream_query(ctx)]

    return asyncio.run(go())


def test_delegation_intercepted_and_never_projected_to_client():
    """委派**不上线**给客户端——客户端只看到内容/中断/错误（§4.2）。"""
    handler = _DelegatingHandler([_delegation("c1", "n1")])

    async def caller(d, member_ctx, cancel_signal=None):
        return MemberOutcome(tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="R1")

    orch = ServeOrchestrator(handler, batch_runner=RemoteBatchExecutor(caller))
    chunks = _run(orch, ServeRequest.of_text("查余额", conversation_id="conv-1"))

    assert all(c.delegation is None for c in chunks), "委派帧不得出现在对外流里"
    assert [c.content for c in chunks if c.is_final_answer] == ["综合结果：R1"]


def test_backfill_is_single_and_keyed_by_node_id():
    """屏障满足后**一次**回灌，键是 node_id（agent-core 定位键）。

    权威 `FEAT-004:40` MUST（父任务单次恢复）：同批次汇聚完成后只能触发一次父智能体恢复；
    `FEAT-004:118` 重申**不得按子调用完成顺序多次局部恢复**；
    `FEAT-004:168` 要求验证「全部落定后单次恢复」。本判据断言回灌恰好发生一次。
    """
    handler = _DelegatingHandler([_delegation("c1", "n1"), _delegation("c2", "n2")])

    async def caller(d, member_ctx, cancel_signal=None):
        return MemberOutcome(
            tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED,
            content=f"R-{d.tool_call_id}",
        )

    orch = ServeOrchestrator(handler, batch_runner=RemoteBatchExecutor(caller))
    _run(orch, ServeRequest.of_text("q", conversation_id="conv-1"))

    assert len(handler.resume_requests) == 1, "全批一次恢复，不是逐成员多次恢复"
    assert handler.resume_requests[0].resume_keyed_results == {"n1": "R-c1", "n2": "R-c2"}


def test_pending_member_suspends_instead_of_resuming_core():
    """成员等客户端输入 → 屏障不满足 → 父 Task 挂起，**不**带半个批次恢复 core（§4.4）。

    权威 `FEAT-008:35` MUST（远端交互式中断投影）：远端调用链路观察到远端任务进入
    需要客户端参与的等待输入态时，本地 runtime 须把该等待点**投影到本地任务**，
    使客户端仍通过本地任务观察与续接。

    本判据锁的是投影的前提：远端成员挂起时父任务随之挂起，而不是带着半个批次
    恢复执行——父任务若照常走完，那个远端等待点在本地就无处可观察，
    客户端也就无从对它续接。

    另据 `FEAT-004:35` MUST（all-settled 汇聚）：同批次多个下游调用必须**全部**到达
    结果性终态后，runtime 才能向父智能体回填批次结果并恢复父任务；`FEAT-004:117`
    逐字重申这一条。本判据的 `resume_requests == []` 正是它的落点——
    屏障未满足时父任务一次都不能被恢复。
    """
    handler = _DelegatingHandler([_delegation("c1", "n1"), _delegation("c2", "n2")])

    async def caller(d, member_ctx, cancel_signal=None):
        if d.tool_call_id == "c2":
            return MemberOutcome(
                tool_call_id="c2", outcome=OUTCOME_PENDING_INPUT, content="请提供账号"
            )
        return MemberOutcome(tool_call_id="c1", outcome=OUTCOME_COMPLETED, content="R1")

    orch = ServeOrchestrator(handler, batch_runner=RemoteBatchExecutor(caller))
    chunks = _run(orch, ServeRequest.of_text("q", conversation_id="conv-1"))

    assert handler.resume_requests == [], "屏障未满足不得恢复 core"
    interrupts = [c for c in chunks if c.type == QueryChunk.TYPE_INTERRUPT]
    assert [c.content for c in interrupts] == ["请提供账号"]


def test_all_pending_members_are_exposed_in_parallel():
    """多个 pending 成员并列暴露（§4.4），不是只报第一个。"""
    handler = _DelegatingHandler([_delegation("c1", "n1"), _delegation("c2", "n2")])

    async def caller(d, member_ctx, cancel_signal=None):
        return MemberOutcome(
            tool_call_id=d.tool_call_id, outcome=OUTCOME_PENDING_INPUT,
            content=f"需要输入-{d.tool_call_id}",
        )

    orch = ServeOrchestrator(handler, batch_runner=RemoteBatchExecutor(caller))
    chunks = _run(orch, ServeRequest.of_text("q", conversation_id="conv-1"))
    interrupts = [c for c in chunks if c.type == QueryChunk.TYPE_INTERRUPT]
    # 一个批次一帧，中断值照上游 `RemoteInvocationBatchMapper.publicInterrupt`
    assert len(interrupts) == 1, interrupts
    assert interrupts[0].content == "Multiple remote agents require input"
    assert interrupts[0].public_interrupt == {
        "type": "__interaction__",
        "state": "input_required",
        "message": "Multiple remote agents require input",
        "items": [
            {"toolCallId": "c1", "toolName": "billing", "message": "需要输入-c1"},
            {"toolCallId": "c2", "toolName": "billing", "message": "需要输入-c2"},
        ],
    }


def test_missing_coordinator_surfaces_error_not_silence():
    """收到委派却没装配协调器 = 装配错误，必须可见——静默丢弃会让 Agent 永远等不到结果。"""
    handler = _DelegatingHandler([_delegation("c1", "n1")])
    orch = ServeOrchestrator(handler)  # 未注入协调器
    chunks = _run(orch, ServeRequest.of_text("q", conversation_id="conv-1"))

    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert [c.code for c in errors] == ["REMOTE_ORCHESTRATION_NOT_CONFIGURED"]


def test_plain_stream_without_delegation_unaffected():
    """无委派的普通流原样中继——拦截逻辑不得改变主路径行为。"""
    class _Plain:
        @staticmethod
        async def stream_query(request):
            yield QueryChunk.of_chunk({"content": "思考中"})
            yield QueryChunk.of_final_answer("答案")

        @staticmethod
        async def query(request):
            return None

        @staticmethod
        async def start():
            ...

        @staticmethod
        async def stop():
            ...

        @staticmethod
        async def clear_session(c):
            ...

    chunks = _run(ServeOrchestrator(_Plain()), ServeRequest.of_text("q"))
    assert [c.type for c in chunks] == [QueryChunk.TYPE_CHUNK, QueryChunk.TYPE_CHUNK]
    assert chunks[-1].is_final_answer
