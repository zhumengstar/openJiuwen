# coding: utf-8

"""续接的三态路由判据：没有远端等待点交本地、有等待点但不能续发即报错、同一等待点只推进一次。

## 权威依据

- `FEAT-008` §2（当前版本能力要求）「单等待点推进」行（MUST）：同一 Task 的一次 `INPUT_REQUIRED`
  等待点只应被一条合法续接消息推进一次；「明确运行时失败」行（MUST）：恢复上下文不可用、
  远端续接失败等运行时事实必须映射为可区分的标准 Task/error 表面。
- 上游 L2 `Feat-Func-019` §10（错误处理）的 `REMOTE_TOOL_INPUT_TARGET_REQUIRED`、
  `REMOTE_BATCH_ALREADY_ACTIVE` 两行。
- 上游实现 `RemoteInvocationBatchCoordinator` 的 `resume` 与 `resumeWaitingBatch`：等输入的成员
  不是一个即拒绝，选中成员改为排队后登记活动批次、冲突即拒绝。影子要到本地智能体以批次结果
  续跑完成时才删（`completeResume`），「交本地」按有没有等输入的成员判（见端口 `waiting_member` 的文档）。

## 装配

编排层、批次执行器、快照读写与续轮认领都是生产件，只替换两样：远端成员调用（按脚本给结果，
并像生产的成员调用件那样在拿到远端标识时登记成员）与任务存储（字典实现，可让读失败）。
远端协议本身由 `test_remote_resume_carries_remote_task_id.py` 的真实链路判据覆盖。

## 每条怎样会失败

- 续跑完成后不删影子、且「交本地」改按有没有影子判 → 远端批次落定后的端侧工具续接被拒，(2) 红
- 读快照的存储异常被吞成「没有影子」→ 续接交给本地智能体，(3) 红
- 命中时不记认领 → 两条并发续接都续发远端，(4) 红
- 续轮被宿主撤销后不释放认领 → 重试被判「已被推进」，(5) 红
- 续轮调用抛错后不落定为失败 → 本地智能体被回灌恢复时快照停在运行中，(6) 红
- 登记清掉等输入态，或回调认领不按回调结果改成员状态 → (7) 红
- 等输入的成员缺远端任务标识仍续发 → (8) 红
- 认领之后、开跑之前被取消时不释放认领 → 重试被判「已被推进」，(9) 红
- 续轮成员被协作式取消时还回等待点 → 快照仍提供一个本地智能体已拿到结果的等待点，(10) 红
- 写成员落态时读快照失败被吞成「没有影子」→ 新建的空影子覆盖原快照，原等待点消失，(11) 红
- 执行端口在续轮成员被掐断时不释放认领 → (12) 红。(5) 经编排层装配，编排层收尾时还会补一次还回，
  单去掉执行端口这一处 (5) 仍绿，故另立 (12) 只装执行端口
- 认领等待点时不记进程内认领 → 锚点认不出的并发续接被交给本地智能体，(13) 红
- 本地超时落定时重建成员条目、丢掉轮次与回灌值 → 续轮找不到超时成员的结果，本地智能体以半个批次恢复，(14) 红
- 有成员在等输入时不看在途认领 → 定向续轮在途期间另一条续接又认领了剩下的成员，(15) 红
- 占住多个等待点、开跑前被取消时不释放认领 → 重试被判「已被推进」，(16) 红

续轮认领只记在进程内、不改写快照（上游 `resumeWaitingBatch` 不调 `saveShadow`），
故续接在途期间快照上的成员仍是等输入；「等待点被占住」只能从执行器的行为上观察。
"""
from __future__ import annotations

import asyncio
import json
from typing import Awaitable, Callable, Optional

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.shadow import shadow_task_id
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    CATEGORY_TIMEOUT,
    OUTCOME_CANCELED,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteContinuationRejected,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.ports.remote_batch import ReadyBatchResume
from agent_runtime.tests.doubles import ConformingHandler

PARENT_TASK = "parent-1"
LOCAL_AGENT = "local-agent"
REMOTE_AGENT = "remote-agent"
REMOTE_TASK = "remote-task-1"
CALL_ID = "call-1"
NODE_ID = "node-1"

_Step = Callable[[RemoteDelegation], Awaitable[MemberOutcome]]


class _Task:
    def __init__(self) -> None:
        self.id = ""
        self.metadata: dict = {}


class _Listed:
    def __init__(self, tasks: list) -> None:
        self.tasks = tasks
        self.next_page_token = ""


class _Store:
    """任务存储替身。参数面对齐真实存储（两个位置参数都必需）；`fail_reads` 置真后读即抛。"""

    def __init__(self) -> None:
        self.tasks: dict[str, _Task] = {}
        self.fail_reads = False

    async def get(self, task_id, context):  # noqa: ANN001, ANN201
        if self.fail_reads:
            raise ConnectionError("存储不可用")
        return self.tasks.get(task_id)

    async def save(self, task, context) -> None:  # noqa: ANN001
        self.tasks[task.id] = task

    async def delete(self, task_id, context=None) -> None:  # noqa: ANN001, ARG002
        self.tasks.pop(task_id, None)

    async def list(self, params, context):  # noqa: ANN001, ANN201
        return _Listed(list(self.tasks.values()))


