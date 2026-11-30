# coding: utf-8
# 判据按上游 Java 同包语义组织：读执行器与存储的内部状态不构成受保护访问。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""批次快照的读改写遇到读失败时，不把原快照覆盖掉（Feat-Func-004b §4.4、§4.6、§4.8）。

## 判什么

批次快照（影子任务）被多处读改写：批次开头取回并记下批次标识、首轮播种排队、登记远端任务标识、
本地超时补落定、推送回调认领。读的那一步若遇到存储的瞬时故障，**不得当成「没有影子」**——
那样会新建一个空影子保存回去，原快照里的批次标识、其他成员条目与仍在等的远端等待点一并没了。

1. **两个成员**：a 完成、b 要求输入；续接 b 时登记远端标识那一次读失败。本地智能体被回灌恢复那一刻，
   快照里 a 的条目、批次标识都还在，b 为完成。
2. **三个成员**：a 完成，b、c 要求输入；定向续接 b 时同一处读失败。c 仍是等待点、对外再次暴露；
   客户端回应 c，这句话续发给远端 c（带 c 的原远端任务标识），本地智能体以 a、b、c 三份结果被恢复一次。
3. **逐处**：每一处读改写各让它的读失败一次，原快照逐字不变；各处的处置与它自己的写失败相同——
   批次开头取回与记下批次标识、登记远端标识照原样上抛；排队播种、本地超时补落定是诊断写入，
   记日志跳过、批次照常；回调认领这一次不认领、不进早到表，登记时反查早到表那一次把回调放回表里。

链路一、二是生产真件：远端客户端、远端调用协调件、单成员调用器、组合根装出的批次执行器、编排层，
任务存储用协议库的 `InMemoryTaskStore`，只把「下一次读影子任务」换成抛连接错误；远端传输换成按脚本产事件的替身。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop` 4642486e
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java`：
读影子（`taskStore.get`、`taskStore.list`）抛出即原样上抛，从不把读失败当成没有影子；批次状态在内存里，
快照由 `saveShadow` 在里程碑处整份写入，不存在「读不到就新建一份写回」的路径。续轮挑选等输入成员照
`resumeWaitingBatch`，续发带成员的原远端任务标识（`RemoteCall` 的 `remoteTaskId`），落定后以整批结果恢复本地智能体
（`resolution` 遍历全部成员）。期望的成员结果取自本判据自己的远端脚本。

## 怎样才会失败

