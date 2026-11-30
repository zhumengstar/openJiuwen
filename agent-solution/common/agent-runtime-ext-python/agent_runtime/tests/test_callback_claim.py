# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,protected-access


"""异步回调的认领判据（Feat-Func-004b §4.8）。

## 判什么

回调接收入口此前只到「记一条错误日志后放弃」——编排层没有回灌方法，
回灌后的分派是登记态。本组判据钉住分派这一侧的四种到达情形与早到留存。

## 期望值来源

我方详设 §4.8.2 的四种到达情形表（匹配到未终态成员／匹配到已终态成员／无匹配即早到／
载荷无远端任务标识），与 §5.1 的容量逐出规则。对标形态见
`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java`
的 `recoverCallback`、`recoverShadow`、`rememberEarlyCallback`。**不由被测代码推出**。

## 怎样才会失败

- 认领不写回快照 → 落定那条转红
- 已终态成员被重复应用 → 幂等那条转红
- 早到回调被丢弃 → 留存那条转红
- 登记时不反查早到表 → 反查那条转红（早到表只进不出）
- 无标识载荷入表 → 不入表那条转红
"""
from __future__ import annotations

import asyncio
import json
from typing import NamedTuple

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import (
    MEMBER_STATE_COMPLETED,
    MEMBER_STATE_RUNNING,
    OUTCOME_COMPLETED,
    OUTCOME_PENDING_INPUT,
    REMOTE_BATCH_ALREADY_ACTIVE,
    MemberOutcome,
    RemoteBatchExecutor,
    RemoteContinuationRejected,
    RemoteDelegation,
    shadow_task_id,
)
from agent_runtime.tests.doubles import RecordingTaskStore


class _Task:
    """任务替身。

    `metadata` 用普通字典。**它比真实对象宽松**：真实任务的元数据是协议库的结构体，
    不支持字典的取值方法。产品代码曾按那个方法判定，对真实对象恒走「取不到」分支——
    写得进读不回，而本组判据全绿。真实形态的贯通验证另立一组（见
    `test_real_store_contract.py`），本组只验认领逻辑本身。
    """

    def __init__(self, task_id: str = "") -> None:
        self.id = task_id
        self.metadata: dict = {}


def _executor(store: RecordingTaskStore | None = None) -> RemoteBatchExecutor:
    store = store if store is not None else RecordingTaskStore()
    counter = {"n": 0}

    def _factory() -> _Task:
        counter["n"] += 1
        return _Task()

    runner = RemoteBatchExecutor(
        caller=object(), task_store=store, task_factory=_factory
    )
    # 任务工厂产出的对象没有标识，新建时由调用方赋值——与生产一致
    original = runner._new_shadow

    def _new_shadow(task_id: str):  # noqa: ANN202
        task = original(task_id)
        if task is not None:
            task.id = task_id
        return task

    runner._new_shadow = _new_shadow  # type: ignore[assignment]
    return runner


def _snapshot(store: RecordingTaskStore, parent: str, agent: str) -> dict:
    task = store.tasks[shadow_task_id(parent_task_id=parent, agent_id=agent)]
    return json.loads(task.metadata["_remote_batch"])


class _RaceStore(RecordingTaskStore):
    """两次读之间被别的写入方落定：`list` 给的还是未落定那份，随后第一次 `get` 才落定它。

    模拟的是真实竞态——同步路径把成员写成结果性终态时**不置 `settled`**，
    而那次写入正好落在认领的两次读之间。
    """

    def __init__(self) -> None:
        super().__init__()
        self.settle_on_next_get = False

    async def get(self, task_id: str, context):  # noqa: ANN001,ANN201
        task = await super().get(task_id, context)
        if task is not None and self.settle_on_next_get:
            self.settle_on_next_get = False
            snap = json.loads(task.metadata["_remote_batch"])
            for member in snap["members"]:
                member["state"] = MEMBER_STATE_COMPLETED
            task.metadata["_remote_batch"] = json.dumps(snap)
        return task


# ── 向后兼容与竞态：两条各自钉住一支没有别的判据走得到的路径 ─────────