class _Caller:
    """远端成员调用替身：按脚本逐次给结果。

    拿到远端标识即经执行器登记成员——生产的成员调用件在同一时机经标识观察者登记，
    续轮的重登记走的正是这条路。`register` 置假模拟远端始终没给出任务标识。
    """

    def __init__(self, script: list[_Step]) -> None:
        self._script = list(script)
        self.executor: Optional[RemoteBatchExecutor] = None
        self.calls: list[RemoteDelegation] = []
        self.register = True

    def extend(self, steps: list[_Step]) -> None:
        self._script.extend(steps)

    async def __call__(self, delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        self.calls.append(delegation)
        step = self._script.pop(0)
        if self.register and self.executor is not None:
            await self.executor.on_member_remote_id(
                delegation.tool_call_id, delegation.remote_task_id or REMOTE_TASK
            )
        return await step(delegation)


def _pending() -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_PENDING_INPUT, content="请提供卡号"
        )

    return step


def _completed(text: str) -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content=text)

    return step


def _blocking(entered: asyncio.Event, release: asyncio.Event, text: str) -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        entered.set()
        await release.wait()
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content=text)

    return step


def _raising(message: str) -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        raise ConnectionError(message)

    return step


class _Handler(ConformingHandler):
    """本地智能体替身：首轮按 `first` 产出；续接时记下（回灌映射, 用户原文）。

    回灌续接按 `after_backfill` 产出，客户端续接给终答。
    """

    agent_id = LOCAL_AGENT

    def __init__(self, first: list[QueryChunk], after_backfill: Optional[list[QueryChunk]] = None) -> None:
        super().__init__()
        self._first = first
        self._after_backfill = after_backfill or [QueryChunk.of_final_answer("本地终答")]
        self.resumes: list[tuple[dict, str]] = []
        #: 给了就在被回灌恢复那一刻读快照成员状态（委托关联键 → 状态），依次记进 `states_at_backfill`。
        #: **只能在这一刻读**：这一轮续跑正常结束后影子即被删除（上游 `completeResume`）。
        self.store: Optional[_Store] = None
        self.states_at_backfill: list[dict[str, str]] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.resume_keyed_results and self.store is not None:
            task = self.store.tasks.get(shadow_task_id(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT))
            members = json.loads(task.metadata["_remote_batch"])["members"] if task is not None else []
            self.states_at_backfill.append({m["toolCallId"]: str(m.get("state", "")) for m in members})
        if not request.is_resume:
            for chunk in self._first:
                yield chunk
            return
        self.resumes.append((request.resume_keyed_results, request.resume_user_supplement))
        chunks = self._after_backfill if request.resume_keyed_results else [QueryChunk.of_final_answer("本地终答")]
        for chunk in chunks:
            yield chunk


def _delegation_chunk() -> QueryChunk:
    return QueryChunk.of_interrupt(
        interaction_id=NODE_ID,
        delegation=RemoteDelegation(
            tool_call_id=CALL_ID,
            agent_id=REMOTE_AGENT,
            tool_name=REMOTE_AGENT,
            arguments={"query": "查余额"},
            node_id=NODE_ID,
        ),
    )


def _assemble(handler: _Handler, script: list[_Step]) -> tuple[ServeOrchestrator, RemoteBatchExecutor, _Caller, _Store]:
    store = _Store()
    caller = _Caller(script)
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor
    handler.store = store
    return ServeOrchestrator(handler, batch_runner=executor), executor, caller, store


def _request() -> ServeRequest:
    return ServeRequest(conversation_id="conv-1").with_task_id(PARENT_TASK)


def _resume(orchestrator: ServeOrchestrator, supplement: str, anchor: str) -> Awaitable[list[QueryChunk]]:
    return _collect(
        orchestrator.resume_query(
            _request(), ResumeInput(user_supplement=supplement, recovery_point_id=anchor)
        )
    )


async def _collect(stream) -> list[QueryChunk]:  # noqa: ANN001
    return [chunk async for chunk in stream]


def _interrupt_call_ids(chunks: list[QueryChunk]) -> list[str]:
    """中断帧里等输入成员的调用标识，按出帧与成员顺序。"""
    ids: list[str] = []
    for c in chunks:
        if c.type != QueryChunk.TYPE_INTERRUPT:
            continue
        for item in (c.public_interrupt or {}).get("items", []):
            ids.append(item["toolCallId"])
    return ids


def _errors(chunks: list[QueryChunk]) -> list[QueryChunk]:
    return [chunk for chunk in chunks if chunk.type == QueryChunk.TYPE_ERROR]


