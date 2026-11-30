# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access

"""批次成员调度状态的诊断颗粒度判据（Feat-Func-019b）。

## 判什么

Java 参考实现的 Member 是六态模型（QUEUED/RUNNING/COMPLETED/INPUT_REQUIRED/
FAILED/TIMED_OUT）外加三个时间戳（queuedAt/startedAt/completedAt），全部写进
shadow 快照供运维排查"某个成员卡在哪一步、卡了多久"。Python 侧此前只有
`tool_call_id`/`remote_task_id`/`settled`/`callback`——本组判据钉住补齐后的形态。

## 两条不可越界（与 `BatchMemberEntry.state` 的类文档同源）

- `state` 与 `MemberOutcome.outcome` 是两套独立枚举，本组判据不断言两者相关，
  也不断言 `state` 出现在任何对外回灌值里（`to_backfill_value`）。
- 只新增一个持久化写入点（批量 QUEUED）；RUNNING 与终态搭在既有的两次读改写上。
  本组判据按这三个写入点分别覆盖，而不是笼统跑一条端到端再看最终值——
  这样"写入点数目没有变多"这条约束本身也在被验证的范围内。

## 期望值来源

- 六态取值与三时间戳：权威 Java 详设 Feat-Func-019 §5.2「远端调用批次状态」。
- 落定态映射的 wire 形态：`test_a2a_webhook.py` 的
  `test_terminal_state_posts_with_stable_id`（真实推送载荷 `TASK_STATE_COMPLETED`
  前缀形态）与本仓既有 `test_callback_claim.py` 的替身载荷（裸态名）。
- 超时错误码字面量 `REMOTE_TIMEOUT`：`domain/remote/delegation.py` 的
  `CATEGORY_TIMEOUT`，同一常量在 `test_member_timeout_reaches_the_wire.py`
  与 `adapters/inbound/rest/projection.py` 的 `_TIMEOUT_CODE` 处复用。
"""
from __future__ import annotations

