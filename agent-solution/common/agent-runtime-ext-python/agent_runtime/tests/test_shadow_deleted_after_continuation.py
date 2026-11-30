# coding: utf-8
# 判据按上游 Java 同包语义组织：读执行器与存储的内部状态不构成受保护访问。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""本地智能体以批次结果续跑完成后删除批次影子（Feat-Func-004b §4.8）。

## 判什么

远端批次落定、本地智能体拿到整批结果续跑，这一轮续跑**正常结束**（结束于终答，或结束于本地智能体
自己的又一次中断）之后：

1. 批次影子从任务存储里删掉；
2. 任一成员（失败、本地超时、完成）的迟到「要求输入」回调都认领不到，不重开等待点；
3. 客户端对本地中断的续接交给本地智能体，远端不再被调用；
4. 续跑又产生的新批次不被上一个批次的删除波及，它的等待点照常续得上；
5. 续跑被取消或抛错时影子保留，批次仍在时迟到回调照常认领（上游 `abortResume` 不删影子）；
6. 只删装着这个批次的影子：影子里没有本批次任何成员时不删。

## 期望值来源（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（4642486e）
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/`：

- `A2AEnabledServeOrchestrator.runAgentAndCaptureInterrupt`：续跑流 `onComplete` 时未取消即
  `completeResume(current)`、取消即 `abortResume(current)`；`onError` 调 `abortResume`。随后才
  `handleInterrupt` 处置续跑产生的新委派——删除在新批次之前。
- `RemoteInvocationBatchCoordinator.completeResume`：请求带 `runtime.remoteToolResults` 与
  `runtime.remoteBatchId`，影子里的 `batchId` 与之相等才 `taskStore.delete(shadow.id())`；
  `abortResume` 只释放认领、不删影子。
- `RemoteInvocationBatchCoordinator.recoverCallback`：遍历影子找不到匹配成员时
  `rememberEarlyCallback(task)` 并返回假；`resume` 在没有影子时返回空，续接交本地智能体。

任务存储用协议库的 `InMemoryTaskStore`（生产同一个类），删除与否从它读回；只有远端成员调用换成按脚本给结果的替身。

## 每条怎样会失败

- 编排层不调 `complete_resume` → 一、二红；
- 删除挪到整轮之后（处置新委派之后）→ 三红：新批次的等待点被删；
- 被取消时也删 → 四红；
- 删除不核对成员 → 五红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any, Awaitable, Callable, NamedTuple, Optional, cast

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.adapters.shadow import shadow_task_id  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    CATEGORY_TIMEOUT,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

PARENT_TASK = "parent-1"
LOCAL_AGENT = "local-agent"
REMOTE_AGENT = "remote-agent"
CONVERSATION = "conv-1"
SHADOW_ID = shadow_task_id(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT)

_Step = Callable[[RemoteDelegation], Awaitable[MemberOutcome]]


def _remote_id(call: str) -> str:
    return f"remote-{call}"


def _node(call: str) -> str:
    return f"node-{call}"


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


def _pending(prompt: str) -> _Step:
    async def step(delegation: RemoteDelegation) -> MemberOutcome:
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_PENDING_INPUT, content=prompt)

    return step


class _Caller:
    """远端成员调用替身：每个成员按各自的脚本给结果；拿到远端标识即经执行器登记（生产的成员调用件同一时机登记）。"""

    def __init__(self, scripts: dict[str, list[_Step]]) -> None:
        self._scripts = {call: list(steps) for call, steps in scripts.items()}
        self.executor: Optional[RemoteBatchExecutor] = None
        self.calls: list[tuple[str, str, str]] = []

    async def __call__(self, delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        remote_task_id = delegation.remote_task_id or _remote_id(delegation.tool_call_id)
        self.calls.append((delegation.tool_call_id, delegation.remote_task_id, str(delegation.arguments.get("query", ""))))
        step = self._scripts[delegation.tool_call_id].pop(0)
        if self.executor is not None:
            await self.executor.on_member_remote_id(delegation.tool_call_id, remote_task_id)
        return await step(delegation)


def _delegation(call: str) -> QueryChunk:
    return QueryChunk.of_interrupt(
        interaction_id=_node(call),
        delegation=RemoteDelegation(
            tool_call_id=call, agent_id=REMOTE_AGENT, tool_name=REMOTE_AGENT,
            arguments={"query": f"查询 {call}"}, node_id=_node(call),
        ),
    )


class _Handler(ConformingHandler):
    """本地智能体替身。

    首轮委派 `first` 里的成员；第一次被回灌恢复时按 `after_backfill` 产出（默认自己再中断一次，锚点 `local`），
    之后的回灌与客户端续接给终答。每次被回灌恢复时读一次影子成员（委托关联键 → 状态）。
    """

    agent_id = LOCAL_AGENT

    def __init__(self, store: InMemoryTaskStore, first: list[str], after_backfill: Optional[list[QueryChunk]] = None) -> None:
        super().__init__()
        self._store = store
        self._first = first
        self._after_backfill = after_backfill
        self.resumes: list[tuple[dict, str]] = []
        self.states_at_backfill: list[dict[str, str]] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if not request.is_resume:
            for call in self._first:
                yield _delegation(call)
            return
        self.resumes.append((dict(request.resume_keyed_results), request.resume_user_supplement))
        if request.resume_keyed_results:
            self.states_at_backfill.append(await _states(self._store))
            if len(self.states_at_backfill) == 1:
                for chunk in self._after_backfill or [QueryChunk.of_interrupt(content="请确认是否继续", interaction_id="local")]:
                    yield chunk
                return
        yield QueryChunk.of_final_answer("本地终答")


async def _states(store: InMemoryTaskStore) -> dict[str, str]:
    """影子里各成员的状态；没有影子为空映射。**直接读落盘形态，不经执行器的读取件。**"""
    shadow = await store.get(SHADOW_ID, ServerCallContext())
    if shadow is None:
        return {}
    members = json.loads(shadow.metadata["_remote_batch"])["members"]
    return {m["toolCallId"]: m.get("state", "") for m in members}


def _assemble(
    scripts: dict[str, list[_Step]], first: list[str], after_backfill: Optional[list[QueryChunk]] = None
) -> tuple[ServeOrchestrator, RemoteBatchExecutor, _Caller, InMemoryTaskStore, _Handler]:
    store = InMemoryTaskStore()
    caller = _Caller(scripts)
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    handler = _Handler(store, first, after_backfill)
    return ServeOrchestrator(handler, batch_runner=executor), executor, caller, store, handler


def _request() -> ServeRequest:
    return ServeRequest(conversation_id=CONVERSATION).with_task_id(PARENT_TASK)


async def _collect(stream) -> list[QueryChunk]:  # noqa: ANN001
    return [chunk async for chunk in stream]


def _resume(orchestrator: ServeOrchestrator, supplement: str, anchor: str) -> Awaitable[list[QueryChunk]]:
    return _collect(
        orchestrator.resume_query(_request(), ResumeInput(user_supplement=supplement, recovery_point_id=anchor))
    )


def _interrupt_call_ids(chunks: list[QueryChunk]) -> list[str]:
    """中断帧里等输入成员的调用标识，按出帧与成员顺序。"""
    ids: list[str] = []
    for c in chunks:
        if c.type != QueryChunk.TYPE_INTERRUPT:
            continue
        for item in (c.public_interrupt or {}).get("items", []):
            ids.append(item["toolCallId"])
    return ids


class _AfterContinuation(NamedTuple):
    """续跑完成后逐步读到的观察值，按读取先后排列。"""

    first: list[QueryChunk]
    after_turn: object
    claims: list[bool]
    after_callbacks: object
    verdict: object
    chunks: list[QueryChunk]


def _error_codes(chunks: list[QueryChunk]) -> list[str]:
    return [chunk.code for chunk in chunks if chunk.type == QueryChunk.TYPE_ERROR]


def _input_required(call: str) -> dict:
    """推送回调的线级载荷：远端任务要求输入。"""
    return {"jsonrpc": "2.0", "result": {"task": {"id": _remote_id(call), "status": {"state": "TASK_STATE_INPUT_REQUIRED"}}}}


# ── 一、二 · 续跑完成后影子删除，任何成员的迟到回调都不重开等待点 ──────────


_KINDS = {
    "failed": ([_failed("远端连接中断")], "FAILED"),
    "local-timeout": ([_failed("远端调用超时", error_code=CATEGORY_TIMEOUT)], "TIMED_OUT"),
    "completed": ([_completed("ok-a")], "COMPLETED"),
}


@pytest.mark.parametrize("kind", sorted(_KINDS))
def test_after_the_continuation_completes_no_late_callback_reopens_a_wait_point(kind: str) -> None:
    """a 按参数落为失败、本地超时或完成，b 完成；本地智能体续跑后自己中断，这一轮结束。

    最终出口：本地智能体被回灌恢复那一刻影子在、a 的状态即参数所示（前提）；这一轮结束后
    存储里没有影子；a、b 的迟到「要求输入」回调都认领不到，也不重建影子；`waiting_member` 答
    「没有远端等待点」；客户端对本地中断的续接落到本地智能体、只带用户原文，远端不再被调用。
    """
    steps, prior_state = _KINDS[kind]
    orchestrator, executor, caller, store, handler = _assemble({"a": steps, "b": [_completed("ok-b")]}, ["a", "b"])

    async def go() -> _AfterContinuation:
        first = await _collect(orchestrator.stream_query(_request()))
        after_turn = await store.get(SHADOW_ID, ServerCallContext())
        claims = [await executor.claim_callback(_remote_id(call), _input_required(call)) for call in ("a", "b")]
        after_callbacks = await store.get(SHADOW_ID, ServerCallContext())
        verdict = await executor.waiting_member(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="local")
        return _AfterContinuation(
            first=first,
            after_turn=after_turn,
            claims=claims,
            after_callbacks=after_callbacks,
            verdict=verdict,
            chunks=await _resume(orchestrator, "确认", "local"),
        )

    first, after_turn, claims, after_callbacks, verdict, chunks = asyncio.run(go())
    assert _error_codes(first) == [], first
    assert handler.states_at_backfill[0] == {"a": prior_state, "b": "COMPLETED"}, (
        f"前提：本地智能体被回灌恢复时影子里 a 应为 {prior_state}，实为 {handler.states_at_backfill}"
    )
    assert after_turn is None, "本地智能体续跑完成后影子应被删除（上游 `completeResume`）"
    assert claims == [False, False], f"影子已删除，迟到回调不应被认领：{claims}"
    assert after_callbacks is None, "迟到回调重建了影子"
    assert verdict is None, f"续跑完成后仍交出了远端等待点：{verdict!r}"
    assert _error_codes(chunks) == [], chunks
    assert [call for call, _, _ in caller.calls] == ["a", "b"], f"对本地中断的续接不应再调用远端：{caller.calls}"
    assert handler.resumes[-1] == ({}, "确认"), handler.resumes


# ── 三 · 续跑产生的新批次不被上一个批次的删除波及 ─────────────────────


def test_a_new_batch_started_by_the_continuation_keeps_its_wait_point() -> None:
    """首轮委派 a（完成）；本地智能体被回灌恢复后又委派 c，c 要求输入。

    上游先 `completeResume` 删 a 的影子、再 `handleInterrupt` 执行 c 的批次并 `saveShadow(WAITING_INPUT)`。
    最终出口：这一轮结束后影子里只有 c、为等输入；客户端续接发给远端 c（带 c 的原远端任务标识与用户原文）；
    c 完成后本地智能体以 c 的结果被恢复；那一轮续跑结束后影子删除。
    """
    orchestrator, _, caller, store, handler = _assemble(
        {"a": [_completed("ok-a")], "c": [_pending("请提供卡号"), _completed("卡号已收到")]},
        ["a"],
        after_backfill=[_delegation("c")],
    )

    async def go() -> tuple[list[QueryChunk], dict[str, str], list[QueryChunk], object]:
        first = await _collect(orchestrator.stream_query(_request()))
        between = await _states(store)
        second = await _resume(orchestrator, "6222", _node("c"))
        return first, between, second, await store.get(SHADOW_ID, ServerCallContext())

    first, between, second, left = asyncio.run(go())
    assert _error_codes(first) == [] and _error_codes(second) == [], (first, second)
    assert _interrupt_call_ids(first) == ["c"], first
    assert between == {"c": "INPUT_REQUIRED"}, f"新批次的等待点应留在影子里、上一个批次的成员应已删除：{between}"
    assert caller.calls == [("a", "", "查询 a"), ("c", "", "查询 c"), ("c", "remote-c", "6222")], caller.calls
    assert handler.resumes == [({"node-a": "ok-a"}, ""), ({"node-c": "卡号已收到"}, "")], handler.resumes
    assert left is None, "c 的批次续跑完成后影子应被删除"


# ── 四 · 续跑被取消或抛错时影子保留 ───────────────────────────────


def test_a_cancelled_continuation_keeps_the_shadow() -> None:
    """a 失败、b 完成；本地智能体续跑途中被协作式取消（上游 `abortResume`，不删影子）。

    最终出口：取消后存储里影子仍在；a 的迟到「要求输入」回调被认领、a 改为等输入。
    """
    orchestrator, executor, _, store, _ = _assemble(
        {"a": [_failed("远端连接中断")], "b": [_completed("ok-b")]},
        ["a", "b"],
        after_backfill=[QueryChunk.of_chunk({"content": "处理中"}), QueryChunk.of_final_answer("不该到这里")],
    )

    async def go() -> tuple[object, bool, dict[str, str]]:
        async for chunk in orchestrator.stream_query(_request()):
            if chunk.type == QueryChunk.TYPE_CHUNK:
                orchestrator.mark_cancelled(CONVERSATION)
        kept = await store.get(SHADOW_ID, ServerCallContext())
        claimed = await executor.claim_callback(_remote_id("a"), _input_required("a"))
        return kept, claimed, await _states(store)

    kept, claimed, states = asyncio.run(go())
    assert kept is not None, "续跑被取消时影子不应被删除（上游 `abortResume`）"
    assert claimed is True
    assert states == {"a": "INPUT_REQUIRED", "b": "COMPLETED"}, states


def test_a_continuation_that_raises_keeps_the_shadow() -> None:
    """本地智能体续跑抛错（上游 `onError` 调 `abortResume`，不删影子）：异常照常抛给调用方，影子仍在。"""

    class _Boom(RuntimeError):
        pass

    class _RaisingHandler(_Handler):
        async def stream_query(self, request):  # noqa: ANN001, ANN202
            if request.resume_keyed_results:
                raise _Boom("本地智能体续跑失败")
            async for chunk in super().stream_query(request):
                yield chunk

    store = InMemoryTaskStore()
    caller = _Caller({"a": [_failed("远端连接中断")], "b": [_completed("ok-b")]})
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    orchestrator = ServeOrchestrator(_RaisingHandler(store, ["a", "b"]), batch_runner=executor)

    async def go() -> object:
        with pytest.raises(_Boom):
            await _collect(orchestrator.stream_query(_request()))
        return await _states(store)

    assert asyncio.run(go()) == {"a": "FAILED", "b": "COMPLETED"}


def test_a_continuation_that_yields_an_error_frame_keeps_the_shadow() -> None:
    """本地智能体续跑产出错误帧（真实处理器把框架异常翻成带内错误帧、不上抛）：不算完成，影子仍在。

    期望来源：上游 `JiuwenCoreAgentHandler` 对错误块走 `onError`，编排层 `onError` 里调 `abortResume`、
    不调 `completeResume`。怎样会失败（2026-09-25 镜像评审实测）：删影子只看有没有抛错，错误帧照删。
    """
    store = InMemoryTaskStore()
    caller = _Caller({"a": [_failed("远端连接中断")], "b": [_completed("ok-b")]})
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    handler = _Handler(store, ["a", "b"], after_backfill=[QueryChunk.of_error("本地智能体续跑失败")])
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> tuple[list[str], dict[str, str]]:
        chunks = await _collect(orchestrator.stream_query(_request()))
        return [c.type for c in chunks if c.type == QueryChunk.TYPE_ERROR], await _states(store)

    errors, states = asyncio.run(go())
    assert errors == [QueryChunk.TYPE_ERROR], "续跑那一轮的错误帧应交给消费方"
    assert states == {"a": "FAILED", "b": "COMPLETED"}, f"影子被删了：{states}"


# ── 五 · 只删装着这个批次的影子 ─────────────────────────────────


def test_only_the_shadow_holding_this_batch_is_deleted() -> None:
    """影子里只有成员 x：以不含 x 的成员集合调 `complete_resume` 不删，含 x 的才删。

    上游 `completeResume` 按 `batchId` 比对，不等不删；本仓按成员条目比对（见端口文档）。
    """
    store = InMemoryTaskStore()
    executor = RemoteBatchExecutor(_Caller({}), task_store=store, task_factory=Task)

    async def go() -> tuple[object, object]:
        await executor.register_member(
            parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="x", remote_task_id=_remote_id("x")
        )
        await executor.complete_resume(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_ids=("y",))
        other = await store.get(SHADOW_ID, ServerCallContext())
        await executor.complete_resume(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_ids=("y", "x"))
        return other, await store.get(SHADOW_ID, ServerCallContext())

    other, own = asyncio.run(go())
    assert other is not None, "影子里没有本批次的成员，却被删了"
    assert own is None, "影子装着本批次的成员，应被删除"


# ── 六 · 回调列出影子之后、拿锁之前影子被删：不写回列出的旧副本 ─────────────


def _list_then(store: InMemoryTaskStore, meanwhile: Callable[[], Awaitable[None]]) -> None:
    """让存储的列表调用在交出列出结果之前先跑 `meanwhile`：回调认领的列表与拿锁之间的那个窗口。"""
    listed_once = store.list

    async def list_then_meanwhile(*args, **kwargs):  # noqa: ANN002, ANN003, ANN202
        listed = await listed_once(*args, **kwargs)
        store.list = listed_once
        await meanwhile()
        return listed

    # 在实例上替换一个方法：静态类型不允许给方法赋值，这里是有意为之的测试桩。
    cast(Any, store).list = list_then_meanwhile


def test_a_callback_racing_the_shadow_deletion_does_not_resurrect_it() -> None:
    """a 失败、b 要求输入；a 的迟到「要求输入」回调列出影子之后，客户端续接 b、b 完成、本地智能体续跑完成、影子删除。

    期望值来源：端口 `complete_resume` 的承诺「删完之后迟到回调认领不到任何成员」，与上游 `recoverCallback`
    找不到装着该成员的影子时 `rememberEarlyCallback` 并返回假。最终出口：认领答假、存储里仍没有影子、
    回调进了早到回调表、此后的续接判定答「没有远端等待点」。
    """
    orchestrator, executor, _, store, _ = _assemble(
        {"a": [_failed("远端连接中断")], "b": [_pending("请提供卡号"), _completed("卡号已收到")]},
        ["a", "b"],
        after_backfill=[QueryChunk.of_final_answer("本地终答")],
    )

    async def go() -> tuple[bool, object, object, object]:
        await _collect(orchestrator.stream_query(_request()))
        assert await _states(store) == {"a": "FAILED", "b": "INPUT_REQUIRED"}, "前提：首轮 a 失败、b 等输入"

        async def continuation_completes() -> None:
            await _resume(orchestrator, "6222", "b")
            assert await store.get(SHADOW_ID, ServerCallContext()) is None, "前提：续跑完成后影子已删除"

        _list_then(store, continuation_completes)
        claimed = await executor.claim_callback(_remote_id("a"), _input_required("a"))
        verdict = await executor.waiting_member(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="local")
        return claimed, await store.get(SHADOW_ID, ServerCallContext()), executor.take_early_callback(_remote_id("a")), verdict

    claimed, shadow, early, verdict = asyncio.run(go())
    assert claimed is False, "影子已被删除，迟到回调不应被认领"
    assert shadow is None, "迟到回调把已删除的影子写了回来"
    assert early == _input_required("a"), "未认领的回调应进早到回调表"
    assert verdict is None, f"已删除的等待点被重新提供：{verdict!r}"


def test_a_callback_racing_a_rebuilt_shadow_leaves_the_new_batch_alone() -> None:
    """列出之后、拿锁之前影子被删、又被下一个批次重建，新影子里只有成员 z：a 的回调认领不到，新影子原样不动。"""
    orchestrator, executor, _, store, _ = _assemble(
        {"a": [_failed("远端连接中断")], "b": [_pending("请提供卡号")]}, ["a", "b"]
    )

    async def go() -> tuple[bool, dict[str, str]]:
        await _collect(orchestrator.stream_query(_request()))

        async def rebuilt_by_another_batch() -> None:
            await executor.complete_resume(parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_ids=("a", "b"))
            await executor.register_member(
                parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="z", remote_task_id=_remote_id("z")
            )

        _list_then(store, rebuilt_by_another_batch)
        claimed = await executor.claim_callback(_remote_id("a"), _input_required("a"))
        return claimed, await _states(store)

    claimed, states = asyncio.run(go())
    assert claimed is False, "新影子里没有 a，回调不应被认领"
    assert states == {"z": "RUNNING"}, f"新批次的影子被改写：{states}"