def test_a_resume_is_rejected_from_an_old_snapshot_that_has_no_claim_marker() -> None:
    """锚点指向的成员在快照上停在运行中、执行器里没有认领：仍按「已被推进」拒，不落回本地。

    **这条专钉锚点那一支。** 当前版本的续轮认领只记在进程内、不改写快照（见 `waiting_member`），
    快照上停在排队或运行中的续轮成员只会出自本层早先的版本——它把认领写进快照。
    并发判据都先被进程内认领截住、走不到锚点这一支，本条是它唯一的执行者。

    造法：登记成员后手工把快照改成「成员运行中、没有认领标记键」，执行器里也没有认领。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        snap = _snapshot(store, "p1", "a1")
        snap["members"][0]["state"] = MEMBER_STATE_RUNNING
        snap.pop("resumeClaim", None)
        task = store.tasks[shadow_task_id(parent_task_id="p1", agent_id="a1")]
        task.metadata["_remote_batch"] = json.dumps(snap)
        assert "resumeClaim" not in _snapshot(store, "p1", "a1"), \
            "前提：快照上没有认领标记，这条判据测的就是这个形态"
        return await runner.waiting_member(
            parent_task_id="p1", agent_id="a1", tool_call_id="tc-1",
        )

    rejected = asyncio.run(_run())
    assert isinstance(rejected, RemoteContinuationRejected), \
        f"旧快照上的在途等待点应判「已被推进」，实得 {rejected!r}"
    assert rejected.code == REMOTE_BATCH_ALREADY_ACTIVE


def test_a_callback_settling_between_the_two_reads_is_not_applied() -> None:
    """列快照与取快照之间成员被别的写入方落定：认领按空操作收掉，不改写成员。

    `_claim_from_shadows` 有两层判重：列影子时读的那份快照一层，拿到快照锁之后
    重新取一次再判一层。**第二层专防这个竞态**——两次读之间，同步路径可能已经把
    成员写成结果性终态，而那条路径不置 `settled`。

    既有的迟到回调判据只走得到第一层：它落定在前、回调在后，列快照时成员就已是终态。
    本条让存储在第二次读时才落定，正是第二层要挡的形态。

    **怎样才会失败**：第二层判重去掉或改回只看 `settled`，回调会把一个已落定的成员
    改写回要求输入，状态断言转红。
    """
    store = _RaceStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        assert _snapshot(store, "p1", "a1")["members"][0]["state"] != MEMBER_STATE_COMPLETED, \
            "前提：列快照那一刻成员还没落定，否则测到的是第一层判重"
        store.settle_on_next_get = True
        return await runner.claim_callback("remote-1", {"state": "input_required"})

    claimed = asyncio.run(_run())
    assert claimed is True, "已落定的成员应被按空操作收掉，而不是报没匹配到"
    after = _snapshot(store, "p1", "a1")["members"][0]
    assert after["state"] == MEMBER_STATE_COMPLETED, \
        "第二层判重没挡住：迟到的回调把两次读之间已落定的成员改写了"
    assert after["settled"] is False, "空操作不该置 settled——那个标志属于真正认领的那一侧"


# ── 端到端：登记 → 回调 → 落定 ───────────────────────────────


def test_registered_member_is_settled_by_callback() -> None:
    """登记了远端任务标识的成员，被回调落定。

    这是整条链路的主干：登记不写标识，认领就永远匹配不到。

    **这条判据能失败**：登记时不写标识、或认领时不写回快照，都转红。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        return await runner.claim_callback("remote-1", {"state": "completed"})

    assert asyncio.run(_run()) is True, "已登记的成员未被认领"

    members = _snapshot(store, "p1", "a1")["members"]
    assert len(members) == 1
    assert members[0]["settled"] is True, "认领后成员未落定，结算判定不会通过"


