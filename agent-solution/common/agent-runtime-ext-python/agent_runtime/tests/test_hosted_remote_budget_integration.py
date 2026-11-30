"""FEAT-037b §4.7.2：远端委派共享预算（T90）——全进程一份许可，按属主撤销排队项。

判据钉在 `RemoteBatchExecutor` 传了 `remote_budget` 时的行为：

- 「队列已满」按属主在 `acquire` 时判定（`RemoteBudgetQueueFull`）→ 该成员判过载失败
  （`REMOTE_OVERLOADED` / `Remote invocation queue is full`），不发起、不占在途；
- 排队等待超时（`RemoteBudgetQueueWaitTimedOut`）→ 该成员判过载失败（排队超时文案）；
- 实例停止只撤本属主的排队项（`RemoteBudgetOwnerCancelled`）→ 该成员判取消
  （`REMOTE_CANCELED` / `Hosted agent is stopping`），运行中的成员不受影响；
- 完成、失败、取消、超时竞争下许可恰释放一次（收尾时 `in_flight` 归零）。

不传 `remote_budget` 时走旧的私有信号量路径，既有远端/批次判据不变（另见
`test_remote_*` / `test_batch_*`）。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.application.hosted_budget import SharedRemoteBudget
from agent_runtime.domain.remote.delegation import (
    CATEGORY_CANCELED,
    CATEGORY_OVERLOADED,
    OUTCOME_CANCELED,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    MemberOutcome,
    RemoteDelegation,
)


def _members(count: int = 2) -> list[RemoteDelegation]:
    return [
        RemoteDelegation(tool_call_id=f"c{i}", agent_id="remote", node_id=f"n{i}")
        for i in range(count)
    ]


def _blocking_caller(gate: asyncio.Event):
    """所有成员都挡住，直到 `gate` 置位才落定——用于让持有许可的成员一直占着槽。"""

    async def caller(delegation: RemoteDelegation, member_ctx: str, cancel_signal=None):
        await gate.wait()
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    return caller


async def _settle(runner, n: int = 2) -> dict:
    return await runner.run_batch(_members(n), parent_task_id="T", agent_id="a")


async def test_budget_queue_full_overloads_the_member() -> None:
    """并发 1、队列 0：第二成员在 acquire 时即判「队列已满」过载，不占在途。"""
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=0, queue_timeout_s=30.0)
    gate = asyncio.Event()
    runner = RemoteBatchExecutor(
        _blocking_caller(gate), remote_budget=budget, budget_owner="a"
    )
    task = asyncio.ensure_future(runner.run_batch(_members(2), parent_task_id="T", agent_id="a"))
    await asyncio.sleep(0.05)   # c0 拿到唯一许可并挡住；c1 见队列已满
    assert budget.in_flight == 1, "恰有一个成员在运行"
    gate.set()
    results = await task
    outcomes = list(results.values())
    completed = [item for item in outcomes if item.outcome == OUTCOME_COMPLETED]
    failed = [item for item in outcomes if item.outcome == OUTCOME_FAILED]
    assert len(completed) == 1
    assert len(failed) == 1
    assert failed[0].error_code == CATEGORY_OVERLOADED
    assert "Remote invocation queue is full" in failed[0].content
    assert budget.in_flight == 0, "运行成员落定后许可恰释放一次"


async def test_budget_queue_wait_times_out_in_its_instance() -> None:
    """并发 1、队列 1、短超时：排队成员到点判过载（排队超时），由所属实例结算。"""
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=0.1)
    gate = asyncio.Event()
    runner = RemoteBatchExecutor(
        _blocking_caller(gate), remote_budget=budget, budget_owner="a"
    )
    task = asyncio.ensure_future(runner.run_batch(_members(2), parent_task_id="T", agent_id="a"))
    await asyncio.sleep(0.3)   # 排队成员在 0.1s 判超时；运行成员仍挡着
    gate.set()
    results = await task
    outcomes = list(results.values())
    failed = [item for item in outcomes if item.outcome == OUTCOME_FAILED]
    assert len(failed) == 1
    assert failed[0].error_code == CATEGORY_OVERLOADED
    assert "Remote invocation queue wait timed out" in failed[0].content
    assert budget.in_flight == 0


async def test_budget_owner_cancel_only_settles_that_instances_queued_item() -> None:
    """实例停止只撤本属主排队项：排队成员判取消，运行中的成员照常落定。"""
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=30.0)
    gate = asyncio.Event()
    runner = RemoteBatchExecutor(
        _blocking_caller(gate), remote_budget=budget, budget_owner="a"
    )
    task = asyncio.ensure_future(runner.run_batch(_members(2), parent_task_id="T", agent_id="a"))
    await asyncio.sleep(0.05)   # c0 运行（持许可），c1 排队
    budget.cancel_owner("a")   # 实例 a 停止：撤排队项 c1，不动运行中的 c0
    gate.set()
    results = await task
    outcomes = list(results.values())
    canceled = [item for item in outcomes if item.outcome == OUTCOME_CANCELED]
    completed = [item for item in outcomes if item.outcome == OUTCOME_COMPLETED]
    assert len(canceled) == 1
    assert canceled[0].error_code == CATEGORY_CANCELED
    assert canceled[0].content == "Hosted agent is stopping"
    assert len(completed) == 1, "运行中的成员不受撤排队影响"
    assert budget.in_flight == 0


async def test_budget_admission_reads_the_shared_count_not_a_local_one() -> None:
    """传了共享预算时，准入读的是**全进程**计数（§4.7.2），本实例本地计数不参与判定。

    如何让两个数分叉：预算并发 1、队列 0，另一属主先占住唯一许可。本执行器再交一个成员
    ——按共享计数已满，该成员在 `acquire` 时即判「队列已满」过载，不发起；若按本执行器
    私有计数（0）判，它会当场上岗、挡住直到门开，拿不到「过载」这个结局。

    这条只看可观测效果（成员结局、预算的公开在途数），不读执行器私有字段。
    """
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=0, queue_timeout_s=30.0)
    await budget.acquire("other")   # 另一属主占住唯一许可
    assert budget.in_flight == 1
    gate = asyncio.Event()
    runner = RemoteBatchExecutor(
        _blocking_caller(gate), remote_budget=budget, budget_owner="a"
    )
    # 超时只为让「被受理了」这种走法快速转红，不是被测行为的时长。
    results = await asyncio.wait_for(
        runner.run_batch(_members(1), parent_task_id="T", agent_id="a"), timeout=10.0
    )
    (only,) = results.values()
    assert only.outcome == OUTCOME_FAILED, only
    assert only.error_code == CATEGORY_OVERLOADED, only
    assert "Remote invocation queue is full" in only.content, only
    # 过载成员不占在途：共享计数仍是另一属主那一个。
    assert budget.in_flight == 1, "过载成员不该占在途"
    budget.release()
    assert budget.in_flight == 0
    gate.set()