import asyncio
from typing import Any

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import (
    RemoteBatchExecutor,
    shadow_task_id,
)
from agent_runtime.domain.remote.delegation import (
    CATEGORY_TIMEOUT,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    BatchMemberEntry,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.tests.doubles import RecordingTaskStore, YieldingTaskStore

# ── 测试替身 ─────────────────────────────────────────────────────


class _Task:
    def __init__(self, task_id: str = "") -> None:
        self.id = task_id
        self.metadata: dict = {}


def _executor(store: Any, *, concurrency: int = 3, queue_limit: int = 0) -> RemoteBatchExecutor:
    def _factory() -> _Task:
        return _Task()

    executor = RemoteBatchExecutor(
        caller=None,
        task_store=store,
        task_factory=_factory,
        concurrency=concurrency,
        queue_limit=queue_limit,
    )
    original = executor._new_shadow

    def _new_shadow(task_id: str):  # noqa: ANN202
        task = original(task_id)
        if task is not None:
            task.id = task_id
        return task

    executor._new_shadow = _new_shadow  # type: ignore[assignment]
    return executor


def _snapshot_of_task(task: _Task) -> dict:
    import json

    raw = task.metadata.get("_remote_batch")
    if not raw:
        return {}
    return json.loads(raw)


def _members_of(store: RecordingTaskStore, parent: str, agent: str) -> list[dict]:
    task = store.tasks[shadow_task_id(parent_task_id=parent, agent_id=agent)]
    return _snapshot_of_task(task).get("members") or []


def _entry_by_call(entries: list[dict], tool_call_id: str) -> dict:
    for entry in entries:
        if entry.get("toolCallId") == tool_call_id:
            return entry
    raise AssertionError(f"未找到成员 {tool_call_id}：{entries}")


# ── 一 · QUEUED 批量写入（唯一的新增持久化写入点）────────────────


def test_accepted_members_are_queued_before_dispatch() -> None:
    """批次刚确定 accepted 成员、发起并发调度之前，全部一次性标 QUEUED；成员真正发起时转 RUNNING。

    照上游：播种对应 `RemoteInvocationBatch` 成员初始的 QUEUED，发起对应
    `RemoteInvocationDispatcher.reserve` 写 `startedAt` 与 RUNNING。调用器在自己开始
    执行的第一时间读到的因此是 RUNNING，而 `queuedAt` 已在——后者证明播种先于发起。

    **判据不靠猜事件循环的调度时序**：让每个成员的调用器在自己真正开始执行的
    第一时间读一次快照并记下所见——`_seed_queued_members` 在 `run_batch` 里是
    `await` 到完成之后才会构造 `asyncio.gather(...)`，因此只要它先于 `run_one`
    的调用器执行，调用器读到的必然已是 QUEUED，不依赖任何 `sleep(0)` 计数。

    **这条判据能失败**：去掉批量 QUEUED 写入，或把它挪到 `asyncio.gather` 之后，
    调用器读到的将是空快照，本条转红。
    """
    store = RecordingTaskStore()
    executor = _executor(store)
    observed: dict[str, dict] = {}

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        entries = _members_of(store, "p1", "billing")
        observed[delegation.tool_call_id] = _entry_by_call(entries, delegation.tool_call_id)
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    delegations = [
        RemoteDelegation(tool_call_id="call-0", agent_id="billing"),
        RemoteDelegation(tool_call_id="call-1", agent_id="billing"),
    ]

    asyncio.run(
        executor.run_batch(
            delegations, parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    assert set(observed) == {"call-0", "call-1"}
    for tool_call_id, entry in observed.items():
        assert entry["state"] == "RUNNING", (tool_call_id, entry)
        assert entry.get("queuedAt"), f"queued_at 未填（播种没先于发起）：{entry}"
        assert entry.get("startedAt"), f"started_at 未填（发起时没写开始时间）：{entry}"


def test_queue_full_members_are_absent_from_the_queued_write() -> None:
    """超出并发预算加队列上限、当场判过载的成员，不出现在这次 QUEUED 批量写入里。

    它们从没进过队列（上游 `RemoteInvocationDispatcher` 的 `submit` 对它们直接判失败、
    不置 `QUEUED`），也没有被发起过。

    **这条判据能失败**：把批量写入改成对全部 `members`（而非 `accepted`）生效，
    判过载的成员也会带着排队时间出现在快照里，本条转红。
    """
    store = RecordingTaskStore()
    executor = _executor(store, concurrency=1, queue_limit=0)  # 预算 1，排队关闭

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    delegations = [
        RemoteDelegation(tool_call_id=f"call-{i}", agent_id="billing") for i in range(3)
    ]

    asyncio.run(
        executor.run_batch(
            delegations, parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    entries = _members_of(store, "p1", "billing")
    # 按 `queued_at` 认这次 QUEUED 批量写入：过载成员**确实会进快照**——它的回灌值
    # 是批次结果的一部分，续轮要把它与其他已落定成员一起回灌（详设「回灌值」行，
    # 过载失败算稳定态）。本判据要守的是它不被当成"排过队"，即不进 QUEUED 那一笔。
    queued_write = {e["toolCallId"] for e in entries if e.get("queuedAt")}
    assert queued_write == {"call-0"}, (
        f"判过载的成员出现在了 QUEUED 批量写入里：{entries}"
    )


class _RecordingStore(RecordingTaskStore):
    def __init__(self) -> None:
        super().__init__()
        self.get_calls = 0
        self.save_calls = 0

    async def get(self, task_id, context=None):  # noqa: ANN001
        self.get_calls += 1
        return await super().get(task_id, context)

    async def save(self, task, context=None) -> None:  # noqa: ANN001
        self.save_calls += 1
        await super().save(task, context)


def test_single_member_batch_skips_only_the_diagnostic_writes() -> None:
    """单成员批次不做诊断性的排队与运行中写入，但落定的状态与回灌值写一次。

    这是 `test_batch_cross_round_snapshot.py::test_single_member_batch_writes_only_its_settled_state`
    在诊断状态场景下的重申：QUEUED 批量写入的跳过条件与 `_resolve_batch_id` 对齐。
    此前本判据钉「单成员批次零快照读写」，那是我方原则；上游 `openJiuwen/agent-runtime-java`
    `origin/develop`（41e8543b）的 `RemoteInvocationBatchCoordinator.resolveSettledBatch` 不分成员数
    `saveShadow(READY_TO_RESUME)`（镜像评审 8e45b1788 第 3 条），故改钉为「只写落态那一次」。
    """

    store = _RecordingStore()
    executor = _executor(store)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    asyncio.run(
        executor.run_batch(
            [RemoteDelegation(tool_call_id="call-0", agent_id="billing")],
            parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    assert store.get_calls == 1 and store.save_calls == 1
    entry = _entry_by_call(_members_of(store, "p1", "billing"), "call-0")
    assert (entry["state"], entry["result"]) == ("COMPLETED", "ok"), entry
    assert not entry.get("queuedAt") and not entry.get("startedAt"), entry


# ── 二 · RUNNING 搭在既有的登记写入上 ───────────────────────────


def test_registering_a_remote_id_keeps_state_and_leaves_siblings_alone() -> None:
    """一个成员拿到远端标识后，只记下标识、**不改状态**，同批其余成员不受影响。

    成员在发起时已由 QUEUED 转 RUNNING（上游 `RemoteInvocationDispatcher.reserve`），
    登记时它就是 RUNNING；`captureRemoteTaskId` 也只在成员为 RUNNING 时记标识。

    **登记不是状态转移的写入点**：对照上游 Java 的结论，按「有 Java 实现照 Java 做」
    把本仓落成 Java 形态——`RemoteInvocationCoordinatorState.captureRemoteTaskId`
    只在成员为运行中时记下标识、不改状态；详设「成员状态的写入点」行同此。本判据
    此前要求登记后变 RUNNING，那是改造前的形态。

    **取样取在登记那一刻，不取批次结束之后**：远端续接引入的等待点写入会在成员
    结果返回时把它落成终态，批次结束后读到的必然是 COMPLETED，看不出登记这一步
    改没改状态。同批另一个成员要等取样完成再返回，否则它可能先落定，取到的就不是
    同一时刻的同批状态——不靠事件循环的调度时序碰运气（同本文件第一条判据）。

    **这条判据能失败**：`_register_member_locked` 重建 `BatchMemberEntry` 时若不
    从 `previous` 继承 `queued_at` 与状态，或者写入时整份替换了 `entries` 列表而非
    按 `tool_call_id` 精确替换，本条转红。
    """
    store = RecordingTaskStore()
    executor = _executor(store)
    observed: dict[str, dict] = {}
    sampled = asyncio.Event()

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        if delegation.tool_call_id == "call-0":
            await executor.on_member_remote_id(delegation.tool_call_id, "remote-0")
            entries = _members_of(store, "p1", "billing")
            observed["call-0"] = _entry_by_call(entries, "call-0")
            observed["call-1"] = _entry_by_call(entries, "call-1")
            sampled.set()
        else:
            # call-1 从不登记远端标识——模拟"发起得很早就失败/从未拿到标识"的成员。
            # 等取样完成再返回，免得它先落定为终态、把同批状态改掉。
            await sampled.wait()
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    delegations = [
        RemoteDelegation(tool_call_id="call-0", agent_id="billing"),
        RemoteDelegation(tool_call_id="call-1", agent_id="billing"),
    ]

    asyncio.run(
        executor.run_batch(
            delegations, parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    registered = observed["call-0"]
    sibling = observed["call-1"]

    assert registered["remoteTaskId"] == "remote-0", registered
    assert registered["state"] == "RUNNING", (
        f"登记远端标识连带改了成员状态（Java 形态下登记只记标识）：{registered}"
    )
    assert registered.get("startedAt"), f"started_at 未填：{registered}"
    assert registered.get("queuedAt"), "登记后 queued_at 被抹掉了：" + str(registered)

    #: 同批另一个成员在取样那一刻是否已发起取决于调度顺序：QUEUED 或 RUNNING 都对，
    #: 要排除的是同批登记把它改成别的状态或给它写上标识。
    assert sibling["state"] in ("QUEUED", "RUNNING"), (
        f"未登记远端标识的成员状态被同批的登记连带改动了：{sibling}"
    )
    assert not sibling.get("remoteTaskId"), f"未登记的成员不该有远端标识：{sibling}"
    assert sibling.get("queuedAt"), f"同批的登记把另一个成员的 queued_at 抹掉了：{sibling}"

    # 批次结束后两个成员都由等待点写入落成终态——登记不改状态，落定才改。
    final = _members_of(store, "p1", "billing")
    assert _entry_by_call(final, "call-0")["state"] == "COMPLETED"
    assert _entry_by_call(final, "call-1")["state"] == "COMPLETED"


# ── 三 · 落定即诊断终态，搭在既有的认领写入上 ───────────────────


@pytest.mark.parametrize(
    "payload,expected_state",
    [
        ({"state": "TASK_STATE_COMPLETED"}, "COMPLETED"),
        ({"state": "completed"}, "COMPLETED"),   # 判据替身常用的裸态名一并容纳
        ({"state": "TASK_STATE_FAILED"}, "FAILED"),
        ({"state": "failed", "code": "REMOTE_REJECTED"}, "FAILED"),
        ({"state": "TASK_STATE_INPUT_REQUIRED"}, "INPUT_REQUIRED"),
        # 下面三行按对照上游 Java 的结论落成 Java 形态：
        # Java `RemoteInvocationBatchMapper.applyOutcome` 把远端要求鉴权与要求输入同归
        # 要求输入，回调路径上没有按错误码判超时的分支（超时只出现在调用抛出超时异常的
        # 路径，见 `_finalize_local_timeout`），其余一律记为失败。
        ({"code": "REMOTE_TIMEOUT"}, "FAILED"),
        ({"state": "TASK_STATE_AUTH_REQUIRED"}, "INPUT_REQUIRED"),
        ({}, "FAILED"),  # 无可辨认终态归失败，与 Java「其余记为 FAILED」同形
    ],
)
def test_claim_maps_payload_to_the_java_six_states(
    payload: dict, expected_state: str
) -> None:
    """认领落定时，把 `_payload_digest` 摘要映射到 Java 六态的终态子集。

    **这条判据能失败**：改动 `_member_state_of_callback` 的映射规则、或把它接错
    映射源（比如接到原始 payload 而不是摘要）都会转红。
    """
    store = RecordingTaskStore()
    executor = _executor(store)

    async def _run():
        await executor.register_member(
            parent_task_id="p1", agent_id="billing",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        claimed = await executor.claim_callback("remote-1", payload)
        return claimed

    claimed = asyncio.run(_run())

    assert claimed is True
    entries = _members_of(store, "p1", "billing")
    entry = _entry_by_call(entries, "tc-1")
    assert entry["settled"] is True
    assert entry["state"] == expected_state, f"载荷 {payload!r} 映射错误：{entry}"
    assert entry.get("completedAt"), f"completed_at 未填：{entry}"


def test_claim_settles_one_member_without_disturbing_others_diagnostic_state() -> None:
    """认领落定一个成员，不影响同批仍在 QUEUED/RUNNING 的其它成员。"""
    store = RecordingTaskStore()
    executor = _executor(store)

    async def _run():
        await executor.register_member(
            parent_task_id="p1", agent_id="billing",
            tool_call_id="tc-running", remote_task_id="remote-running",
        )
        await executor.register_member(
            parent_task_id="p1", agent_id="billing",
            tool_call_id="tc-settle", remote_task_id="remote-settle",
        )
        await executor.claim_callback("remote-settle", {"state": "TASK_STATE_COMPLETED"})

    asyncio.run(_run())

    entries = _members_of(store, "p1", "billing")
    settled = _entry_by_call(entries, "tc-settle")
    still_running = _entry_by_call(entries, "tc-running")

    assert settled["state"] == "COMPLETED"
    assert still_running["state"] == "RUNNING", (
        f"落定一个成员连带改动了同批另一个仍在 RUNNING 的成员：{still_running}"
    )
    assert not still_running.get("completedAt")


# ── 三之二 · 本地超时是 TIMED_OUT 在生产环境唯一可达的路径 ───────
#
# 按错误码把回调判为 TIMED_OUT 的那一支，只在
# `claim_callback` 收到 `code == REMOTE_TIMEOUT` 的 payload 时才触发，而
# `claim_callback` 的生产调用方是远端推送回调接收端——远端不会把这个 runtime
# 自用的内部错误码原样回传。据此按 Java 形态删掉了回调路径上的
# 这一支（Java 的超时只出现在调用抛出超时异常的路径），上面那组载荷现已归失败。
# 本节因此是超时唯一可达的路径：**不直接调用 `claim_callback`**，而是让
# 单成员调用器像 `member_caller.py` 真实捕获本地超时那样，直接返回一个
# `error_code=CATEGORY_TIMEOUT` 的 `MemberOutcome`——这才是生产环境里唯一会
# 产出这个错误码的路径，经 `run_batch`/`run_one` 走一遍完整调度。


def test_local_timeout_reaches_the_snapshot_as_timed_out() -> None:
    """成员调用器返回本地超时结果时，`run_one` 绕开 `claim_callback` 直接把该
    成员的快照条目落定为 TIMED_OUT——这是六态里 TIMED_OUT 在生产路径下
    唯一能落盘的方式。

    **这条判据能失败**：去掉 `run_one` 里对 `CATEGORY_TIMEOUT` 的判断分支，
    TIMED_OUT 只能通过 `claim_callback` 触发；而没有任何生产调用方会喂给它带
    `REMOTE_TIMEOUT` 的 payload，本条转红。
    """
    store = RecordingTaskStore()
    executor = _executor(store)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        if delegation.tool_call_id == "call-timeout":
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content="远端调用超时",
                error_code=CATEGORY_TIMEOUT,
            )
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    delegations = [
        RemoteDelegation(tool_call_id="call-timeout", agent_id="billing"),
        RemoteDelegation(tool_call_id="call-ok", agent_id="billing"),
    ]

    archived = asyncio.run(
        executor.run_batch(
            delegations, parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    # `MemberOutcome`（结算维度）本身不受影响：仍是失败、仍带原错误码。
    assert archived["call-timeout"].outcome == OUTCOME_FAILED
    assert archived["call-timeout"].error_code == CATEGORY_TIMEOUT

    entries = _members_of(store, "p1", "billing")
    timed_out = _entry_by_call(entries, "call-timeout")
    untouched = _entry_by_call(entries, "call-ok")

    assert timed_out["state"] == "TIMED_OUT", timed_out
    assert timed_out["settled"] is True, timed_out
    assert timed_out.get("completedAt"), f"completed_at 未填：{timed_out}"
    # 同批其它成员不受这次超时影响：它正常完成，按等待点写入落成 COMPLETED
    # （详设「回灌值」行：非要求输入的成员落定后写入，续轮据它补齐同批已落定成员
    # 的结果）。019b 时期"终态只在推送回调落定路径写入"的局限，正是被远端续接引入
    # 的这条等待点写入解除的——本判据此前要求的 QUEUED/RUNNING 是解除前的形态。
    assert untouched["state"] == "COMPLETED", untouched


def test_local_timeout_does_not_overwrite_an_already_settled_member() -> None:
    """一次迟到但真实的 `claim_callback` 若先一步落定了该成员，随后本地超时判定
    不得覆盖它——先到者定局，与 `_register_member_locked`/`_claim_from_shadows`
    同一条原则。
    """
    store = RecordingTaskStore()
    executor = _executor(store)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        if delegation.tool_call_id == "call-0":
            # 模拟：调用返回前，远端的推送回调已经先一步落定了这个成员。
            await executor.register_member(
                parent_task_id="p1", agent_id="billing",
                tool_call_id="call-0", remote_task_id="remote-0",
            )
            await executor.claim_callback("remote-0", {"state": "TASK_STATE_COMPLETED"})
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content="本地判定超时，但真实结果已经先到达",
                error_code=CATEGORY_TIMEOUT,
            )
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    delegations = [
        RemoteDelegation(tool_call_id="call-0", agent_id="billing"),
        RemoteDelegation(tool_call_id="call-1", agent_id="billing"),
    ]

    asyncio.run(
        executor.run_batch(
            delegations, parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    entries = _members_of(store, "p1", "billing")
    entry = _entry_by_call(entries, "call-0")
    assert entry["state"] == "COMPLETED", (
        f"先到的 claim_callback 落定结果被本地超时判定覆盖了：{entry}"
    )


def test_single_member_batch_local_timeout_writes_its_settled_state_once() -> None:
    """单成员批次本地判定超时：落态（超时态加结构化失败）写一次，`_finalize_local_timeout` 不再补写。

    `_finalize_local_timeout` 的 `member_count > 1` 门槛与本文件其余诊断写入点一致。落态那一次照上游
    `RemoteInvocationBatchMapper.applyOutcome`（超时记 `TIMED_OUT` 与 `REMOTE_TIMEOUT`）与
    `RemoteInvocationBatchCoordinator.resolveSettledBatch`（不分成员数写快照）；此前本判据钉的
    「零快照读写」是我方原则（镜像评审 8e45b1788 第 3 条）。
    """

    store = _RecordingStore()
    executor = _executor(store)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_FAILED,
            content="超时",
            error_code=CATEGORY_TIMEOUT,
        )

    executor._caller = caller
    asyncio.run(
        executor.run_batch(
            [RemoteDelegation(tool_call_id="call-0", agent_id="billing")],
            parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    assert store.get_calls == 1 and store.save_calls == 1
    entry = _entry_by_call(_members_of(store, "p1", "billing"), "call-0")
    assert entry["state"] == "TIMED_OUT", entry
    assert (entry["result"]["ok"], entry["result"]["code"]) == (False, CATEGORY_TIMEOUT), entry


# ── 四 · 并发登记：状态不互相覆盖 ───────────────────────────────


async def test_concurrent_registration_keeps_state_and_queued_at() -> None:
    """多个成员几乎同时拿到远端标识并发登记，快照最终包含全部成员，且各自的
    `queued_at` 不因并发写入而互相覆盖丢失。

    **登记只记远端标识、不改状态**：对照上游 Java，本仓落成 Java 形态（`RemoteInvocationCoordinatorState.captureRemoteTaskId`
    只记标识），详设「成员状态的写入点」行同此。故三个成员登记后仍停在 QUEUED，
    本判据此前要求的 RUNNING 是改造前的形态。

    复现 `test_batch_snapshot_concurrency.py` 的并发覆盖场景，改在诊断字段上验证：
    替身必须真正让出事件循环，否则测不到这类缺陷（同源理由见该文件模块文档）。

    **这条判据能失败**：去掉 `register_member` 的快照锁即转红——三条 QUEUED 记录
    会被并发的登记互相覆盖，只剩最后写入的一条留有 `queued_at`。
    """
    store = YieldingTaskStore()
    executor = _executor(store)
    task_id = shadow_task_id(parent_task_id="parent-1", agent_id="agent-A")

    delegations = [
        RemoteDelegation(tool_call_id=f"call-{i}", agent_id="agent-A") for i in range(3)
    ]
    # 先把三个成员一次性置 QUEUED——复现批次真实的调用顺序（登记发生在
    # QUEUED 批量写入之后）。直接调用受保护方法，调用方本应持有快照锁；
    # 此处是顺序的单次调用，无并发，取锁的前提天然满足。
    async with executor._snapshot_lock(task_id):
        await executor._seed_queued_members(task_id, "parent-1", delegations)

    await asyncio.gather(*[
        executor.register_member(
            parent_task_id="parent-1", agent_id="agent-A",
            tool_call_id=f"call-{i}", remote_task_id=f"remote-{i}",
        )
        for i in range(3)
    ])

    task = store.tasks.get(task_id)
    assert task is not None, f"落盘里找不到任务 {task_id}"
    entries = _snapshot_of_task(task).get("members") or []
    got = sorted(e["toolCallId"] for e in entries)
    assert got == ["call-0", "call-1", "call-2"], (
        f"并发登记互相覆盖，落盘只剩 {got}"
    )
    for entry in entries:
        assert entry["state"] == "QUEUED", entry
        assert entry.get("queuedAt"), (
            f"并发登记后 queued_at 丢失：{entry}——批量 QUEUED 写入的时间戳被覆盖掉了"
        )
        assert entry.get("startedAt"), entry


# ── 五 · 旧格式快照的向后兼容 ────────────────────────────────────


def test_old_format_snapshot_without_diagnostic_fields_reads_back_cleanly() -> None:
    """没有 `state`/`queuedAt`/`startedAt`/`completedAt` 的旧快照数据，
    经 `from_dict` 读取不抛异常，新字段取到空串这个合理缺省值。
    """
    old_raw = {"toolCallId": "c1", "remoteTaskId": "r1", "settled": True,
               "callback": {"state": "completed"}}

    entry = BatchMemberEntry.from_dict(old_raw)

    assert entry is not None
    assert entry.tool_call_id == "c1"
    assert entry.settled is True
    assert entry.state == ""
    assert entry.queued_at == ""
    assert entry.started_at == ""
    assert entry.completed_at == ""
    # 往返：读回的对象再序列化，不应凭空长出这四个键（默认全空，条件写入不触发）。
    assert set(entry.to_dict()) == {"toolCallId", "remoteTaskId", "settled", "callback"}


def test_re_registering_a_member_from_an_old_format_settled_entry_defaults_to_failed() -> None:
    """重登记一个"旧格式、已落定但没有 `state`"的成员时，诊断状态保守归 FAILED。

    这类条目理论上不该出现在本次改动之后的正常写入路径里（`claim_callback` 落定
    时必带 `state`），但落盘的历史数据可能是这种形态。**不确定时归 FAILED、不归
    COMPLETED**——与 `_member_state_of_callback`「其余为失败」同一条原则。
    """
    store = RecordingTaskStore()
    executor = _executor(store)
    task_id = shadow_task_id(parent_task_id="p1", agent_id="billing")

    old_task = _Task(task_id)
    old_task.metadata["_remote_batch"] = (
        '{"members": [{"toolCallId": "tc-1", "remoteTaskId": "remote-old", '
        '"settled": true, "callback": {"state": "completed"}}]}'
    )
    store.tasks[task_id] = old_task

    asyncio.run(
        executor.register_member(
            parent_task_id="p1", agent_id="billing",
            tool_call_id="tc-1", remote_task_id="remote-new",
        )
    )

    entries = _members_of(store, "p1", "billing")
    entry = _entry_by_call(entries, "tc-1")
    assert entry["settled"] is True, "重登记不该让已落定成员复活"
    assert entry["state"] == "FAILED", (
        f"旧格式已落定但缺 state 的成员，重登记后应保守归 FAILED：{entry}"
    )


# ── 六 · elapsed_ms 的既有计算逻辑不受影响（回归）────────────────


def test_elapsed_ms_still_comes_from_monotonic_clock_not_the_new_wall_clock() -> None:
    """`elapsed_ms` 完全不受本次改动影响：仍取自 `time.monotonic()`、随真实耗时增长；
    新增的墙上时钟诊断戳（`started_at`）是另一条独立的计时来源，形态上不可能是同一个值。

    **不直接篡改 `time.monotonic()`**：本模块的单调时钟同时是 `asyncio` 事件循环自身
    调度用的时钟源，全局替换存在把事件循环内部计时一并打乱的风险
    （`test_active_stream_registry.py` 的同类判据也只对被测模块自己的 `time` 引用做
    偏移量注入，不做原样替换）。改用真实的小延时更简单也更不脆——`asyncio.sleep`
    与 `test_dispatched_member_gets_nonzero_elapsed` 同一手法。

    **这条判据能失败**：
    - 若 `elapsed_ms` 的计时源被换成墙上时钟，真实延时不会体现在这个值上
      （对着 `datetime.now()` 之类的绝对时刻做差不会是 0，但把它误算成别的表达式
      时数值形态会明显失真，下面按"随延时增长"断言即可截住最常见的误接形态）。
    - 若诊断戳 `started_at` 被换成了 `time.monotonic()` 的返回值，
      它会是一个不含 `T`、不带时区、且不落在合理年份范围的裸浮点数字符串，
      `datetime.fromisoformat` 直接抛异常或断言年份失败。
    """
    store = RecordingTaskStore()
    executor = _executor(store)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        await executor.on_member_remote_id(delegation.tool_call_id, "remote-0")
        await asyncio.sleep(0.02)
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor._caller = caller
    archived = asyncio.run(
        executor.run_batch(
            [RemoteDelegation(tool_call_id="call-0", agent_id="billing")],
            parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
    )

    assert archived["call-0"].elapsed_ms >= 15, (
        f"elapsed_ms 未随真实耗时增长，计时源疑似被换掉了：{archived['call-0'].elapsed_ms}"
    )

    entries = _members_of(store, "p1", "billing")
    running = _entry_by_call(entries, "call-0")
    started_at = running.get("startedAt", "")
    assert started_at, "started_at 未填"

    from datetime import datetime  # noqa: PLC0415  就地导入，仅这条判据要解析

    parsed = datetime.fromisoformat(started_at)
    assert parsed.tzinfo is not None, f"started_at 缺时区：{started_at!r}"
    assert parsed.year >= 2024, (
        f"started_at 不像一个真实的墙上时间，疑似被换成了 monotonic 的返回值：{started_at!r}"
    )


def test_continuation_result_reaches_the_snapshot_after_a_callback_settled_the_member() -> None:
    """成员被推送回调落定为要求输入、续轮认领推进之后，**续轮的结果仍要写进快照**。

    这是远端续接的主流程：远端经回调报要求输入 -> 客户端补充 -> 续轮在进程内认领
    （快照上的成员仍是等输入）-> 续轮拿到完成结果。若这一步不写，快照里的成员停在等输入、
    没有回灌值：本地智能体已拿到结果，快照却还在提供这个等待点，同批结果也补不齐。

    **「先到者胜」不能按「被回调认领过」判**：回调认领给成员打的是「已认领」标记，
    而续轮认领不会清它。拿这个标记当「已终态」，续轮结果就被当成后到者丢掉——
    但它不是后到者，它是这个等待点自己的下一步。
    """
    store = RecordingTaskStore()
    executor = _executor(store)

    async def first_round(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
        if delegation.tool_call_id == "call-0":
            await executor.on_member_remote_id(delegation.tool_call_id, "remote-0")
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_PENDING_INPUT,
                content="远端要求补充",
            )
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    async def go():
        executor._caller = first_round
        await executor.run_batch(
            [RemoteDelegation(tool_call_id="call-0", agent_id="billing"),
             RemoteDelegation(tool_call_id="call-1", agent_id="billing")],
            parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )
        # 远端随后又经推送回调报了一次要求输入：这一步给成员打上「已认领」。
        await executor.claim_callback("remote-0", {"state": "TASK_STATE_INPUT_REQUIRED"})
        # 客户端补充到达，续轮在进程内认领这个等待点。
        continuation = await executor.waiting_member(
            parent_task_id="p1", agent_id="billing", tool_call_id="call-0"
        )
        assert isinstance(continuation, tuple), f"前置：应命中等待点，实得 {continuation!r}"

        async def second_round(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="done"
            )

        executor._caller = second_round
        await executor.run_batch(
            list(continuation), parent_context_id="c", parent_task_id="p1", agent_id="billing",
        )

    asyncio.run(go())

    entry = _entry_by_call(_members_of(store, "p1", "billing"), "call-0")
    assert entry["state"] == "COMPLETED", f"续轮结果没写进快照，成员停在 {entry.get('state')}：{entry}"
    assert entry.get("result"), f"续轮的回灌值没写进快照：{entry}"


# ── 收尾与守卫分支 ──────────────────────────────────────────────
# 下面这组守的是**错误路径与提前返回**。它们此前一条判据都没有——
# 准出新增的「新增产品行有判据执行过」在本分支上判出九行无人碰过，全部落在这里。
# 这类分支的共同点是：**走到它们时系统已经不正常**（没接存储、影子不在、存储抛异常），
# 而它们决定的是「异常怎么收场」。没有判据时，改坏了也没人知道——
# 单机顺利路径上永远走不到。


def test_waiting_member_returns_nothing_without_a_parent_task_id() -> None:
    """没有父任务标识时直接返回空，不去碰快照。

    续接查询是读路径，缺少定位影子任务所需的父标识时**不该去构造任何键**——
    拿空串拼出来的影子键会落到一个谁也不拥有的位置上。

    怎样才会失败：去掉这道前置、拿空父标识去拼影子键即红。
    """
    executor = _executor(RecordingTaskStore())
    got = asyncio.run(
        executor.waiting_member(parent_task_id="", agent_id="billing", tool_call_id="call-0")
    )
    assert got is None, f"缺父任务标识时不该返回任何等待成员，实得 {got}"


def test_a_sibling_that_has_not_settled_is_not_carried_into_the_continuation() -> None:
    """同轮里仍在运行、尚无结果的兄弟成员**不算已落定**，不进续轮的兄弟结果集。

    续轮要带上的是同批**已出结果**的兄弟；把还在跑的也带上，下游会把一个空值
    当成那个兄弟的答复。

    怎样才会失败：去掉「无结果或仍在活动态就跳过」这一支，未落定的兄弟会被带进去，
    本条转红。
    """
    member = BatchMemberEntry(tool_call_id="me", round_id="r1")
    in_flight = BatchMemberEntry(
        tool_call_id="sib-running", round_id="r1", state="RUNNING", has_result=False
    )
    settled = BatchMemberEntry(
        tool_call_id="sib-done", round_id="r1", state="COMPLETED",
        has_result=True, result="v", node_id="n1",
    )
    got = RemoteBatchExecutor._settled_siblings([member, in_flight, settled], {member.tool_call_id})
    assert [s.tool_call_id for s in got] == ["sib-done"], (
        f"只有已落定的兄弟该被带进续轮，实得 {[s.tool_call_id for s in got]}"
    )


class _CountingStore(RecordingTaskStore):
    """记下每一次读、写、删的存储替身：判据据调用次数断言「不碰存储」，不靠替身抛异常报警——
    实现若以宽泛的异常捕获包住存储调用，抛出的警报会被吞掉，判据照绿（待修清单 N73）。
    """

    def __init__(self) -> None:
        super().__init__()
        self.calls: list[tuple[str, str]] = []

    async def get(self, task_id: str, context=None):  # noqa: ANN001
        self.calls.append(("get", task_id))
        return await super().get(task_id, context)

    async def save(self, task: _Task, context=None) -> None:  # noqa: ANN001
        self.calls.append(("save", task.id))
        await super().save(task, context)

    async def delete(self, task_id: str, context=None) -> None:  # noqa: ANN001
        self.calls.append(("delete", task_id))
        self.tasks.pop(task_id, None)


def _claimed_wait_point(store: RecordingTaskStore) -> tuple[RemoteBatchExecutor, RemoteDelegation]:
    """经生产路径占住一个远端等待点：成员落为要求输入写进快照，再由 `waiting_member` 认领。"""
    executor = _executor(store)
    asyncio.run(
        executor._record_wait_state(
            "p1", "billing",
            RemoteDelegation(tool_call_id="call-0", agent_id="billing", tool_name="billing", remote_task_id="rt-0"),
            MemberOutcome(tool_call_id="call-0", outcome=OUTCOME_PENDING_INPUT, content="请补充"),
        )
    )
    verdict = asyncio.run(
        executor.waiting_member(parent_task_id="p1", agent_id="billing", tool_call_id="call-0")
    )
    assert isinstance(verdict, tuple) and verdict[0].claim_token, f"前提：等待点应被认领，实为 {verdict!r}"
    return executor, verdict[0]


def _still_claimed(executor: RemoteBatchExecutor) -> bool:
    """等待点仍被占着：下一条续接被拒 `REMOTE_BATCH_ALREADY_ACTIVE`（生产路径的读数，不读内部表）。"""
    verdict = asyncio.run(
        executor.waiting_member(parent_task_id="p1", agent_id="billing", tool_call_id="call-0")
    )
    return getattr(verdict, "code", "") == "REMOTE_BATCH_ALREADY_ACTIVE"


def test_release_wait_point_without_the_tool_call_id_leaves_the_claim_alone() -> None:
    """缺委托标识时还回等待点直接放弃：带着认领标记也不删认领，不碰存储，不抛错。

    它是**收尾路径**：调用方多半已经在处理另一个失败了，这里再抛一次会盖掉原始错因。

    怎样才会失败：去掉「缺委托标识即放弃」，按认领标记把这条认领删掉，下一条续接就不再被拒（本条转红）。
    """
    store = _CountingStore()
    executor, held = _claimed_wait_point(store)
    store.calls.clear()

    asyncio.run(
        executor.release_wait_point(
            parent_task_id="p1", agent_id="billing", tool_call_id="", claim=held.claim_token
        )
    )

    assert store.calls == [], f"还回等待点碰了存储：{store.calls}"
    assert _still_claimed(executor), "缺委托标识的还回删掉了认领"


def test_release_wait_point_without_the_parent_task_id_leaves_the_claim_alone() -> None:
    """缺父任务标识时还回等待点直接放弃：别的父任务上的认领不动，不碰存储，不抛错。

    **这一半守卫没有可观测的后果**：`waiting_member` 对空的父任务标识直接返回，空父任务标识的键上
    从来不会有认领，去掉这一半守卫，还回也只是在一个空键上什么都不做（变异实测本条仍绿）。本条钉住的是
    「缺父任务标识不误伤 p1 上的认领、不碰存储」这一对外结果。
    """
    store = _CountingStore()
    executor, held = _claimed_wait_point(store)
    store.calls.clear()

    asyncio.run(
        executor.release_wait_point(
            parent_task_id="", agent_id="billing", tool_call_id="call-0", claim=held.claim_token
        )
    )

    assert store.calls == [], f"还回等待点碰了存储：{store.calls}"
    assert _still_claimed(executor), "缺父任务标识的还回删掉了别的父任务上的认领"


def test_release_wait_point_only_drops_the_claim_and_never_touches_the_store() -> None:
    """还回等待点只删进程内认领、不读写存储——认领只记在进程内，快照上的成员从未被改写
    （`waiting_member` 的约定）；收尾路径上碰存储出错会盖掉原始错因。

    同组此前另有两条（影子不在时不新建、不在运行中的成员不改写），自还回等待点不再读写存储
    （77a67e290）起它们测的写入已不存在、恒绿；两者要防的「新建影子」「改写成员」都是碰存储，并入本条的
    「零次存储调用」。

    怎样才会失败：还回时去读、写或删存储（替身记下的调用非空），或没删掉自己那条认领，本条转红。
    """
    store = _CountingStore()
    executor, held = _claimed_wait_point(store)
    before = dict(store.tasks)
    store.calls.clear()

    asyncio.run(
        executor.release_wait_point(
            parent_task_id="p1", agent_id="billing", tool_call_id="call-0", claim=held.claim_token
        )
    )

    assert store.calls == [], f"还回等待点碰了存储：{store.calls}"
    assert store.tasks == before, "还回等待点改了存储里的任务"
    assert not _still_claimed(executor), "自己那条认领没有删掉，下一条续接仍被拒"


def test_writing_member_state_gives_up_when_no_shadow_can_be_created(monkeypatch) -> None:
    """影子任务既不在、也造不出来时，成员落态写入放弃，不抛错。

    影子任务工厂返回空意味着这一路根本没有可写的载体；此时抛错会把
    「诊断快照写不了」升级成「这次远端调用失败」，而两者的处置完全不同。

    怎样才会失败：去掉这道放弃、继续拿 None 去取快照，本条会以属性错误失败。
    """
    store = RecordingTaskStore()
    executor = _executor(store)
    #: 用 monkeypatch 设属性，不直接赋值：直接写 `executor._new_shadow = lambda ...`
    #: 会同时踩两条——pylint 的 `lambda-assign`（lambda 赋给名字）与 mypy 的
    #: `method-assign`（给实例赋方法）。两条红出自同一行，换一种设法一并消掉，
    #: 而替身行为不变。
    monkeypatch.setattr(executor, "_new_shadow", lambda task_id: None)  # noqa: ARG005
    delegation = RemoteDelegation(tool_call_id="call-0", agent_id="billing")
    asyncio.run(
        executor._write_member_state_locked("shadow-x", "p1", delegation, "RUNNING")
    )
    assert store.tasks == {}, f"造不出影子时不该写出任何任务，实得 {list(store.tasks)}"