def test_claim_is_idempotent_on_settled_member() -> None:
    """已终态成员的重复回调是**空操作**，仍返回已认领。

    投递方重试或远端重投时会二次到达。重复应用会让快照被反复改写；
    返回未认领则会让投递方以为失败而继续重投。

    **这条判据能失败**：去掉已终态分支立刻转红——第二份载荷会覆盖第一份的摘要。

    **判据比对的是快照内容，不是写入次数。** 曾用写入次数做期望值，红了；
    排查后确认生产行为是幂等的（两次认领后快照逐字节相同），多出的那次写入
    由判据自己替换 `save` 引入。**期望值必须取可观察的对外效果**——
    「写了几次」是实现细节，「快照变没变」才是这条设计约束的内容。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        await runner.claim_callback("remote-1", {"state": "completed"})
        first = json.dumps(_snapshot(store, "p1", "a1"), sort_keys=True)
        # 第二次带**不同载荷**：内容相同的话，即使被重复应用也看不出来
        second_result = await runner.claim_callback(
            "remote-1", {"state": "failed", "code": "REMOTE_REJECTED"}
        )
        second = json.dumps(_snapshot(store, "p1", "a1"), sort_keys=True)
        return second_result, first, second

    claimed, first, second = asyncio.run(_run())
    assert claimed is True, "已终态成员的重复回调应仍返回已认领"
    assert first == second, (
        "重复回调改写了快照——已落定的成员被第二份载荷覆盖。"
        f"\n首次：{first}\n二次：{second}"
    )


class _Observed(NamedTuple):
    """一轮观测的全部读数——**具名而不是六元组**：社区门禁 `G.FNM.05` 对返回值
    个数较多的语句要求具名封装。解包后仍用原来的名字，断言不受影响。"""

    before_entry: dict
    after_entry: dict
    before: str
    after: str
    claimed: bool
    resumed: object


def test_late_callback_does_not_overwrite_a_synchronously_settled_member() -> None:
    """同步路径已把成员写成结果性终态之后，迟到的回调不得改写状态、不得重占等待点。

    ## 它补的是哪个缝

    上一条判的是「被回调落定过」的成员（`settled` 为真）。**本条判的是它的孪生情形**：
    同步与流式路径经 `_record_wait_state` 把成员写成完成／失败／超时时
    **不置 `settled`**——那个标志属于回调认领这一侧。而认领的判重此前只看 `settled`，
    于是一条迟到的回调在一个**已经把结果交给本地智能体**的成员上仍被应用：

    1. 状态被改写回要求输入；
    2. 等待点随之被重新占住，**下一次本地续接会被错误路由到远端**——
       而消除这条错路由正是本次改动的目的。

    ## 期望值来源

    社区评审 2026-09-21 在合并请求 577 上给出的最小复现：两成员批次同步完成后条目为
    `('a', 'COMPLETED', False, 'ok-a')`，投递要求输入的回调后变成
    `('a', 'INPUT_REQUIRED', True, 'ok-a')`，且随后的续接会返回远端委派。
    **不由被测代码推出。**

    ## 怎样才会失败

    把两处判重条件任一改回只看 `settled`，状态断言立刻转红。

    **先断言前提**：同步落态之后必须是「状态为完成、而 `settled` 为假」——
    缺陷正是从这个形态里长出来的。哪天这个前提变了，本条要当场红，
    而不是安静地不再测它该测的东西。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        # 同步路径落态：写成完成、带回灌值，**不置 settled**
        await runner._record_wait_state(
            "p1", "a1",
            RemoteDelegation(tool_call_id="tc-1", agent_id="a1", remote_task_id="remote-1"),
            MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_COMPLETED, content="ok-a"),
        )
        before_entry = _snapshot(store, "p1", "a1")["members"][0]
        before = json.dumps(_snapshot(store, "p1", "a1"), sort_keys=True)

        # 迟到的回调：远端在本地已拿到结果之后才报「要求输入」
        claimed = await runner.claim_callback("remote-1", {"state": "input_required"})
        after_entry = _snapshot(store, "p1", "a1")["members"][0]
        after = json.dumps(_snapshot(store, "p1", "a1"), sort_keys=True)

        # 第二重后果：等待点有没有被重新占住
        resumed = await runner.waiting_member(
            parent_task_id="p1", agent_id="a1", tool_call_id="local"
        )
        return _Observed(before_entry, after_entry, before, after, claimed, resumed)

    seen = asyncio.run(_run())
    before_entry, after_entry, before, after, claimed, resumed = seen

    assert before_entry["state"] == "COMPLETED", (
        f"前提不成立：同步落态后状态应为 COMPLETED，实得 {before_entry['state']!r}")
    assert before_entry.get("settled", False) is False, (
        "前提不成立：同步落态不该置 settled——本条判的就是「只看 settled 会漏判」")

    assert claimed is True, "已达结果性终态的成员，迟到回调应按空操作处理并仍返回已认领"
    assert after_entry["state"] == "COMPLETED", (
        f"迟到的回调把已完成的成员改写成了 {after_entry['state']!r}——"
        "本地智能体已经拿到结果，状态却退回等输入")
    assert before == after, (
        f"迟到的回调改写了快照。\n改写前：{before}\n改写后：{after}")
    assert not isinstance(resumed, tuple), (
        "已完成的成员被迟到回调重占了等待点——下一次本地续接会被错误路由到远端，"
        f"实得 {resumed!r}")


