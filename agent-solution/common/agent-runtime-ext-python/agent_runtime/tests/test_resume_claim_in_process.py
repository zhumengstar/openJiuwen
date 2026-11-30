# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""续接认领只记在进程内的判据（Feat-Func-004b 续轮输入路由，清单 B23）。

## 判什么

续接认领远端等待点时，「这个等待点正被哪条续接推进」只记在执行器实例的内存里，
**不写进批次快照**。于是：

1. 进程在续发途中崩溃（不走任何收尾），新进程以同一存储重建执行器后，这个等待点仍能续上；
2. 同一进程里第二条并发续接被拒（`REMOTE_BATCH_ALREADY_ACTIVE`），锚点为空、指向别处、
   或占着的成员已被回调改掉等输入态时都拒；
3. 续接落定（哪怕远端再次要求输入）后认领释放，下一条续接照常推进。

## 期望值来源（不由被测代码推出）

- 上游 `openJiuwen/agent-runtime-java` `origin/develop`（4642486e）
  `service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/RemoteInvocationCoordinatorState.java`：
  活动批次表 `activeByParent` 与核心续接认领表 `coreResumeClaims` 都是实例字段，进程重启即清空；
- 同目录 `RemoteInvocationBatchCoordinator.java` 的 `resumeWaitingBatch`：选中成员置 `QUEUED`
  的是从快照还原出来的**内存批次对象**，本方法不调 `saveShadow`；快照只在成员落定后由
  `resolveSettledBatch`／`recoverShadow` 整份重写。故续接在途期间快照里该成员仍是 `INPUT_REQUIRED`；
- 同仓 `service/agent-service-app/src/test/java/com/openjiuwen/service/app/orchestrator/HostedRemoteRecoveryTest.java`
  的 `rebuiltCoordinatorsRecoverOnlyFromTheirOwnSerializedSnapshots`：以同一存储重建的协调器从快照恢复；
- 合并请求 577 上 Committer 的意见：锚点缺失或指向别处时，只要同批有成员正被续接占着，就拒第二条续接。

## 怎样才会失败

- 认领时把成员改写为排队并落盘 → 崩溃后重建那条红（新进程看不到等输入的成员）；
- 认领表查不到（或只在「有等输入成员」那一支查）→ 并发那几条红；
- 续接落定后不释放认领 → 「再次要求输入仍可续」那条红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Awaitable, Callable, Optional

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.shadow import shadow_task_id
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.tests.doubles import ConformingHandler, RecordingTaskStore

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