- 任一处把读失败当成没有影子、新建空影子写回 → 该处那条红；登记远端标识那一处还让一、二红；
- 回调认领读失败时写回列表时读到的旧副本 → 回调认领那条红；
- 回调认领读失败时把载荷记进早到表 → 同一条红。
"""
from __future__ import annotations

import asyncio
import json
import traceback
from typing import Any, Callable, Optional

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    TASK_STATE_INPUT_REQUIRED,
    Message,
    Part,
    Role,
    StreamResponse,
    TaskState,
    TaskStatus,
    TaskStatusUpdateEvent,
)

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402
from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: E402
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator  # noqa: E402
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    CATEGORY_TIMEOUT,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

LOCAL_AGENT = "local-agent"
PARENT_TASK = "parent-1"
#: 上游 L2 `Feat-Func-004` §5.5：`shadow:<localAgentId>:<parentTaskId>`。
SHADOW_ID = f"shadow:{LOCAL_AGENT}:{PARENT_TASK}"


class _FlakyStore(InMemoryTaskStore):
    """协议库的内存任务存储；`fail_shadow_get(skip)` 让之后第 `skip + 1` 次读影子任务抛连接错误，只抛一次。

    每次抛出时记下调用栈上的函数名（`failed_in`），判据据它确认失败落在哪一处读上。
    """

    def __init__(self) -> None:
        super().__init__()
        self._countdown: Optional[int] = None
        self.failures = 0
        self.failed_in: list[set[str]] = []

    def fail_shadow_get(self, skip: int = 0) -> None:
        self._countdown = skip

    async def get(self, task_id: str, context: ServerCallContext) -> Optional[Task]:  # type: ignore[override]
        if task_id == SHADOW_ID and self._countdown is not None:
            if self._countdown == 0:
                self._countdown = None
                self.failures += 1
                self.failed_in.append({frame.name for frame in traceback.extract_stack()})
                raise ConnectionError("存储瞬时不可用")
            self._countdown -= 1
        return await super().get(task_id, context)

    async def snapshot(self) -> Optional[dict]:
        """落盘的快照（解析后的副本）；没有影子为 None。**直接读，不经失败注入。**"""
        shadow = await super().get(SHADOW_ID, ServerCallContext())
        if shadow is None or "_remote_batch" not in shadow.metadata:
            return None
        return json.loads(shadow.metadata["_remote_batch"])


def _members(snapshot: Optional[dict]) -> dict[str, dict]:
    return {m["toolCallId"]: m for m in (snapshot or {}).get("members", [])}


# ── 远端传输替身 ──────────────────────────────────────────────────


class _ScriptedA2A:
    """协议库客户端的替身：第 n 次 `send_message` 产出第 n 段脚本；脚本项是可调用对象就调用它（不产帧）。"""

    def __init__(self, rounds: list) -> None:
        self._rounds = rounds
        self.calls = 0

    async def send_message(self, request):  # noqa: ANN001, ANN201, ARG002
        index = min(self.calls, len(self._rounds) - 1)
        self.calls += 1
        for item in self._rounds[index]:
            if callable(item):
                item()
                continue
            yield item

    async def cancel_task(self, request) -> None:  # noqa: ANN001, ARG002
        return None


def _status(state: TaskState, text: str, *, task_id: str) -> StreamResponse:
    message = Message(message_id=f"m-{task_id}", role=Role.ROLE_AGENT, parts=[Part(text=text)])
    resp = StreamResponse()
    resp.status_update.CopyFrom(
        TaskStatusUpdateEvent(task_id=task_id, context_id="ctx", status=TaskStatus(state=state, message=message))
    )
    return resp


class _LocalAgent(ConformingHandler):
    """首轮对 `targets` 各产一个委派；被回灌恢复时记下回灌值与那一刻落盘的快照，给终答。"""

    agent_id = LOCAL_AGENT

    def __init__(self, targets: tuple[str, ...], store: _FlakyStore) -> None:
        super().__init__()
        self._targets = targets
        self._store = store
        self.resumes: list[tuple[dict, str]] = []
        self.snapshots_at_backfill: list[Optional[dict]] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN201
        if request.is_resume:
            self.resumes.append((dict(request.resume_keyed_results), request.resume_user_supplement))
            if request.resume_keyed_results:
                self.snapshots_at_backfill.append(await self._store.snapshot())
            yield QueryChunk.of_final_answer("本地终答")
            return
        for target in self._targets:
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id=f"call-{target}", agent_id=target, tool_name=target,
                    arguments={"query": "查账"}, node_id=f"node-{target}",
                )
            )


class _Rig:
    """一套装好的链路：本地智能体、组合根装出的批次执行器、编排层、会抛一次读失败的任务存储。"""

    def __init__(self, scripts: dict) -> None:
        directory = RemoteAgentDirectory()
        self.transports: dict[str, _ScriptedA2A] = {}
        by_url = {}
        for agent_id, rounds in scripts.items():
            url = f"https://{agent_id}/a2a/"
            directory.mark_available(agent_id, url, [{"id": "query"}])
            self.transports[agent_id] = by_url[url] = _ScriptedA2A(rounds)

        def factory(url: str, *, event_rail: Any = None) -> RemoteAgentClient:
            transport = by_url.get(url)
            if transport is None:
                raise KeyError(url)
            return RemoteAgentClient(transport, event_rail=event_rail)

        coordinator = RemoteCallCoordinator(RemoteAgentConfig(), directory, factory)
        self.store = _FlakyStore()
        self.agent = _LocalAgent(tuple(scripts), self.store)
        runner = build_remote_batch_runner(coordinator, task_store=self.store, task_factory=Task)
        self.orchestrator = ServeOrchestrator(self.agent, batch_runner=runner)

    async def first_round(self) -> list[QueryChunk]:
        request = ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK)
        return [chunk async for chunk in self.orchestrator.stream_query(request)]

    async def resume(self, supplement: str, targeted: Optional[dict[str, str]] = None) -> list[QueryChunk]:
        """客户端续接。定向输入由入站适配层写进请求元数据，这里照它写入的键构造。"""
        metadata = {ServeRequest.REMOTE_TOOL_INPUTS_META_KEY: dict(targeted)} if targeted else {}
        request = ServeRequest(conversation_id="conv-1", metadata=metadata).with_task_id(PARENT_TASK)
        return [
            chunk async for chunk in self.orchestrator.resume_query(request, ResumeInput(user_supplement=supplement))
        ]


def _error_codes(chunks: list[QueryChunk]) -> list[str]:
    return [chunk.code for chunk in chunks if chunk.type == QueryChunk.TYPE_ERROR]


def _interrupts(chunks: list[QueryChunk]) -> list[tuple[str, str]]:
    """等输入成员的（调用标识，提示）：一个批次一帧，成员在中断值的 `items` 里（上游 `publicInterrupt`）。"""
    found: list[tuple[str, str]] = []
    for chunk in chunks:
        if chunk.type != QueryChunk.TYPE_INTERRUPT:
            continue
        for item in (chunk.public_interrupt or {}).get("items", []):
            found.append((item["toolCallId"], item["message"]))
    return found


def _failed_while_registering(store: _FlakyStore) -> bool:
    """注入的读失败恰好发生一次，且落在登记远端任务标识（`register_member`）那一步。"""
    return store.failures == 1 and "register_member" in store.failed_in[0]


# ── 一 · 两个成员：续接时登记远端标识那一次读失败 ─────────────────────────


def test_a_failed_read_while_registering_a_continuation_keeps_the_sibling_and_the_batch_id() -> None:
    """a 完成、b 要求输入；续接 b，远端 b 回完成前让下一次读影子任务失败（那一次是登记 b 的远端标识）。

    最终出口：本地智能体被回灌恢复一次，回灌值是 a、b 各自远端给的结果；它被恢复那一刻落盘的快照里
    批次标识与首轮相同，a 的条目逐字不变，b 为完成、结果是远端给的正文。
    """
    # 脚本里的回调引用 rig 自身，先声明类型，静态检查才推得出它。
    rig: _Rig
    rig = _Rig(
        {
            "a": [[_status(TASK_STATE_COMPLETED, "ok-a", task_id="rt-a")]],
            "b": [
                [_status(TASK_STATE_INPUT_REQUIRED, "请提供卡号", task_id="rt-b")],
                [lambda: rig.store.fail_shadow_get(), _status(TASK_STATE_COMPLETED, "ok-b", task_id="rt-b")],
            ],
        }
    )

    async def go() -> tuple[list[QueryChunk], Optional[dict], list[QueryChunk]]:
        first = await rig.first_round()
        before = await rig.store.snapshot()
        return first, before, await rig.resume("6222")

    first, before, resumed = asyncio.run(go())
    assert _interrupts(first) == [("call-b", "请提供卡号")], first
    assert _failed_while_registering(rig.store), f"前提：登记 b 的远端标识那一次读应当失败过：{rig.store.failed_in}"
    assert _error_codes(resumed) == [], resumed
    assert rig.agent.resumes == [({"node-a": "ok-a", "node-b": "ok-b"}, "")], rig.agent.resumes

    at_backfill = rig.agent.snapshots_at_backfill[0]
    assert at_backfill is not None, "本地智能体被恢复时快照不在了"
    assert before is not None and at_backfill.get("batchId") == before.get("batchId") != None, (  # noqa: E711
        f"批次标识丢了或变了：首轮 {before}，恢复时 {at_backfill}"
    )
    members = _members(at_backfill)
    assert members.get("call-a") == _members(before)["call-a"], f"a 的条目被改写：\n首轮 {before}\n恢复时 {at_backfill}"
    assert (members["call-b"]["state"], members["call-b"].get("result")) == ("COMPLETED", "ok-b"), members["call-b"]


# ── 二 · 三个成员：定向续接 b 时读失败，c 的等待点不丢 ─────────────────────


def test_a_failed_read_while_registering_a_targeted_continuation_keeps_the_other_wait_point() -> None:
    """a 完成，b、c 要求输入；定向续接 b，登记 b 的远端标识那一次读失败。

    最终出口：这一轮对外仍暴露 c 的中断（提示是远端 c 给的）；快照里 c 仍是要求输入、a 的条目不变；
    客户端回应 c 的那句话续发给远端 c，带 c 的原远端任务标识；c 完成后本地智能体以 a、b、c 三份结果被恢复一次。
    """
    # 脚本里的回调引用 rig 自身，先声明类型，静态检查才推得出它。
    rig: _Rig
    rig = _Rig(
        {
            "a": [[_status(TASK_STATE_COMPLETED, "ok-a", task_id="rt-a")]],
            "b": [
                [_status(TASK_STATE_INPUT_REQUIRED, "请提供卡号", task_id="rt-b")],
                [lambda: rig.store.fail_shadow_get(), _status(TASK_STATE_COMPLETED, "ok-b", task_id="rt-b")],
            ],
            "c": [
                [_status(TASK_STATE_INPUT_REQUIRED, "请提供地址", task_id="rt-c")],
                [_status(TASK_STATE_COMPLETED, "ok-c", task_id="rt-c")],
            ],
        }
    )

    async def go() -> tuple[Optional[dict], list[QueryChunk], Optional[dict], list[QueryChunk]]:
        await rig.first_round()
        before = await rig.store.snapshot()
        second = await rig.resume("6222", targeted={"call-b": "6222"})
        between = await rig.store.snapshot()
        return before, second, between, await rig.resume("北京路 1 号")

    before, second, between, third = asyncio.run(go())
    assert _failed_while_registering(rig.store), f"前提：登记 b 的远端标识那一次读应当失败过：{rig.store.failed_in}"
    assert _error_codes(second) == [], second
    assert _interrupts(second) == [("call-c", "请提供地址")], second
    members = _members(between)
    assert members.get("call-a") == _members(before)["call-a"], f"a 的条目被改写：\n首轮 {before}\n续接 b 后 {between}"
    assert (members.get("call-c") or {}).get("state") == "INPUT_REQUIRED", f"c 的等待点丢了：{between}"

    assert _error_codes(third) == [], third
    assert rig.transports["c"].calls == 2, "客户端回应 c 的那句话没有续发给远端 c"
    assert rig.agent.resumes == [({"node-a": "ok-a", "node-b": "ok-b", "node-c": "ok-c"}, "")], rig.agent.resumes


# ── 三 · 逐处：读失败不覆盖原快照，处置与该处的写失败相同 ───────────────────


def _executor(store: _FlakyStore) -> RemoteBatchExecutor:
    async def caller(delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN202, ARG001
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_FAILED, content="远端调用超时",
            error_code=CATEGORY_TIMEOUT,
        )

    return RemoteBatchExecutor(caller, task_store=store, task_factory=Task)


#: 成员 x 登记时的开始时间。定成常量，同一成员以同一标识重登记时写出的条目与原条目逐字相同。
_X_STARTED_AT = "2026-09-24T00:00:00+00:00"


async def _seeded(executor: RemoteBatchExecutor, store: _FlakyStore) -> str:
    """落一份两成员快照：批次标识、要求输入的 y、登记了远端标识 rt-x 的 x（排在最后）。返回落盘快照的原文。"""
    await executor._save_batch_id(PARENT_TASK, LOCAL_AGENT, "batch-1")
    await executor._record_wait_state(
        PARENT_TASK, LOCAL_AGENT,
        RemoteDelegation(tool_call_id="y", agent_id="remote", remote_task_id="rt-y"),
        MemberOutcome(tool_call_id="y", outcome=OUTCOME_PENDING_INPUT, content="请提供卡号"),
    )
    await executor.register_member(
        parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="x", remote_task_id="rt-x",
        started_at=_X_STARTED_AT,
    )
    return json.dumps(await store.snapshot(), sort_keys=True)


def _callback(remote_task_id: str) -> dict:
    return {"jsonrpc": "2.0", "result": {"task": {"id": remote_task_id, "context_id": "ctx", "status": {"state": "TASK_STATE_COMPLETED"}}}}


async def _raised(call: Any) -> Optional[type]:
    """跑一次调用，返回它抛出的异常类型；没抛为 None。"""
    try:
        await call
    except Exception as exc:  # noqa: BLE001  判据要的就是异常类型本身
        return type(exc)
    return None


async def _load_batch_id(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    store.fail_shadow_get()
    return await _raised(executor._resolve_batch_id(PARENT_TASK, LOCAL_AGENT))


async def _save_batch_id(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    store.fail_shadow_get()
    return await _raised(executor._save_batch_id(PARENT_TASK, LOCAL_AGENT, "batch-2"))


async def _register(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    store.fail_shadow_get()
    return await _raised(executor.register_member(
        parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="z", remote_task_id="rt-z"
    ))


async def _seed(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    store.fail_shadow_get()
    return await _raised(executor._seed_queued_members(
        SHADOW_ID, PARENT_TASK, [RemoteDelegation(tool_call_id="z", agent_id="remote")]
    ))


async def _finalize(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    store.fail_shadow_get()
    return await _raised(executor._finalize_local_timeout(SHADOW_ID, PARENT_TASK, "x"))


async def _claim(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    """返回（认领结论, 早到表里有没有这条回调）。"""
    store.fail_shadow_get()  # 列影子不经读单个任务；认领拿锁后重读那一次失败
    claimed = await executor.claim_callback("rt-x", _callback("rt-x"))
    return claimed, executor.take_early_callback("rt-x") is not None


async def _early_claim_on_register(executor: RemoteBatchExecutor, store: _FlakyStore) -> object:
    """返回（登记抛出的异常类型, 早到回调是否仍在表里）。"""
    executor._remember_early("rt-x", _callback("rt-x"))
    store.fail_shadow_get(skip=1)  # 登记自己的读照常（重登记写出的条目与原条目相同），反查早到表后认领重读那一次失败
    raised = await _raised(executor.register_member(
        parent_task_id=PARENT_TASK, agent_id=LOCAL_AGENT, tool_call_id="x", remote_task_id="rt-x",
        started_at=_X_STARTED_AT,
    ))
    return raised, executor.take_early_callback("rt-x") == _callback("rt-x")


#: 每一处读改写 → （让它的读失败一次的驱动, 该处的处置）。处置与该处自己的写失败相同：
#: 状态承重的几处原样上抛；诊断写入记日志跳过、不抛；回调认领这一次不认领、不进早到表；
#: 登记时认领早到回调那一次不抛、把回调放回早到表（与尝试认领之前的状态相同）。
_SITES: dict[str, tuple[Callable[[RemoteBatchExecutor, _FlakyStore], Any], object]] = {
    "取回批次标识": (_load_batch_id, ConnectionError),
    "记下批次标识": (_save_batch_id, ConnectionError),
    "登记远端标识": (_register, ConnectionError),
    "排队播种": (_seed, None),
    "本地超时补落定": (_finalize, None),
    "回调认领": (_claim, (False, False)),
    "登记时认领早到回调": (_early_claim_on_register, (None, True)),
}


@pytest.mark.parametrize("site", list(_SITES))
def test_a_failed_read_never_overwrites_the_snapshot(site: str) -> None:
    """每一处读改写各让它的读失败一次：读失败确实发生过，落盘快照逐字不变，处置与该处的写失败相同（见 `_SITES`）。"""
    store = _FlakyStore()
    executor = _executor(store)

    drive, expected = _SITES[site]

    async def go() -> tuple[str, object, str]:
        before = await _seeded(executor, store)
        observed = await drive(executor, store)
        return before, observed, json.dumps(await store.snapshot(), sort_keys=True)

    before, observed, after = asyncio.run(go())
    assert store.failures == 1, f"前提：{site}那一次读应当失败过"
    assert after == before, f"{site}读失败后快照被改写：\n改写前 {before}\n改写后 {after}"
    assert observed == expected, f"{site}读失败后的处置不对：期望 {expected}，实为 {observed}"