def test_a_continuation_sync_result_leaves_no_trace_of_the_discarded_callback() -> None:
    """续轮上回调先落定条目、随后续轮同步结果（又要求输入）覆盖：条目不再留着被丢弃回调写下的
    落定标志与回调摘要（待修清单 N67）。

    上游 `RemoteInvocationBatchCoordinator` 续轮落定后 `saveShadow` 以内存批次整份写出成员
    （`RemoteInvocationBatchMapper.snapshot`），被覆盖的回调在快照上不留任何痕迹。**怎样才会失败**：此前覆盖
    沿用原条目，`settled` 仍为真、`callback` 仍是回调摘要，诊断读数（执行树按 `settled` 记成已完成）与成员实际
    在等输入相矛盾。
    """
    store = RecordingTaskStore()
    runner = _executor(store)
    delegation = RemoteDelegation(tool_call_id="tc-1", agent_id="a1", remote_task_id="remote-1")

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1", tool_call_id="tc-1", remote_task_id="remote-1",
        )
        assert await runner.claim_callback("remote-1", {"state": "failed"})
        claimed = _snapshot(store, "p1", "a1")["members"][0]
        await runner._record_wait_state(
            "p1", "a1", delegation,
            MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_PENDING_INPUT, content="more?"),
        )
        return claimed, _snapshot(store, "p1", "a1")["members"][0]

    claimed, entry = asyncio.run(_run())

    assert claimed.get("settled") is True and "callback" in claimed, f"前提不成立：回调未落定条目：{claimed}"
    assert entry["state"] == "INPUT_REQUIRED", entry
    assert entry.get("settled") is False and "callback" not in entry, entry


def test_a_first_round_completed_sync_result_drops_the_callback_summary() -> None:
    """首轮回调报失败、同步结果为完成（以同步结果为准）：回调摘要不留，落定标志随完成态保留（待修清单 N67）。"""
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1", tool_call_id="tc-1", remote_task_id="remote-1",
        )
        assert await runner.claim_callback("remote-1", {"state": "failed"})
        await runner._record_wait_state(
            "p1", "a1", RemoteDelegation(tool_call_id="tc-1", agent_id="a1"),
            MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_COMPLETED, content="ok"),
        )
        return _snapshot(store, "p1", "a1")["members"][0]

    entry = asyncio.run(_run())

    assert entry["state"] == "COMPLETED" and entry.get("result") == "ok", entry
    assert "callback" not in entry and entry.get("settled") is True, entry


# ── 早到：留存与反查 ─────────────────────────────────────────


def test_early_callback_is_kept_not_discarded() -> None:
    """无匹配的回调被**留存**，不丢弃。

    远端可能受理后立即完成并投递，早于本地把成员写进快照。丢弃会让一个正常的
    回调永久丢失——而这类丢失不产生任何错误信号，只表现为父智能体等到超时。

    **这条判据能失败**：把留存改为丢弃立刻转红。
    """
    runner = _executor()

    claimed = asyncio.run(runner.claim_callback("remote-early", {"state": "done"}))

    assert claimed is False, "无匹配时应返回未认领"
    assert runner.take_early_callback("remote-early") == {"state": "done"}, (
        "早到回调未被留存——该成员会一直等到调用超时"
    )


def test_registration_claims_the_early_callback() -> None:
    """登记成员时**反查早到表**，命中即认领并摘除。

    不做这一步，早到表只进不出，而那个回调对应的成员永远等不到结果。

    **这条判据能失败**：去掉登记时的反查立刻转红。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        # 回调先到
        await runner.claim_callback("remote-2", {"state": "completed"})
        # 批次随后登记
        hit = await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-2",
        )
        return hit

    hit = asyncio.run(_run())

    assert hit == {"state": "completed"}, "登记时未命中早到回调"
    assert runner.take_early_callback("remote-2") is None, "命中后未从早到表摘除"
    assert _snapshot(store, "p1", "a1")["members"][0]["settled"] is True, (
        "早到回调命中后成员未落定"
    )


# ── 无标识载荷 ───────────────────────────────────────────────


def test_payload_without_remote_task_id_is_not_kept() -> None:
    """载荷无远端任务标识时判未认领，且**不入早到表**。

    无标识者永远无法被认领，记它只会让表增长。

    **这条判据能失败**：把无标识载荷也记进早到表立刻转红。
    """
    runner = _executor()

    claimed = asyncio.run(runner.claim_callback("", {"state": "done"}))

    assert claimed is False
    assert len(runner._early_callbacks) == 0, "无标识载荷被记入早到表，表会只增不减"


# ── 容量与逐出 ───────────────────────────────────────────────


def test_early_table_evicts_oldest_beyond_capacity() -> None:
    """早到表超上限时按写入顺序**逐出最旧者**。

    永不被认领的早到回调（远端投递了本地从未发起的调用）会让表只进不出。

    **这条判据能失败**：去掉逐出立刻转红——表长会超过上限。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import (
        _EARLY_CALLBACK_CAPACITY,
    )

    runner = _executor()

    async def _run():
        for i in range(_EARLY_CALLBACK_CAPACITY + 5):
            await runner.claim_callback(f"remote-{i}", {"i": i})

    asyncio.run(_run())

    assert len(runner._early_callbacks) == _EARLY_CALLBACK_CAPACITY, (
        f"早到表未按上限逐出，实得 {len(runner._early_callbacks)} 条"
    )
    assert runner.take_early_callback("remote-0") is None, "最旧者未被逐出"
    assert runner.take_early_callback(
        f"remote-{_EARLY_CALLBACK_CAPACITY + 4}"
    ) is not None, "最新者被误逐"