def _member_state(store: _Store, call_id: str = CALL_ID) -> str:
    """读快照里该成员的调度状态。键名取数据架构视图的快照字段与上游 Member 字段名。"""
    task = store.tasks[shadow_task_id(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT)]
    members = json.loads(task.metadata["_remote_batch"])["members"]
    return next(str(m.get("state", "")) for m in members if m["toolCallId"] == call_id)


def test_a_local_interrupt_resume_stays_local() -> None:
    """(1) 装配了批次执行器、从未有过远端委派：本地中断的续接交给本地智能体，不进远端路径。"""
    handler = _Handler(first=[QueryChunk.of_interrupt(content="请确认转账", interaction_id="local-1")])
    orchestrator, _, caller, _ = _assemble(handler, script=[])

    async def go() -> list[QueryChunk]:
        await _collect(orchestrator.stream_query(_request()))
        return await _resume(orchestrator, "确认", "local-1")

    chunks = asyncio.run(go())
    assert not _errors(chunks), chunks
    assert caller.calls == [], "本地中断的续接不应调用远端"
    assert handler.resumes == [({}, "确认")]


def test_a_client_tool_resume_after_the_remote_batch_settled_stays_local() -> None:
    """(2) 远端批次已落定、本地智能体随后发起端侧工具调用而中断：那次续接交给本地智能体。

    本地智能体被回灌恢复时快照还在（成员登记过远端标识），没有成员在等输入；这一轮续跑
    结束于端侧工具中断，照上游 `completeResume` 影子随之删除，续接因此交给本地智能体。
    影子留着、成员全部已落定（续跑被取消或抛错，或最后一个等输入的成员被推送回调落定）时，照上游
    `resumeReadyBatch` 以快照里的批次结果重新恢复本地智能体，那一支见 `test_remote_ready_batch_resume.py`，
    不在本条判定之内。
    """
    handler = _Handler(
        first=[_delegation_chunk()],
        after_backfill=[QueryChunk.of_interrupt(content="请在端侧执行 get_location", interaction_id="client-tool-call-1")],
    )
    orchestrator, _, caller, store = _assemble(handler, script=[_completed("余额 100")])

    async def go() -> list[QueryChunk]:
        await _collect(orchestrator.stream_query(_request()))
        return await _resume(orchestrator, '{"city": "北京"}', "client-tool-call-1")

    chunks = asyncio.run(go())
    assert [list(states) for states in handler.states_at_backfill] == [[CALL_ID]], (
        f"前置：本地智能体被回灌恢复时快照在、登记着这个成员，实为 {handler.states_at_backfill}"
    )
    assert store.tasks == {}, "续跑结束于端侧工具中断，影子应已删除"
    assert not _errors(chunks), chunks
    assert len(caller.calls) == 1, "端侧工具的续接不应再调用远端"
    assert handler.resumes == [({NODE_ID: "余额 100"}, ""), ({}, '{"city": "北京"}')]


def test_a_shadow_read_failure_is_a_distinguishable_error_not_a_local_resume() -> None:
    """(3) 远端在等输入、续接时读批次快照失败：产出可区分的错误帧，不把续接交给本地智能体。

    码 `REMOTE_BATCH_SHADOW_UNAVAILABLE` 是本仓自定的（权威与上游都没有定），期望值因此只取
    「码在正文开头、本地智能体未被恢复、远端未被再调用」这三件与码名无关的事实，外加码本身。
    """
    handler = _Handler(first=[_delegation_chunk()])
    orchestrator, _, caller, store = _assemble(handler, script=[_pending()])

    async def go() -> list[QueryChunk]:
        await _collect(orchestrator.stream_query(_request()))
        store.fail_reads = True
        return await _resume(orchestrator, "6222", CALL_ID)

    chunks = asyncio.run(go())
    errors = _errors(chunks)
    assert [e.code for e in errors] == ["REMOTE_BATCH_SHADOW_UNAVAILABLE"], chunks
    assert errors[0].message.startswith("REMOTE_BATCH_SHADOW_UNAVAILABLE"), errors[0].message
    assert handler.resumes == [], "读快照失败时不应恢复本地智能体"
    assert len(caller.calls) == 1


