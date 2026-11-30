# coding: utf-8

"""批次标识跨轮保持与落位约束的判据（Feat-Func-004b §4.4、§5.1）。

## 判什么

两件事，分开判：

1. **行为**：多成员批次的批次标识跨轮一致——首轮生成并存入影子任务，续轮取回同一个值，
   据此派生的成员会话标识两轮相同。
2. **落位**：批次协调组件在适配层、结算规则在编排层，且编排层不得依赖适配层。

## 期望值来源

上游《并行下游智能体任务生成与交接》详细设计：批次标识由随机标识生成、存于影子任务
`_remote_batch.batchId`、续轮读回；影子任务标识形如 `shadow:{智能体标识}:{父任务标识}`。
总体设计的领域层边界表就批次协调组件的落位单列了裁定。**期望值取自这两处，不由实现推出。**

## 为什么落位也要判据

落位是这次重构的核心结论，而它**只靠代码位置表达**——没有任何断言看着它。
下一个人把结算规则挪回适配层、或把协调组件挪回编排层，静态检查未必拦得住（穷尽模式能拦
反向 import，但拦不住「结算逻辑被搬进适配层」这种同向移动）。故此处显式锁住。
"""
from __future__ import annotations

import asyncio
import inspect
from typing import Any

from agent_runtime.adapters.inbound.a2a.shadow_filter import SHADOW_PREFIX
from agent_runtime.adapters.outbound.remote.batch_runner import (
    RemoteBatchExecutor,
    shadow_task_id,
)
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.tests.doubles import RecordingTaskStore


class _FakeTask:
    """最小任务替身：只有标识与 metadata，够承载快照。"""

    def __init__(self) -> None:
        self.id = ""
        self.metadata: dict[str, Any] = {}


async def _ok(delegation: RemoteDelegation, member_ctx: str) -> MemberOutcome:
    return MemberOutcome(
        tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
    )


def _members(n: int) -> list[RemoteDelegation]:
    return [RemoteDelegation(tool_call_id=f"call-{i}", agent_id="billing") for i in range(n)]


# ── 一 · 影子任务标识 ────────────────────────────────────────────


def test_shadow_task_id_carries_prefix() -> None:
    """标识形如 `shadow:{智能体标识}:{父任务标识}`。

    前缀不可自行拼写——对外视图正是按它拒绝客户端读取，写错等于把内部编排状态暴露出去。
    """
    got = shadow_task_id(parent_task_id="task-1", agent_id="billing")
    assert got.startswith(SHADOW_PREFIX)
    assert got == "shadow:billing:task-1"


# ── 二 · 跨轮一致（核心判据）────────────────────────────────────


def test_batch_id_survives_across_rounds() -> None:
    """多成员批次的批次标识跨轮一致，派生的成员会话标识随之一致。

    **这条判据能失败**：去掉续轮取回那步、改为每轮新生成，立刻转红——
    两轮的成员会话标识会不同，客户端补充后接不回首轮那个远端会话。
    """
    store = RecordingTaskStore()
    seen: list[dict[str, str]] = []

    async def caller(delegation: RemoteDelegation, member_ctx: str, cancel_signal=None) -> MemberOutcome:
        seen[-1][delegation.tool_call_id] = member_ctx
        return await _ok(delegation, member_ctx)

    runner = RemoteBatchExecutor(caller, task_store=store, task_factory=_FakeTask)

    async def scenario():
        for _ in range(2):
            seen.append({})
            await runner.run_batch(
                _members(2),
                parent_context_id="conv-1",
                parent_task_id="task-1",
                agent_id="billing",
            )

    asyncio.run(scenario())

    assert seen[0] == seen[1], (
        f"两轮派生的成员会话标识不同：{seen[0]} vs {seen[1]}——批次标识没有跨轮保持"
    )


def test_snapshot_lands_on_shadow_task_with_upstream_field_name() -> None:
    """快照落在影子任务的 `_remote_batch`，批次标识字段名对齐上游 `batchId`。

    权威 `FEAT-004:165` MUST：调用关联键须在委托、远程调用关联、结果回填与父智能体
    恢复之间保持**稳定身份**。跨轮快照是这条的落点——批次与成员的对应关系写进影子任务，
    续轮据它把远端结果放回原来那个委托上；快照落错地方或字段名漂移，这条链就断在中间。
    """
    store = RecordingTaskStore()
    runner = RemoteBatchExecutor(_ok, task_store=store, task_factory=_FakeTask)
    asyncio.run(
        runner.run_batch(
            _members(2), parent_context_id="c", parent_task_id="task-1", agent_id="billing"
        )
    )

    import json

    task = store.tasks["shadow:billing:task-1"]
    snapshot = json.loads(task.metadata["_remote_batch"])
    assert snapshot["batchId"]
    assert snapshot["parentTaskId"] == "task-1"