def test_re_registering_same_member_updates_not_appends() -> None:
    """同一委托关联键重复登记时**更新其远端标识，不追加第二条**。

    成员重试会拿到新的远端任务标识。追加会让快照里同一成员有两条记录，
    旧的那条永远不会被落定，结算判定因此永远不通过。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        for remote in ("remote-old", "remote-new"):
            await runner.register_member(
                parent_task_id="p1", agent_id="a1",
                tool_call_id="tc-1", remote_task_id=remote,
            )

    asyncio.run(_run())

    members = _snapshot(store, "p1", "a1")["members"]
    assert len(members) == 1, f"同一成员被追加成 {len(members)} 条"
    assert members[0]["remoteTaskId"] == "remote-new"


# ── 缺件时的降级 ─────────────────────────────────────────────


def test_claim_without_store_returns_unclaimed_not_raises() -> None:
    """未注入任务存储时判未认领，**不抛出**。

    回调链路不应因装配不全而崩掉——接收侧据返回值选对外表现即可。
    """
    runner = RemoteBatchExecutor(caller=object())
    assert asyncio.run(runner.claim_callback("remote-1", {})) is False


def test_store_without_list_degrades_gracefully() -> None:
    """任务存储不支持列表时判未认领，不抛出。"""

    class _NoList:
        @staticmethod
        async def get(task_id, _ctx=None):  # noqa: ANN001,ANN201
            return None

        async def save(self, task, _ctx=None):  # noqa: ANN001
            pass

        async def delete(self, *_a, **_k):  # noqa: ANN002, ANN003, ANN201
            return None

    runner = RemoteBatchExecutor(caller=object(), task_store=_NoList())
    assert asyncio.run(runner.claim_callback("remote-1", {})) is False


@pytest.mark.parametrize("bad", [None, "不是列表", 42])
def test_malformed_snapshot_does_not_break_claiming(bad) -> None:  # noqa: ANN001
    """快照里的成员列表形态不符时跳过该影子任务，不抛出。

    一个坏快照不该让整条回调链路失效——其余影子任务仍应被扫描。
    """
    store = RecordingTaskStore()
    broken = _Task(shadow_task_id(parent_task_id="p0", agent_id="a0"))
    broken.metadata["_remote_batch"] = json.dumps({"members": bad})
    store.tasks[broken.id] = broken

    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        return await runner.claim_callback("remote-1", {"state": "done"})

    assert asyncio.run(_run()) is True, "坏快照阻断了对其他影子任务的扫描"


def test_re_registration_does_not_revive_a_settled_member() -> None:
    """重登记**不让已落定的成员复活**。

    这是本组抓到的真缺陷：登记时无条件把落定标记置回未落定，于是同一成员被重登记后，
    后续回调能覆盖已定结果——远端重投一个不同终态（完成 → 失败）就改写了它，
    而结算判定早已按第一个结果通过。

    重登记本身是正常的：成员重试会拿到新的远端任务标识。但**落定状态必须留住**。

    **这条判据能失败**：去掉落定保留立刻转红。
    """
    store = RecordingTaskStore()
    runner = _executor(store)

    async def _run():
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-1",
        )
        await runner.claim_callback("remote-1", {"state": "completed"})
        # 成员重试：同一委托关联键，新的远端任务标识
        await runner.register_member(
            parent_task_id="p1", agent_id="a1",
            tool_call_id="tc-1", remote_task_id="remote-retry",
        )
        return _snapshot(store, "p1", "a1")["members"][0]

    member = asyncio.run(_run())

    assert member["settled"] is True, (
        "重登记让已落定的成员复活了——后续回调可覆盖已定结果，"
        "而结算判定已按第一个结果通过"
    )
    assert member["callback"] == {"state": "completed"}, (
        f"已落定成员的结果摘要在重登记后丢失：{member.get('callback')}"
    )