class _Caller:
    """远端成员调用替身：按脚本逐次给结果；拿到远端标识即经执行器登记成员（生产的成员调用件同一时机登记）。"""

    def __init__(self, script: list[_Step]) -> None:
        self._script = list(script)
        self.executor: Optional[RemoteBatchExecutor] = None
        self.calls: list[RemoteDelegation] = []

    def extend(self, steps: list[_Step]) -> None:
        self._script.extend(steps)

    async def __call__(self, delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        self.calls.append(delegation)
        step = self._script.pop(0)
        if self.executor is not None:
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


class _Handler(ConformingHandler):
    """本地智能体替身：首轮按 `first` 产出；续接时记下（回灌映射, 用户原文），回灌续接给终答。"""

    agent_id = LOCAL_AGENT

    def __init__(self, first: list[QueryChunk]) -> None:
        super().__init__()
        self._first = first
        self.resumes: list[tuple[dict, str]] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if not request.is_resume:
            for chunk in self._first:
                yield chunk
            return
        self.resumes.append((request.resume_keyed_results, request.resume_user_supplement))
        yield QueryChunk.of_final_answer("本地终答")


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


class _Process:
    """一个进程里的装配：本地智能体、成员调用、执行器、编排层。`store` 由调用方给，两个进程共用。"""

    def __init__(self, store: RecordingTaskStore, script: list[_Step], first: Optional[list[QueryChunk]] = None) -> None:
        self.handler = _Handler(first=first if first is not None else [_delegation_chunk()])
        self.caller = _Caller(script)
        self.executor = RemoteBatchExecutor(self.caller, task_store=store, task_factory=_Task)
        self.caller.executor = self.executor
        self.orchestrator = ServeOrchestrator(self.handler, batch_runner=self.executor)

    def start(self) -> Awaitable[list[QueryChunk]]:
        return _collect(self.orchestrator.stream_query(_request()))

    def resume(self, supplement: str, anchor: str) -> Awaitable[list[QueryChunk]]:
        return _collect(
            self.orchestrator.resume_query(
                _request(), ResumeInput(user_supplement=supplement, recovery_point_id=anchor)
            )
        )


def _request() -> ServeRequest:
    return ServeRequest(conversation_id="conv-1").with_task_id(PARENT_TASK)


async def _collect(stream) -> list[QueryChunk]:  # noqa: ANN001
    return [chunk async for chunk in stream]


def _error_codes(chunks: list[QueryChunk]) -> list[str]:
    return [chunk.code for chunk in chunks if chunk.type == QueryChunk.TYPE_ERROR]


def _member(store: RecordingTaskStore, call_id: str = CALL_ID) -> dict:
    """批次快照里该成员的条目。键名取数据架构视图的快照字段与上游 Member 字段名。"""
    task = store.tasks[shadow_task_id(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT)]
    members = json.loads(task.metadata["_remote_batch"])["members"]
    return next(m for m in members if m["toolCallId"] == call_id)


async def _abandon(future: "asyncio.Future") -> None:
    """测试收尾：把被「崩溃」掐住的那条续接撤掉，免得事件循环关闭时留下挂起的任务。"""
    future.cancel()
    try:
        await future
    except asyncio.CancelledError:
        pass


def test_a_new_process_resumes_a_wait_point_whose_continuation_died_with_the_old_process() -> None:
    """进程 A 在续发远端途中崩溃，进程 B 以同一存储重建：客户端重试续接，B 续上原远端 Task。

    「崩溃」= A 的续接停在远端调用里，**不走任何收尾**（不撤销、不还回）。期望值取上游：
    认领只在进程内（`RemoteInvocationCoordinatorState` 的实例字段），快照在续接在途期间不被改写
    （`resumeWaitingBatch` 不调 `saveShadow`），重建的协调器从快照恢复
    （`HostedRemoteRecoveryTest.rebuiltCoordinatorsRecoverOnlyFromTheirOwnSerializedSnapshots`）。

    最终出口三处：B 这一轮对外没有错误帧；B 的远端调用带首轮远端任务标识与这一轮的补充；
    B 的本地智能体以远端结果回灌恢复。
    """
    store = RecordingTaskStore()
    entered, never = asyncio.Event(), asyncio.Event()
    process_a = _Process(store, [_pending(), _blocking(entered, never, "不会到达")])

    async def go() -> tuple[dict, list[QueryChunk], _Process]:
        await process_a.start()
        crashed = asyncio.ensure_future(process_a.resume("6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        during = _member(store)
        process_b = _Process(store, [_completed("远端已收到卡号")], first=[])
        chunks = await asyncio.wait_for(process_b.resume("6222", CALL_ID), timeout=5)
        await _abandon(crashed)
        return during, chunks, process_b

    during, chunks, process_b = asyncio.run(go())
    assert during["state"] == "INPUT_REQUIRED", (
        f"续接在途期间快照里的等待点被改写成了 {during['state']!r}：进程一崩溃，新进程就看不到这个等待点"
    )
    assert _error_codes(chunks) == [], f"新进程续不上崩溃前被占住的等待点：{chunks}"
    assert [(d.remote_task_id, d.arguments) for d in process_b.caller.calls] == [(REMOTE_TASK, {"query": "6222"})]
    assert process_b.handler.resumes == [({NODE_ID: "远端已收到卡号"}, "")]


def test_a_concurrent_second_continuation_is_rejected_even_without_an_anchor() -> None:
    """同一进程里续接在途，第二条续接锚点为空：拒绝 `REMOTE_BATCH_ALREADY_ACTIVE`，远端只被续发一次。

    这条同时钉住「拒绝来自进程内认领，不来自快照」：第二条到达时快照里的成员仍是等输入
    （上游 `resumeWaitingBatch` 不落盘），只看快照会把它当成一个空闲的等待点再续发一次。
    """
    store = RecordingTaskStore()
    process = _Process(store, [_pending()])

    async def go() -> tuple[str, list[QueryChunk], list[QueryChunk]]:
        await process.start()
        entered, release = asyncio.Event(), asyncio.Event()
        process.caller.extend([_blocking(entered, release, "远端已收到卡号")])
        first = asyncio.ensure_future(process.resume("6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        state_during = _member(store)["state"]
        second = await asyncio.wait_for(process.resume("6222", ""), timeout=5)
        release.set()
        return state_during, await asyncio.wait_for(first, timeout=5), second

    state_during, first, second = asyncio.run(go())
    assert state_during == "INPUT_REQUIRED", f"前提：续接在途期间快照不被改写，实为 {state_during!r}"
    assert _error_codes(second) == ["REMOTE_BATCH_ALREADY_ACTIVE"], second
    assert _error_codes(first) == [], first
    assert len([d for d in process.caller.calls if d.remote_task_id]) == 1, "同一等待点只应续发一次"
    assert process.handler.resumes == [({NODE_ID: "远端已收到卡号"}, "")], "第二条续接不应落到本地智能体"


def test_a_second_continuation_is_rejected_after_a_callback_moved_the_held_member_off_input_required() -> None:
    """续接在途期间推送回调把被占着的成员改成了完成；此时锚点指向别处的第二条续接仍被拒，不交本地。

    这是 Committer 意见里「锚点认不出也要拒」的那一支里最难的形态：快照里已经**没有**等输入的成员，
    锚点也不在快照里——只看快照的话它与「远端批次早已落定、本地智能体自己中断」一模一样，
    会把这句补充交给本地智能体，而第一条续接还没回灌。拒绝只能靠进程内的认领。
    回调按上游 `recoverShadow` 照常应用（成员不是完成态）。
    """
    store = RecordingTaskStore()
    process = _Process(store, [_pending()])
    callback = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": REMOTE_TASK, "status": {"state": "TASK_STATE_COMPLETED"},
                            "artifacts": [{"parts": [{"kind": "text", "text": "回调结果"}]}]}},
    }

    async def go() -> tuple[bool, str, list[QueryChunk], list[QueryChunk]]:
        await process.start()
        entered, release = asyncio.Event(), asyncio.Event()
        process.caller.extend([_blocking(entered, release, "远端已收到卡号")])
        first = asyncio.ensure_future(process.resume("6222", CALL_ID))
        await asyncio.wait_for(entered.wait(), timeout=5)
        claimed = await process.executor.claim_callback(REMOTE_TASK, callback)
        state_after_callback = _member(store)["state"]
        second = await asyncio.wait_for(process.resume("北京", "client-tool-call-1"), timeout=5)
        release.set()
        return claimed, state_after_callback, await asyncio.wait_for(first, timeout=5), second

    claimed, state_after_callback, first, second = asyncio.run(go())
    assert claimed is True
    assert state_after_callback == "COMPLETED", f"前提：回调已把成员改为完成，实为 {state_after_callback!r}"
    assert _error_codes(second) == ["REMOTE_BATCH_ALREADY_ACTIVE"], second
    assert _error_codes(first) == [], first
    assert [supplement for _, supplement in process.handler.resumes] == [""], (
        f"第二条续接的补充被交给了本地智能体：{process.handler.resumes}"
    )


def test_a_continuation_that_ends_in_input_required_again_releases_the_claim() -> None:
    """续接落定后认领释放：远端再次要求输入，下一条续接照常续上同一个远端 Task。

    上游 `finishBatchIfSettled` 在批次落定时 `removeBatch`；不释放，这个等待点在本进程里此后恒被判
    「已被另一条续接推进」。最终出口：两轮续接都没有错误帧，远端两次都以原任务标识收到各自的补充，
    本地智能体只在第二轮远端完成后被回灌一次。
    """
    store = RecordingTaskStore()
    process = _Process(store, [_pending(), _pending(), _completed("远端已收到验证码")])

    async def go() -> tuple[list[QueryChunk], str, list[QueryChunk]]:
        await process.start()
        first = await asyncio.wait_for(process.resume("6222", CALL_ID), timeout=5)
        state_between = _member(store)["state"]
        second = await asyncio.wait_for(process.resume("123456", CALL_ID), timeout=5)
        return first, state_between, second

    first, state_between, second = asyncio.run(go())
    assert _error_codes(first) == [], first
    assert state_between == "INPUT_REQUIRED"
    assert _error_codes(second) == [], f"上一条续接已落定，认领应已释放：{second}"
    assert [(d.remote_task_id, d.arguments) for d in process.caller.calls[1:]] == [
        (REMOTE_TASK, {"query": "6222"}),
        (REMOTE_TASK, {"query": "123456"}),
    ]
    assert process.handler.resumes == [({NODE_ID: "远端已收到验证码"}, "")]