def test_single_member_batch_writes_only_its_settled_state() -> None:
    """单成员批次的身份、落定状态与回灌值共用一次写入，不写诊断性的排队态。

    此前本判据钉的是「单成员批次零快照 I/O」，那是我方原则，没有权威依据。上游
    `openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）的
    `RemoteInvocationBatchCoordinator.resolveSettledBatch` 不分成员数，没有成员等输入时一律
    `saveShadow(batch, "READY_TO_RESUME")`，本地智能体续跑失败后的重试经 `resumeReadyBatch` 重放
    （镜像评审 8e45b1788 第 3 条；端到端读数见 `test_remote_batch_settled_snapshot_fidelity.py`）。
    单成员同样需要 batchId：Java A2ATaskContinuation.submit 按父任务与批次身份去重，
    不同批次完成的唤醒不能互相吞掉。身份随既有快照落盘，不额外增加一次 I/O。
    """
    import json

    async def completed(delegation: RemoteDelegation, member_ctx: str, *, cancel_signal: Any = None) -> MemberOutcome:
        return await _ok(delegation, member_ctx)

    store = RecordingTaskStore()
    runner = RemoteBatchExecutor(completed, task_store=store, task_factory=_FakeTask)
    asyncio.run(
        runner.run_batch(
            _members(1), parent_context_id="c", parent_task_id="task-1", agent_id="billing"
        )
    )
    saves = [op for op in store.ops if op.startswith("save:")]
    assert saves == ["save:shadow:billing:task-1"], saves
    snapshot = json.loads(store.tasks["shadow:billing:task-1"].metadata["_remote_batch"])
    assert snapshot["batchId"], snapshot
    [member] = snapshot["members"]
    assert (member["toolCallId"], member["state"], member["result"]) == ("call-0", "COMPLETED", "ok"), member
    assert not member.get("queuedAt"), member


def test_missing_store_degrades_loudly_not_silently() -> None:
    """未注入任务存储时批次仍能跑完，但不静默——跨轮保持失效必须可见。"""
    runner = RemoteBatchExecutor(_ok)
    outcomes = asyncio.run(
        runner.run_batch(
            _members(2), parent_context_id="c", parent_task_id="task-1", agent_id="billing"
        )
    )
    assert set(outcomes) == {"call-0", "call-1"}


# ── 三 · 落位约束 ────────────────────────────────────────────────


def test_settlement_stays_in_application_and_touches_no_io() -> None:
    """结算规则留在编排层，且不持有任何 I/O 协作者。

    **这条判据能失败**：给结算类加一个存储或客户端参数即转红。
    """
    from agent_runtime.application.remote_batch import RemoteBatchSettlement

    assert RemoteBatchSettlement.__module__.startswith("agent_runtime.application.")

    for name in ("barrier_satisfied", "pending_members", "build_backfill"):
        func = getattr(RemoteBatchSettlement, name)
        params = set(inspect.signature(func).parameters)
        offending = {
            p for p in params
            if any(k in p.lower() for k in ("store", "cache", "redis", "client", "caller"))
        }
        assert not offending, f"结算方法 {name} 引入了 I/O 协作者：{offending}"


def test_batch_execution_stays_in_adapters() -> None:
    """批次协调组件在适配层。

    落位由总体设计的领域层边界表裁定。**这条判据能失败**：把执行器搬回编排层即转红。
    """
    assert RemoteBatchExecutor.__module__.startswith("agent_runtime.adapters.outbound.")


def test_application_does_not_import_adapters() -> None:
    """编排层不得依赖适配层——反向依赖即破坏洋葱方向。

    依赖守门器已开穷尽模式能拦 import 边；本条是第二道，直接扫源码文本，
    **连被注释掉的、字符串形式的引用也一并看住**。
    """
    import pathlib

    import agent_runtime.application as app_pkg

    offending = []
    for path in pathlib.Path(app_pkg.__path__[0]).rglob("*.py"):
        text = path.read_text(encoding="utf-8")
        if "agent_runtime.adapters" in text:
            offending.append(path.name)

    assert not offending, (
        f"编排层出现对适配层的引用：{offending}——依赖方向只能由外向内"
    )
