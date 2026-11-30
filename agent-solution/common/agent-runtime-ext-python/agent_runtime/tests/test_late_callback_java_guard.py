# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""迟到回调的守卫只跳过已完成的成员（Feat-Func-004b §4.8.2）。

## 判什么

推送回调按远端任务标识认领到成员之后，**只有成员已完成时按空操作收掉**；成员是失败、
超时、等输入（包括已被一次回调认领过的）时，迟到回调的结果照样改写它。已完成的成员被一条迟到的
「要求输入」回调改回等输入、重新提供等待点，是合并请求 577 上 Committer 给出的复现，必须仍被拒绝。

## 期望值来源（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（4642486e）
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java`
的 `recoverShadow`：

```java
Member member = matched.get();
if (member.state == MemberState.COMPLETED) {
    return true;
}
batchMapper.applyOutcome(member, batchMapper.callbackOutcome(task), null);
```

回调结果到成员状态的映射取同目录 `RemoteInvocationBatchMapper.java` 的 `callbackOutcome` 与
`applyOutcome`：远端要求输入即 `INPUT_REQUIRED`，完成即 `COMPLETED`，其余为 `FAILED`。
上游 `resume`／`resumeWaitingBatch` 从快照里挑等输入的成员续发，故一个被迟到回调改回等输入的
非完成成员，下一次续接会续发它。

## 影子什么时候还在

上游在本地智能体以批次结果续跑完成时删影子（`completeResume`），此后迟到回调认领不到任何成员。
本文件判的守卫只在删除之前起作用：批次已落定、本地智能体还没续跑完。故除 Committer 复现那条走完整一轮外，
其余各条直接跑批次、停在这段时间里。删除之后的行为由 `test_shadow_deleted_after_continuation.py` 判。

## 怎样才会失败

- 守卫改回「完成、失败、超时都跳过」→ 失败与超时那几条红；
- 守卫改回「看 `settled`」→ 被回调认领过的等输入成员那条、本地超时那条红；
- 守卫整个去掉 → 已完成成员那一组参数红；
- 续跑完成后不删影子 → Committer 复现那条红。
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
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.tests.doubles import ConformingHandler, RecordingTaskStore

PARENT_TASK = "parent-1"
LOCAL_AGENT = "local-agent"
REMOTE_AGENT = "remote-agent"
#: 两个成员的委托关联键、远端任务标识、回灌定位键。
REMOTE_IDS = {"a": "remote-a", "b": "remote-b"}
NODES = {"a": "node-a", "b": "node-b"}

_Step = Callable[[RemoteDelegation], Awaitable[MemberOutcome]]


class _Task:
    def __init__(self) -> None:
        self.id = ""
        self.metadata: dict = {}


class _Caller:
    """远端成员调用替身：每个成员按各自的脚本给结果；拿到远端标识即经执行器登记（生产的成员调用件同一时机登记）。"""

    def __init__(self, scripts: dict[str, list[_Step]]) -> None:
        self._scripts = {call: list(steps) for call, steps in scripts.items()}
        self.executor: Optional[RemoteBatchExecutor] = None
        self.calls: list[RemoteDelegation] = []

    async def __call__(self, delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        self.calls.append(delegation)
        step = self._scripts[delegation.tool_call_id].pop(0)
        if self.executor is not None:
            await self.executor.on_member_remote_id(
                delegation.tool_call_id, delegation.remote_task_id or REMOTE_IDS[delegation.tool_call_id]
            )
        return await step(delegation)


def _completed(text: str) -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content=text)

    return step


def _failed(text: str, *, error_code: str = "REMOTE_ERROR") -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_FAILED, content=text, error_code=error_code
        )

    return step


class _Handler(ConformingHandler):
    """本地智能体替身：首轮委派 a、b 两个远端；拿到回灌后自己再中断一次（锚点 `local`）；客户端续接给终答。"""

    agent_id = LOCAL_AGENT

    def __init__(self) -> None:
        super().__init__()
        self.resumes: list[tuple[dict, str]] = []
        #: 给了就在被回灌恢复那一刻读快照成员（委托关联键 → 条目），依次记进 `members_at_backfill`。
        #: **只能在这一刻读**：这一轮续跑正常结束后影子即被删除（上游 `completeResume`）。
        self.store: Optional[RecordingTaskStore] = None
        self.members_at_backfill: list[dict[str, dict]] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.resume_keyed_results and self.store is not None:
            task = self.store.tasks.get(_shadow_id())
            members = json.loads(task.metadata["_remote_batch"])["members"] if task is not None else []
            self.members_at_backfill.append({m["toolCallId"]: m for m in members})
        if not request.is_resume:
            for call in ("a", "b"):
                yield QueryChunk.of_interrupt(
                    interaction_id=NODES[call],
                    delegation=RemoteDelegation(
                        tool_call_id=call, agent_id=REMOTE_AGENT, tool_name=REMOTE_AGENT,
                        arguments={"query": f"查询 {call}"}, node_id=NODES[call],
                    ),
                )
            return
        self.resumes.append((request.resume_keyed_results, request.resume_user_supplement))
        if request.resume_keyed_results and len(self.resumes) == 1:
            yield QueryChunk.of_interrupt(content="请确认是否继续", interaction_id="local")
            return
        yield QueryChunk.of_final_answer("本地终答")


def _task_payload(remote_task_id: str, state: str, *, text: str = "") -> dict:
    """推送回调的线级载荷：`{"jsonrpc", "result": {"task": ...}}`，状态与产物在任务之下。"""
    task: dict = {"id": remote_task_id, "context_id": "ctx", "status": {"state": state}}
    if text:
        task["artifacts"] = [{"parts": [{"kind": "text", "text": text}]}]
    return {"jsonrpc": "2.0", "result": {"task": task}}


def _request() -> ServeRequest:
    return ServeRequest(conversation_id="conv-1").with_task_id(PARENT_TASK)


async def _collect(stream) -> list[QueryChunk]:  # noqa: ANN001
    return [chunk async for chunk in stream]


def _resume(orchestrator: ServeOrchestrator, supplement: str, anchor: str) -> Awaitable[list[QueryChunk]]:
    return _collect(
        orchestrator.resume_query(_request(), ResumeInput(user_supplement=supplement, recovery_point_id=anchor))
    )


def _error_codes(chunks: list[QueryChunk]) -> list[str]:
    return [chunk.code for chunk in chunks if chunk.type == QueryChunk.TYPE_ERROR]


def _shadow_id() -> str:
    return shadow_task_id(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT)


def _member(store: RecordingTaskStore, call: str) -> dict:
    task = store.tasks[_shadow_id()]
    members = json.loads(task.metadata["_remote_batch"])["members"]
    return next(m for m in members if m["toolCallId"] == call)


def _assemble(scripts: dict[str, list[_Step]]) -> tuple[ServeOrchestrator, RemoteBatchExecutor, _Caller, RecordingTaskStore, _Handler]:
    store = RecordingTaskStore()
    caller = _Caller(scripts)
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor
    handler = _Handler()
    return ServeOrchestrator(handler, batch_runner=executor), executor, caller, store, handler


# ── 已完成的成员：迟到回调是空操作（Committer 在合并请求 577 上的复现）──────────


def test_committer_repro_a_late_input_required_callback_does_not_reopen_a_completed_member() -> None:
    """两成员批次同步完成（a 为完成），本地智能体续跑后自己中断；a 的迟到「要求输入」回调不重开等待点。

    最终出口：本地智能体被回灌恢复那一刻快照里 a 是完成、带回灌值；这一轮续跑结束后影子已删除
    （上游 `completeResume`），推送接收端拿到的认领结论为未认领（上游 `recoverCallback` 找不到影子
    时返回假）；`waiting_member(..., tool_call_id='local')` 不交出 a 的续接；客户端对本地中断的续接
    落到本地智能体、远端不再被调用。批次仍在时的空操作守卫另由下一条判。
    """
    orchestrator, executor, caller, store, handler = _assemble(
        {"a": [_completed("ok-a")], "b": [_completed("ok-b")]}
    )
    handler.store = store

    async def go() -> tuple[bool, object, list[QueryChunk]]:
        first = await _collect(orchestrator.stream_query(_request()))
        assert _error_codes(first) == [], first
        assert _shadow_id() not in store.tasks, "本地智能体续跑完成后影子应被删除"
        claimed = await executor.claim_callback(
            REMOTE_IDS["a"], _task_payload(REMOTE_IDS["a"], "TASK_STATE_INPUT_REQUIRED")
        )
        verdict = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="local"
        )
        return claimed, verdict, await _resume(orchestrator, "确认", "local")

    claimed, verdict, chunks = asyncio.run(go())
    before = handler.members_at_backfill[0]["a"]
    assert (before["state"], before.get("settled", False), before.get("result")) == ("COMPLETED", False, "ok-a"), (
        f"前提：同步完成的成员应为完成、未被回调认领、带回灌值，实为 {before}"
    )
    assert claimed is False, "影子已删除，迟到回调不应被认领"
    assert _shadow_id() not in store.tasks, "迟到回调重建了影子"
    assert verdict is None, f"已完成的成员被重新当成等待点：{verdict!r}"
    assert _error_codes(chunks) == [], chunks
    assert len(caller.calls) == 2, "对本地中断的续接不应再调用远端"
    assert handler.resumes == [({"node-a": "ok-a", "node-b": "ok-b"}, ""), ({}, "确认")]


@pytest.mark.parametrize(
    "late",
    [
        _task_payload("remote-a", "TASK_STATE_INPUT_REQUIRED"),
        _task_payload("remote-a", "TASK_STATE_FAILED", text="远端事后报错"),
        _task_payload("remote-a", "TASK_STATE_COMPLETED", text="另一份结果"),
    ],
    ids=["late-input-required", "late-failed", "late-completed-other-text"],
)
def test_any_late_callback_on_a_completed_member_leaves_it_unchanged(late: dict) -> None:
    """批次已落定、本地智能体续跑完成之前（影子还在）：已完成的成员对任何迟到回调都是空操作。

    上游在这段时间里影子处在 `READY_TO_RESUME`，`recoverShadow` 对已完成成员直接返回真。
    这里直接跑批次、不续跑本地智能体，停在这段时间里。
    """
    store = RecordingTaskStore()
    caller = _Caller({"a": [_completed("ok-a")], "b": [_completed("ok-b")]})
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor

    async def go() -> tuple[dict, bool, dict, object]:
        await _prior_first_round(executor)
        before = _member(store, "a")
        claimed = await executor.claim_callback(REMOTE_IDS["a"], late)
        verdict = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="local"
        )
        return before, claimed, _member(store, "a"), verdict

    before, claimed, after, verdict = asyncio.run(go())
    assert before["state"] == "COMPLETED", before
    assert claimed is True
    assert after == before, f"迟到回调改写了已完成的成员：\n改写前 {before}\n改写后 {after}"
    assert verdict is None, f"已完成的成员被重新当成等待点：{verdict!r}"


# ── 非完成的成员：照上游 applyOutcome 改写 ──────────────────────────


def test_a_late_input_required_callback_reopens_a_failed_member_while_the_batch_is_still_pending() -> None:
    """批次已落定、本地智能体续跑完成之前（影子还在）：a 失败、b 完成，a 的迟到「要求输入」回调把 a 改回等输入。

    上游 `recoverShadow` 只跳过完成态，失败的 a 照 `applyOutcome` 落为 `INPUT_REQUIRED`；
    上游 `resumeWaitingBatch` 挑中这个唯一等输入的成员续发，续发带原远端任务标识。
    最终出口：推送接收端得到「已认领」；快照里 a 为等输入；`waiting_member` 交出 a、带原远端任务标识。

    本地智能体续跑完成后影子即被删除（上游 `completeResume`），此后的迟到回调认领不到、
    不再重开等待点——那一段由 `test_shadow_deleted_after_continuation.py` 判。
    """
    store = RecordingTaskStore()
    caller = _Caller({"a": [_failed("远端连接中断")], "b": [_completed("ok-b")]})
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor

    async def go() -> tuple[str, bool, str, object]:
        await _prior_first_round(executor)
        before = _member(store, "a")["state"]
        claimed = await executor.claim_callback(
            REMOTE_IDS["a"], _task_payload(REMOTE_IDS["a"], "TASK_STATE_INPUT_REQUIRED")
        )
        after = _member(store, "a")["state"]
        verdict = await executor.waiting_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="local"
        )
        return before, claimed, after, verdict

    before, claimed, after, verdict = asyncio.run(go())
    assert before == "FAILED", f"前提：同步失败的成员应为失败，实为 {before!r}"
    assert claimed is True
    assert after == "INPUT_REQUIRED", f"失败成员的迟到「要求输入」回调应照上游改写它，实为 {after!r}"
    assert isinstance(verdict, tuple), verdict
    assert [(d.tool_call_id, d.remote_task_id) for d in verdict] == [("a", "remote-a")]


async def _prior_first_round(executor: RemoteBatchExecutor) -> None:
    """首轮两成员批次同步落定：a 按脚本失败或本地超时（超时由 `_finalize_local_timeout` 落定并置 `settled`），b 完成。"""
    await executor.run_batch(
        [RemoteDelegation(tool_call_id=c, agent_id=REMOTE_AGENT, node_id=NODES[c]) for c in ("a", "b")],
        parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT,
    )


async def _prior_callback_input_required(executor: RemoteBatchExecutor) -> None:
    """a 已被一次推送回调认领为等输入（`settled` 为真）。"""
    await executor.register_member(
        parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="a", remote_task_id=REMOTE_IDS["a"]
    )
    assert await executor.claim_callback(REMOTE_IDS["a"], _task_payload(REMOTE_IDS["a"], "TASK_STATE_INPUT_REQUIRED"))


async def _prior_callback_failed(executor: RemoteBatchExecutor) -> None:
    """a 已被一次推送回调认领为失败（`settled` 为真）。"""
    await executor.register_member(
        parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="a", remote_task_id=REMOTE_IDS["a"]
    )
    assert await executor.claim_callback(REMOTE_IDS["a"], _task_payload(REMOTE_IDS["a"], "TASK_STATE_FAILED"))


_PRIORS = {
    "sync-failed": (_prior_first_round, {"a": [_failed("远端连接中断")], "b": [_completed("ok-b")]}, "FAILED"),
    "local-timeout": (
        _prior_first_round,
        {"a": [_failed("远端调用超时", error_code=CATEGORY_TIMEOUT)], "b": [_completed("ok-b")]},
        "TIMED_OUT",
    ),
    "callback-input-required": (_prior_callback_input_required, {}, "INPUT_REQUIRED"),
    "callback-failed": (_prior_callback_failed, {}, "FAILED"),
}


@pytest.mark.parametrize("prior", sorted(_PRIORS))
def test_a_late_completed_callback_is_applied_to_any_member_that_is_not_completed(prior: str) -> None:
    """成员处在失败、超时、等输入（含已被回调认领过）时，迟到的「完成」回调照上游 `applyOutcome` 把它改为完成。

    最终出口：推送接收端得到「已认领」；快照里 a 的状态为完成、记着这次回调的远端终态、
    标为已由回调落定。
    """
    setup, scripts, prior_state = _PRIORS[prior]
    store = RecordingTaskStore()
    caller = _Caller(scripts)
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_Task)
    caller.executor = executor

    async def go() -> tuple[dict, bool, dict]:
        await setup(executor)
        before = _member(store, "a")
        claimed = await executor.claim_callback(
            REMOTE_IDS["a"], _task_payload(REMOTE_IDS["a"], "TASK_STATE_COMPLETED", text="迟到的结果")
        )
        return before, claimed, _member(store, "a")

    before, claimed, after = asyncio.run(go())
    assert before["state"] == prior_state, f"前提：a 应处在 {prior_state}，实为 {before}"
    assert claimed is True
    assert after["state"] == "COMPLETED", f"{prior_state} 的成员收到完成回调应改为完成，实为 {after}"
    assert after.get("settled") is True
    assert (after.get("callback") or {}).get("state") == "TASK_STATE_COMPLETED", after
