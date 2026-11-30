# coding: utf-8
"""托管检视修复判据 B：轨迹、生命周期与共享远端预算（Feat-Func-037b；检视簇 C11–C16、C31、C32）。

## 判什么

每条用例钉一处检视修复，去掉修复即转红。期望值来源：详设 `Feat-Func-037b` §4.3.1（装配期回滚
逆序、原异常原样传出）、§4.4.7（根跨度按路径选实例）、§4.6.1／§4.6.3（关停序列、逐步隔离）、
§4.6.4 表（批一关停钩子关一次、轨迹链路随实例清理停止）、§4.7.2（共享预算状态表）、§4.9
（管理端点 agentId 选实例、出站钩子 N 实例 N 个）；上游 Java 的对外形态取自各修复提交说明
（`HostedLifecycleCoordinator.runShutdownHooks` 逆序、`HostedRuntimeAssembler.cleanup` 隔离、
`RemoteInvocationDispatcher` 的 `stoppedOwners`／`prepareStart`／`nextDispatch`／`removeBatch`）。

## 替身边界

产品件全用真的：`create_hosted_a2a_app`、`create_a2a_app`、真 ASGI 传输、真 `TrajectoryAssembly`、
真 `TrajectoryLink`（写出件、存储、传播索引）、真 `SharedRemoteBudget`、真 `RemoteBatchExecutor`。
只替换不可控外部：OTLP 导出（换成 OpenTelemetry SDK 的内存导出器，经补丁让批一装配函数返回
以它为底的真 `TrajectoryAssembly`）、远端智能体（`httpx.MockTransport`）、远端成员调用。
两处故障注入写在用例里并注明：装配第 2 个实例时抛错（沿既有 T34 判据的手法）、实例取消登记的
排水步骤抛错。
"""

from __future__ import annotations

import asyncio
import time
from typing import Any

import pytest

pytest.importorskip("a2a")
pytest.importorskip("opentelemetry.sdk")


from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.application.hosted_budget import (  # noqa: E402
    RemoteBudgetOwnerCancelled,
    RemoteBudgetQueueFull,
    RemoteBudgetQueueWaitTimedOut,
    SharedRemoteBudget,
)
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)

# ═══════════════════════ fa593cdb7：共享远端预算（§4.7.2） ═══════════════════════


async def test_c31_stopped_owner_acquire_settles_as_cancelled() -> None:
    """C31：cancel_owner 之后同属主再获取，即便许可空闲也立即按取消结算；别的属主不受影响（照上游 stoppedOwners）。"""
    budget = SharedRemoteBudget(max_concurrency=2, max_queue_size=2, queue_timeout_s=30.0)
    budget.cancel_owner("a")
    with pytest.raises(RemoteBudgetOwnerCancelled):
        await budget.acquire("a")
    assert budget.in_flight == 0, "被拒的获取不得占在途"
    await budget.acquire("b")
    assert budget.in_flight == 1
    budget.release()
    assert budget.in_flight == 0


async def test_c31_cancel_owner_returns_queue_capacity_synchronously() -> None:
    """C31：cancel_owner 同步归还该属主的排队容量——不让出事件循环读在途数即已回落，随后另一属主能入队。"""
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=30.0)
    await budget.acquire("x")
    queued_a = asyncio.ensure_future(budget.acquire("a"))
    await asyncio.sleep(0)
    assert budget.in_flight == 2, "前提：x 运行、a 排队，队列已满"

    budget.cancel_owner("a")
    # 不让出事件循环就读在途数（执行器准入读的就是这一公开读数）：此刻 a 的等待协程还没机会自己摘队，
    # 读数回落只能来自撤销本身。
    assert budget.in_flight == 1, "撤销属主之后排队容量没有同步归还"

    with pytest.raises(RemoteBudgetOwnerCancelled):
        await queued_a
    queued_b = asyncio.ensure_future(budget.acquire("b"))
    await asyncio.sleep(0)
    assert not queued_b.done(), "另一属主应当入队等待，而不是被判队列已满"
    budget.release()  # x 结束：许可移交给 b
    await asyncio.wait_for(queued_b, timeout=1)
    budget.release()  # b 结束
    assert budget.in_flight == 0


async def test_c31_expired_queue_item_not_started_on_handoff() -> None:
    """C31：移交许可时已超过排队期限的成员不发起，按排队超时结算、许可不泄漏（照上游 nextDispatch）。"""
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=0.02)
    await budget.acquire("x")
    queued = asyncio.ensure_future(budget.acquire("a"))
    await asyncio.sleep(0)
    assert budget.in_flight == 2, "前提：a 已入队"
    time.sleep(0.08)  # 阻塞事件循环：排队期限已过，而超时回调还没机会跑
    budget.release()
    with pytest.raises(RemoteBudgetQueueWaitTimedOut):
        await queued
    assert budget.in_flight == 0, "超期成员拿走了许可"


async def test_c31_owner_stopped_after_handoff_does_not_start() -> None:
    """C31：许可已移交、成员恢复前属主被撤销 → 不发起、按取消结算并归还许可（照上游 prepareStart 复查）。"""
    budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=30.0)
    await budget.acquire("x")
    queued = asyncio.ensure_future(budget.acquire("a"))
    await asyncio.sleep(0)
    budget.release()  # 移交给 a，a 尚未恢复
    budget.cancel_owner("a")
    with pytest.raises(RemoteBudgetOwnerCancelled):
        await queued
    assert budget.in_flight == 0, "移交到手的许可没有归还"


async def test_c32_failed_batch_withdraws_queued_members_from_shared_budget() -> None:
    """C32：批次因成员抛错退出时，仍在排队的成员被撤销、共享预算在途数回落到运行中成员数（照上游 failBatch／removeBatch）。"""
    budget = SharedRemoteBudget(max_concurrency=2, max_queue_size=3, queue_timeout_s=30.0)
    gate = asyncio.Event()
    started: list[str] = []
    running: set[str] = set()

    async def caller(delegation: RemoteDelegation, member_ctx: str, cancel_signal: Any = None) -> MemberOutcome:
        started.append(delegation.tool_call_id)
        running.add(delegation.tool_call_id)
        try:
            await gate.wait()
        finally:
            running.discard(delegation.tool_call_id)
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok")

    outputs = {"n": 0}

    def on_member_output(delegation: Any, chunk: Any) -> None:
        outputs["n"] += 1
        if outputs["n"] == 1:
            raise RuntimeError("member output callback failed")

    runner = RemoteBatchExecutor(caller, remote_budget=budget, budget_owner="a")
    members = [RemoteDelegation(tool_call_id=f"c{i}", agent_id="remote", node_id=f"n{i}") for i in range(6)]
    with pytest.raises(RuntimeError, match="member output callback failed"):
        await runner.run_batch(members, parent_task_id="T", agent_id="a", on_member_output=on_member_output)

    assert running, "前提：仍有成员在运行（挡在闸上）"
    assert budget.in_flight == len(running), (budget.in_flight, sorted(running))
    other = asyncio.ensure_future(budget.acquire("other"))
    await asyncio.sleep(0.01)
    assert not (other.done() and isinstance(other.exception(), RemoteBudgetQueueFull)), "另一属主被误判队列已满"
    other.cancel()
    await asyncio.gather(other, return_exceptions=True)

    started_before_gate = list(started)
    gate.set()
    for _ in range(100):
        if budget.in_flight == 0:
            break
        await asyncio.sleep(0.01)
    assert budget.in_flight == 0, "运行中成员落定后许可应恰好释放"
    assert started == started_before_gate, f"被撤销的排队成员在闸打开后仍发起了：{started}"