def test_two_concurrent_resumes_advance_the_remote_wait_point_once() -> None:
    """(4) 同一远端等待点上两条并发续接：只有一条续发远端，另一条以 `REMOTE_BATCH_ALREADY_ACTIVE` 报错。

    第一条续接的远端调用挂住期间发出第二条，确保两条在时间上重叠。
    """
    handler = _Handler(first=[_delegation_chunk()])
    orchestrator, _, caller, _ = _assemble(handler, script=[_pending()])

    async def go() -> tuple[list[QueryChunk], list[QueryChunk]]:
        await _collect(orchestrator.stream_query(_request()))
        entered, release = asyncio.Event(), asyncio.Event()
        caller.extend([_blocking(entered, release, "远端已收到卡号"), _completed("远端已收到卡号")])
        first = asyncio.ensure_future(_resume(orchestrator, "6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        second = await asyncio.wait_for(_resume(orchestrator, "6222", CALL_ID), timeout=5)
        release.set()
        return await asyncio.wait_for(first, timeout=5), second

    first, second = asyncio.run(go())
    assert len([d for d in caller.calls if d.remote_task_id]) == 1, "同一等待点只应续发一次"
    assert [e.code for e in _errors(second)] == ["REMOTE_BATCH_ALREADY_ACTIVE"], second
    # 正文照上游 `registerBatch` 的异常原文：码加父任务标识，不带说明文字。
    assert _errors(second)[0].message == f"REMOTE_BATCH_ALREADY_ACTIVE: {PARENT_TASK}"
    assert not _errors(first), first
    assert handler.resumes == [({NODE_ID: "远端已收到卡号"}, "")]


def test_a_resume_whose_anchor_is_unknown_is_rejected_while_another_resume_holds_the_point() -> None:
    """(13) 等待点已被一条续接认领、在途期间又来一条锚点不在快照里的续接：判「已被推进」，不交本地。

    锚点不在快照里，(2) 那条正是按这个形态交本地的；区别只在执行器里有没有进程内认领：
    (2) 的批次首轮就落定、从未经过认领；这条的等待点正被另一条续接推进。

    社区评审指出的正是这个洞：原实现只在锚点恰好命中那个成员时才拒，
    锚点为空或指向别处时直接交本地，同一等待点于是可能被推进两次。
    """
    handler = _Handler(first=[_delegation_chunk()])
    orchestrator, _, caller, _ = _assemble(handler, script=[_pending()])

    async def go() -> tuple[list[QueryChunk], list[QueryChunk]]:
        await _collect(orchestrator.stream_query(_request()))
        entered, release = asyncio.Event(), asyncio.Event()
        caller.extend([_blocking(entered, release, "远端已收到卡号")])
        first = asyncio.ensure_future(_resume(orchestrator, "6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        second = await asyncio.wait_for(_resume(orchestrator, "北京", "client-tool-call-1"), timeout=5)
        release.set()
        return await asyncio.wait_for(first, timeout=5), second

    first, second = asyncio.run(go())
    assert [e.code for e in _errors(second)] == ["REMOTE_BATCH_ALREADY_ACTIVE"], second
    # 正文照上游 `registerBatch` 的异常原文：码加父任务标识，不带说明文字。
    assert _errors(second)[0].message == f"REMOTE_BATCH_ALREADY_ACTIVE: {PARENT_TASK}"
    assert not _errors(first), first
    assert handler.resumes == [({NODE_ID: "远端已收到卡号"}, "")], "锚点认不出的续接不应落到本地智能体"


def test_a_host_cancelled_continuation_hands_the_wait_point_back() -> None:
    """(5) 续轮远端调用在途时被宿主撤销：认领释放，重试仍能续上原远端 Task。

    撤销之前先确认等待点确实被占着（同进程的另一条续接被拒），撤销之后同一查询必须命中。
    """
    handler = _Handler(first=[_delegation_chunk()])
    orchestrator, executor, caller, store = _assemble(handler, script=[_pending()])

    async def go() -> tuple[object, object]:
        await _collect(orchestrator.stream_query(_request()))
        entered, never = asyncio.Event(), asyncio.Event()
        caller.extend([_blocking(entered, never, "不会到达")])
        consumer = asyncio.ensure_future(_resume(orchestrator, "6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        assert _member_state(store) == "INPUT_REQUIRED", "前置：续接在途期间快照不被改写"
        held = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        consumer.cancel()
        with pytest.raises(asyncio.CancelledError):
            await consumer
        retried: object = None
        for _ in range(50):  # 批次任务的撤销收尾在后续几轮事件循环里跑完
            retried = await executor.waiting_member(
                parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
            )
            if not isinstance(retried, RemoteContinuationRejected):
                break
            await asyncio.sleep(0)
        return held, retried

    held, retried = asyncio.run(go())
    assert isinstance(held, RemoteContinuationRejected), f"前置：续轮在途时等待点应被占住，实得 {held!r}"
    assert isinstance(retried, tuple) and len(retried) == 1, f"撤销后重试应能续上，实得 {retried!r}"
    assert retried[0].remote_task_id == REMOTE_TASK


def test_a_continuation_that_raises_settles_the_member_as_failed() -> None:
    """(6) 续轮远端调用抛错：成员落定为失败并照常回灌本地智能体，快照里不留运行中或等输入。

    `FEAT-008` §5.6（失败语义）「远端续接失败」行：按远端调用失败语义回灌本地 Task；
    上游 `finishInvocation` 以异常 `applyOutcome`，成员落 `FAILED`。回灌值的结构取上游
    `RemoteInvocationBatchMapper` 的 `interruptItems` 的 `{ok:false, code, message}`。
    """
    handler = _Handler(first=[_delegation_chunk()])
    orchestrator, _, _, store = _assemble(handler, script=[_pending(), _raising("远端连接中断")])

    async def go() -> list[QueryChunk]:
        await _collect(orchestrator.stream_query(_request()))
        return await _resume(orchestrator, "6222", CALL_ID)

    asyncio.run(go())
    assert handler.states_at_backfill == [{CALL_ID: "FAILED"}], handler.states_at_backfill
    assert handler.resumes == [
        ({NODE_ID: {"ok": False, "code": "REMOTE_ERROR", "message": "远端连接中断", "remoteAgentId": "remote-agent"}}, "")
    ]
    assert store.tasks == {}, "本地智能体续跑完成后影子应被删除"


def test_registration_keeps_the_state_and_callback_claim_applies_the_remote_outcome() -> None:
    """(7) 登记远端标识不改成员状态；回调认领按回调结果改成员状态。

    写入规则照上游：`RemoteInvocationBatchCoordinator` 捕获远端标识时只记标识、不改状态；
    `recoverShadow` 以回调结果调 `RemoteInvocationBatchMapper` 的 `applyOutcome`——远端要求输入即
    `INPUT_REQUIRED`，完成即 `COMPLETED`，其余为 `FAILED`。
    """

    async def go() -> tuple[str, str, str, str, str]:
        store = _Store()
        caller = _Caller([_pending()])
        executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
        caller.executor = executor
        await executor.run_batch(
            [RemoteDelegation(tool_call_id=CALL_ID, agent_id=REMOTE_AGENT, node_id=NODE_ID)],
            parent_task_id=PARENT_TASK,
            agent_id=LOCAL_AGENT,
        )
        before = _member_state(store)
        await executor.register_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID, remote_task_id=REMOTE_TASK
        )
        after_register = _member_state(store)
        await executor.claim_callback(REMOTE_TASK, {"state": "completed"})
        after_claim = _member_state(store)
        await executor.register_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="call-9", remote_task_id="remote-task-9"
        )
        fresh_register = _member_state(store, "call-9")
        await executor.claim_callback("remote-task-9", {"state": "input_required"})
        fresh_claim = _member_state(store, "call-9")
        return before, after_register, after_claim, fresh_register, fresh_claim

    before, after_register, after_claim, fresh_register, fresh_claim = asyncio.run(go())
    assert before == "INPUT_REQUIRED", "前置：成员已要求输入"
    assert after_register == "INPUT_REQUIRED", "重登记清掉了等输入态"
    assert fresh_register != "INPUT_REQUIRED", "登记凭空造出了等输入态"
    assert after_claim == "COMPLETED", "回调报完成，成员应落为完成"
    assert fresh_claim == "INPUT_REQUIRED", "回调报要求输入，成员应落为等输入"


def test_a_waiting_member_without_a_remote_task_id_is_rejected_not_continued() -> None:
    """(8) 等输入的成员没有远端任务标识：拒绝续发（`REMOTE_BATCH_MEMBER_INVALID`），也不认领。

    不认领的观察面是再问一次：认领了的话第二次会被判「已被推进」，而不是再报同一个码。

    以空标识续发，远端会新建一个 Task，原等待点永远得不到回应。码取上游
    `RemoteInvocationBatchMapper` 的 `restore` 对非法成员条目抛出的原码。
    """

    async def go() -> tuple[object, object, str]:
        store = _Store()
        caller = _Caller([_pending()])
        caller.register = False
        executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
        caller.executor = executor
        await executor.run_batch(
            [RemoteDelegation(tool_call_id=CALL_ID, agent_id=REMOTE_AGENT, node_id=NODE_ID)],
            parent_task_id=PARENT_TASK,
            agent_id=LOCAL_AGENT,
        )
        verdict = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        again = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        return verdict, again, _member_state(store)

    verdict, again, state = asyncio.run(go())
    assert isinstance(verdict, RemoteContinuationRejected), f"应拒绝，实得 {verdict!r}"
    assert verdict.code == "REMOTE_BATCH_MEMBER_INVALID"
    assert isinstance(again, RemoteContinuationRejected) and again.code == "REMOTE_BATCH_MEMBER_INVALID", (
        f"拒绝时不应认领，再问一次实得 {again!r}"
    )
    assert state == "INPUT_REQUIRED"


class _CancelOnClaimExecutor(RemoteBatchExecutor):
    """等待点被续轮认领之后立刻触发一次回调，模拟认领与开跑之间收到取消。

    认领只记在进程内、不写快照，故钩在认领本身上，不钩在存储的保存上。
    """

    on_claimed: Optional[Callable[[], object]] = None

    async def waiting_member(self, **kwargs):  # noqa: ANN003, ANN201
        verdict = await super().waiting_member(**kwargs)
        if isinstance(verdict, tuple) and self.on_claimed is not None:
            hook, self.on_claimed = self.on_claimed, None
            hook()
        return verdict


def test_a_continuation_cancelled_between_claim_and_run_hands_the_wait_point_back() -> None:
    """(9) 认领等待点之后、批次开跑之前本轮被协作式取消：认领释放，重试仍能续上。

    此时远端没收到补充、本地智能体也没被恢复。不释放，此后同一等待点的续接一律被判「已被推进」
    （`CL-c9a64a25cfd9` 要的是只推进一次，不是永不再推进）。
    """
    handler = _Handler(first=[_delegation_chunk()])
    store = _Store()
    caller = _Caller([_pending(), _completed("远端已收到卡号")])
    executor = _CancelOnClaimExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> tuple[int, str, list[QueryChunk]]:
        await _collect(orchestrator.stream_query(_request()))

        def cancel_this_round() -> None:
            orchestrator.mark_cancelled("conv-1")

        executor.on_claimed = cancel_this_round
        await _resume(orchestrator, "6222", CALL_ID)
        calls_after_cancel = len(caller.calls)
        state_after = _member_state(store)
        retried = await _resume(orchestrator, "6222", CALL_ID)
        return calls_after_cancel, state_after, retried

    calls_after_cancel, state_after, retried = asyncio.run(go())
    assert executor.on_claimed is None, "前置：取消钩子没被触发，本条没测到「认领之后被取消」"
    assert calls_after_cancel == 1, "前置：被取消的那一轮不应续发远端"
    assert state_after == "INPUT_REQUIRED", f"取消后等待点应仍是等输入，实为 {state_after}"
    assert not _errors(retried), retried
    assert handler.resumes == [({NODE_ID: "远端已收到卡号"}, "")]


def test_a_resumed_member_cancelled_cooperatively_is_settled_not_handed_back() -> None:
    """(10) 续轮成员被协作式取消：成员落定为失败，本地智能体不被恢复，快照不再提供这个等待点。

    取消态算稳定态，屏障照样通过；此时再把等待点还回，快照与本地智能体就对不上——下一次续接
    把补充发给远端，远端结果却回灌给一个已经拿到结果的工具。故快照里这个成员落定为失败、
    带结构化的取消结果，下一次续接以它恢复本地智能体（`ReadyBatchResume`）。

    **本流已被取消，本地智能体这一轮不被恢复**：此前本条的前置断言钉的是「结果照常回灌」，
    与上游不符（镜像评审 8e45b1788 第 2 条）。上游 `openJiuwen/agent-runtime-java` `origin/develop`
    （41e8543b）`A2AEnabledServeOrchestrator.streamQuery` 的循环条件 `!handle.isCancelled()` 在批次
    交回续跑请求后不成立即退出、不调 Core；`RemoteInvocationBatchMapper.toolResult` 对非完成成员
    回 `{ok:false, code, message, remoteAgentId}`。类别是本地起因的 `REMOTE_CANCELLED`，照上游
    `RemoteInvocationDispatcher` 在宿主停机时对本地取消成员的写法；远端取消终态的 `REMOTE_CANCELED`
    （`resultCategory`）是另一种起因，两者不得同值（待修清单 N54）。
    """
    release, entered = asyncio.Event(), asyncio.Event()

    async def cancelled_step(delegation: RemoteDelegation) -> MemberOutcome:
        entered.set()
        await release.wait()
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_CANCELED, content="cancelled")

    handler = _Handler(first=[_delegation_chunk()])
    orchestrator, executor, _, store = _assemble(handler, script=[_pending(), cancelled_step])

    async def go() -> tuple[str, object]:
        await _collect(orchestrator.stream_query(_request()))
        consumer = asyncio.ensure_future(_resume(orchestrator, "6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        orchestrator.mark_cancelled("conv-1")
        release.set()
        await asyncio.wait_for(consumer, timeout=5)
        verdict = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        return _member_state(store), verdict

    state, verdict = asyncio.run(go())
    assert handler.resumes == [], f"本流已取消，本地智能体不应被批次结果恢复：{handler.resumes}"
    assert state == "FAILED", f"取消态成员应落定为失败，实为 {state}"
    assert isinstance(verdict, ReadyBatchResume), f"已落定的成员不应再作为等待点续发：{verdict!r}"
    [settled] = verdict.results
    assert settled.value == {
        "ok": False, "code": "REMOTE_CANCELLED", "message": "cancelled", "remoteAgentId": REMOTE_AGENT,
    }, settled


def test_a_snapshot_read_failure_while_recording_a_member_does_not_overwrite_the_snapshot() -> None:
    """(11) 记录成员落态时读快照失败：原快照保持不动，不被一个新建的空影子覆盖。

    读失败若被吞成「没有影子」，写路径会新建空影子保存回去，原快照里等输入的成员条目随之消失，
    续接再也找不到远端等待点。期望值只取「读恢复之后原等待点仍在」这一件与实现无关的事实。

    第二轮的成员要求输入：它的落态必走写路径（单成员批次的已落定成员如今同样写快照，
    见镜像评审 8e45b1788 第 3 条；这里保留要求输入的形态，不依赖那条）。

    第二轮本身整批失败（成员落态写不进快照，照上游 `finishBatchIfSettled` 的 `completeExceptionally`），
    本条不判它，只判原快照没被覆盖。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: PLC0415
        RemoteBatchSnapshotWriteFailed,
    )

    async def go() -> object:
        store = _Store()
        caller = _Caller([_pending(), _pending()])
        executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
        caller.executor = executor
        await executor.run_batch(
            [RemoteDelegation(tool_call_id=CALL_ID, agent_id=REMOTE_AGENT, node_id=NODE_ID)],
            parent_task_id=PARENT_TASK,
            agent_id=LOCAL_AGENT,
        )
        caller.register = False
        store.fail_reads = True
        with pytest.raises(RemoteBatchSnapshotWriteFailed):
            await executor.run_batch(
                [RemoteDelegation(tool_call_id="call-2", agent_id=REMOTE_AGENT, node_id="node-2")],
                parent_task_id=PARENT_TASK,
                agent_id=LOCAL_AGENT,
            )
        store.fail_reads = False
        return await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )

    verdict = asyncio.run(go())
    assert isinstance(verdict, tuple) and len(verdict) == 1, f"读失败后原等待点应仍在，实得 {verdict!r}"
    assert verdict[0].tool_call_id == CALL_ID


def test_a_continuation_cut_off_inside_the_executor_hands_the_wait_point_back() -> None:
    """(12) 续轮成员在途时批次任务被撤销：执行端口自己释放认领，等待点可再续。

    只装执行端口、不经编排层——编排层收尾时也会补一次还回，经它装配就分不出是谁还回的。
    期望值只取「撤销时没有任何结果到达本地，等待点应可再续」这一件与实现无关的事实。
    """

    async def go() -> tuple[str, object]:
        store = _Store()
        entered, never = asyncio.Event(), asyncio.Event()
        caller = _Caller([_pending(), _blocking(entered, never, "不会到达")])
        executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
        caller.executor = executor
        await executor.run_batch(
            [RemoteDelegation(tool_call_id=CALL_ID, agent_id=REMOTE_AGENT, node_id=NODE_ID)],
            parent_task_id=PARENT_TASK,
            agent_id=LOCAL_AGENT,
        )
        continuation = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        assert isinstance(continuation, tuple), f"前置：应命中等待点，实得 {continuation!r}"
        batch = asyncio.ensure_future(
            executor.run_batch(list(continuation), parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT)
        )
        await asyncio.wait_for(entered.wait(), timeout=5)
        held = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        assert isinstance(held, RemoteContinuationRejected), f"前置：续轮在途时等待点应被占住，实得 {held!r}"
        batch.cancel()
        with pytest.raises(asyncio.CancelledError):
            await batch
        retried = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id=CALL_ID
        )
        return _member_state(store), retried

    state, retried = asyncio.run(go())
    assert state == "INPUT_REQUIRED"
    assert isinstance(retried, tuple) and len(retried) == 1, f"撤销后等待点应可再续，实得 {retried!r}"
    assert retried[0].remote_task_id == REMOTE_TASK


# ── 同批两个成员：超时成员的结果与定向续轮的在途判定 ──────────────────────

NODE_B = "node-2"
CALL_B = "call-2"


def _two_delegation_chunks() -> list[QueryChunk]:
    """同轮两个远端委派：`CALL_ID`（节点 `NODE_ID`）与 `CALL_B`（节点 `NODE_B`）。"""
    return [
        _delegation_chunk(),
        QueryChunk.of_interrupt(
            interaction_id=NODE_B,
            delegation=RemoteDelegation(
                tool_call_id=CALL_B,
                agent_id=REMOTE_AGENT,
                tool_name=REMOTE_AGENT,
                arguments={"query": "查账单"},
                node_id=NODE_B,
            ),
        ),
    ]


def _by_call(steps: dict[str, _Step]) -> _Step:
    """同轮成员并发发起，按委托关联键分派脚本，不依赖发起先后。"""

    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return await steps[delegation.tool_call_id](delegation)

    return step


def _timed_out() -> _Step:
    """成员调用器捕获本地超时后给出的结果形态（`member_caller.py` 对超时异常的归结）。"""

    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_FAILED,
            content="远端调用超时",
            error_code=CATEGORY_TIMEOUT,
        )

    return step


def _targeted_resume(orchestrator: ServeOrchestrator, inputs: dict[str, str]) -> Awaitable[list[QueryChunk]]:
    """带定向输入的续接。定向输入由入站适配层写进请求，这里照它写入的键构造。"""
    request = ServeRequest(
        conversation_id="conv-1",
        metadata={ServeRequest.REMOTE_TOOL_INPUTS_META_KEY: dict(inputs)},
    ).with_task_id(PARENT_TASK)
    return _collect(
        orchestrator.resume_query(request, ResumeInput(user_supplement="".join(inputs.values())))
    )


def test_a_member_that_timed_out_is_carried_into_the_continuation_backfill() -> None:
    """(14) 同轮 A 要求输入、B 本地超时：续接 A 之后本地智能体拿到整个批次，B 的超时结果在其中。

    B 的回灌值取上游 `RemoteInvocationBatchMapper` 的失败结果形态 `{ok:false, code, ...}`，
    超时类别取上游 `resultCategory` 对超时的原值 `REMOTE_TIMEOUT`。
    """
    handler = _Handler(first=_two_delegation_chunks())
    first_round = _by_call({CALL_ID: _pending(), CALL_B: _timed_out()})
    orchestrator, _, _, _ = _assemble(handler, script=[first_round, first_round, _completed("远端已收到卡号")])

    async def go() -> list[QueryChunk]:
        await _collect(orchestrator.stream_query(_request()))
        return await _resume(orchestrator, "6222", CALL_ID)

    chunks = asyncio.run(go())
    assert not _errors(chunks), chunks
    assert len(handler.resumes) == 1, handler.resumes
    keyed, _ = handler.resumes[0]
    assert set(keyed) == {NODE_ID, NODE_B}, f"本地智能体以半个批次恢复：{sorted(keyed)}"
    assert keyed[NODE_ID] == "远端已收到卡号"
    timed_out = keyed[NODE_B]
    assert isinstance(timed_out, dict), timed_out
    assert timed_out.get("ok") is False and timed_out.get("code") == "REMOTE_TIMEOUT", timed_out


def test_a_second_resume_while_a_targeted_continuation_is_in_flight_is_rejected() -> None:
    """(15) A、B 都在等；定向续接 A 在途期间又来一条未定向的续接：以 `REMOTE_BATCH_ALREADY_ACTIVE` 拒绝。

    续发在途期间快照上 A、B 都仍是等输入（认领只记在进程内）。第二条续接若被放行，就是同一父任务上
    的第二个活动批次（上游 `registerBatch` 拒 `REMOTE_BATCH_ALREADY_ACTIVE`）：两条各自结算时都看不到
    对方，B 会被第一条当成「仍在等」再暴露一次，本地智能体的恢复次数也不再确定。
    本仓先查进程内认领、再核对目标，故这里报在途冲突（见 `waiting_member` 文档的形态差异）。
    """
    handler = _Handler(first=_two_delegation_chunks())
    first_round = _by_call({CALL_ID: _pending(), CALL_B: _pending()})
    orchestrator, _, caller, store = _assemble(handler, script=[first_round, first_round])

    async def go() -> tuple[list[QueryChunk], list[QueryChunk]]:
        await _collect(orchestrator.stream_query(_request()))
        entered, release = asyncio.Event(), asyncio.Event()
        caller.extend([_blocking(entered, release, "远端已收到卡号")])
        first = asyncio.ensure_future(_targeted_resume(orchestrator, {CALL_ID: "6222"}))
        await asyncio.wait_for(entered.wait(), timeout=5)
        second = await asyncio.wait_for(_resume(orchestrator, "1234", ""), timeout=5)
        release.set()
        return await asyncio.wait_for(first, timeout=5), second

    first, second = asyncio.run(go())
    assert [e.code for e in _errors(second)] == ["REMOTE_BATCH_ALREADY_ACTIVE"], second
    assert _member_state(store, CALL_B) == "INPUT_REQUIRED", "B 不应被第二条续接占住"
    assert _interrupt_call_ids(first) == [CALL_B], first
    assert handler.resumes == [], "B 仍在等，本地智能体不应被恢复"


def test_a_targeted_continuation_cancelled_before_it_runs_hands_every_wait_point_back() -> None:
    """(16) 一条续接定向占住 A 与 B、开跑前被协作式取消：认领释放，两个等待点仍是等输入，重试照常续上。"""
    handler = _Handler(first=_two_delegation_chunks())
    store = _Store()
    first_round = _by_call({CALL_ID: _pending(), CALL_B: _pending()})
    again = _by_call({CALL_ID: _completed("A 已收到"), CALL_B: _completed("B 已收到")})
    caller = _Caller([first_round, first_round, again, again])
    executor = _CancelOnClaimExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> tuple[tuple[str, str], int, list[QueryChunk]]:
        await _collect(orchestrator.stream_query(_request()))

        def cancel_this_round() -> None:
            orchestrator.mark_cancelled("conv-1")

        executor.on_claimed = cancel_this_round
        await _targeted_resume(orchestrator, {CALL_ID: "6222", CALL_B: "1234"})
        states = (_member_state(store, CALL_ID), _member_state(store, CALL_B))
        calls_after_cancel = len(caller.calls)
        retried = await _targeted_resume(orchestrator, {CALL_ID: "6222", CALL_B: "1234"})
        return states, calls_after_cancel, retried

    states, calls_after_cancel, retried = asyncio.run(go())
    assert executor.on_claimed is None, "前置：取消钩子没被触发，本条没测到「认领之后被取消」"
    assert calls_after_cancel == 2, "前置：被取消的那一轮不应续发远端（首轮两个成员各一次）"
    assert states == ("INPUT_REQUIRED", "INPUT_REQUIRED"), f"取消后两个等待点都应仍是等输入，实为 {states}"
    assert not _errors(retried), retried
    assert handler.resumes == [({NODE_ID: "A 已收到", NODE_B: "B 已收到"}, "")]
