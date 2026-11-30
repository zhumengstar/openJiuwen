# coding: utf-8

"""进程级远端委派预算的判据（Feat-Func-037b §4.7.2 状态表；T90 单元侧）。

## 判什么

1. 有空许可立即获取，无空许可入队（先进先出移交）；
2. 队列已满 → `RemoteBudgetQueueFull`，文案即上游的 `Remote invocation queue is full`；
3. 入队后超时 → `RemoteBudgetQueueWaitTimedOut`，文案 `Remote invocation queue
   wait timed out`，排队项从在途计数摘除；
4. `cancel_owner` 只结算该属主的排队项（`RemoteBudgetOwnerCancelled`，文案
   `Hosted agent is stopping`），运行中项不撤销；重复调用幂等；
5. 在途计数 = 运行中 + 排队中；移交不移数；
6. 等待任务在排队中被撤销时排队项摘除、在途计数回正（不泄许可）；
7. 构造校验：并发 ≤0、队列负数、超时非正即拒收（与执行器现行规则同档）。

## 期望值来源

上游 `openJiuwen/agent-runtime-java` `RemoteInvocationDispatcher`（「Process-wide
remote invocation permits and FIFO queue」）的 `submit`／`expireQueued`／`cancel`
三级判定与两条过载文案；实例停止的取消文案为托管新增（§4.7.2 状态表末行）。
"""

from __future__ import annotations

import asyncio
import contextlib
import time

import pytest

from agent_runtime.application.hosted_budget import (
    OWNER_STOPPING_MESSAGE,
    RemoteBudgetOwnerCancelled,
    RemoteBudgetQueueFull,
    RemoteBudgetQueueWaitTimedOut,
    SharedRemoteBudget,
)
from agent_runtime.domain.remote.delegation import (
    OVERLOADED_QUEUE_FULL_MESSAGE,
    OVERLOADED_QUEUE_TIMEOUT_MESSAGE,
)


def test_fast_path_grants_without_waiting() -> None:
    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=2, max_queue_size=1, queue_timeout_s=5.0)
        await budget.acquire("a")
        await budget.acquire("b")
        assert budget.in_flight == 2
        # 第三个没有空许可：入队，拿不到 release 前不返回。
        waiting = asyncio.ensure_future(budget.acquire("c"))
        await asyncio.sleep(0)
        assert not waiting.done()
        budget.release()
        await waiting
        assert budget.in_flight == 2  # 移交：a/b/c 中持许可的仍是两个在跑
        budget.release()
        budget.release()
        assert budget.in_flight == 0

    asyncio.run(scenario())


def test_queue_is_first_in_first_out() -> None:
    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=4, queue_timeout_s=5.0)
        await budget.acquire("runner")
        order: list[str] = []
        waiters = [
            asyncio.ensure_future(_acquire_then(budget, name, order))
            for name in ("first", "second", "third")
        ]
        await asyncio.sleep(0)
        assert not any(w.done() for w in waiters)
        assert budget.in_flight == 4  # 1 运行 + 3 排队
        budget.release()  # 移交给 first
        await waiters[0]
        assert order == ["first"]
        budget.release()
        await waiters[1]
        assert order == ["first", "second"]

    asyncio.run(scenario())


async def _acquire_then(budget: SharedRemoteBudget, name: str, order: list[str]) -> None:
    await budget.acquire(name)
    order.append(name)
    # 持有不释放：由测试体按序 release，观察移交次序。


def test_queue_full_settles_with_queue_full() -> None:
    """T90 状态表第 4 行：队列满的实例判过载，不静默排队。"""

    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=2, queue_timeout_s=5.0)
        await budget.acquire("a")
        waiting_b = asyncio.ensure_future(budget.acquire("b"))
        waiting_c = asyncio.ensure_future(budget.acquire("c"))
        await asyncio.sleep(0)
        with pytest.raises(RemoteBudgetQueueFull) as exc:
            await budget.acquire("d")
        assert str(exc.value) == OVERLOADED_QUEUE_FULL_MESSAGE
        budget.release()
        await waiting_b
        budget.release()
        await waiting_c
        budget.release()
        assert budget.in_flight == 0

    asyncio.run(scenario())


def test_queue_wait_timeout_removes_from_queue() -> None:
    """T90 状态表第 5 行：入队超时按过载结算，且从队列摘出（上游 expireQueued）。"""

    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=4, queue_timeout_s=0.05)
        await budget.acquire("runner")
        waiting = asyncio.ensure_future(budget.acquire("queued"))
        await asyncio.sleep(0)
        assert budget.in_flight == 2
        with pytest.raises(RemoteBudgetQueueWaitTimedOut) as exc:
            await waiting
        assert str(exc.value) == OVERLOADED_QUEUE_TIMEOUT_MESSAGE
        assert budget.in_flight == 1  # 超时项已摘出，在途只剩运行项
        budget.release()
        assert budget.in_flight == 0

    asyncio.run(scenario())


def test_cancel_owner_settles_queued_not_running() -> None:
    """T90 状态表第 6 行：实例停止撤销属主排队项，运行中项不撤销。"""

    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=4, queue_timeout_s=5.0)
        running = await budget.acquire("agent-a")
        assert running is None
        waiting = asyncio.ensure_future(budget.acquire("agent-b"))
        await asyncio.sleep(0)
        budget.cancel_owner("agent-b")
        with pytest.raises(RemoteBudgetOwnerCancelled) as exc:
            await waiting
        assert str(exc.value) == OWNER_STOPPING_MESSAGE
        # 运行项不受撤销影响：照常释放、许可可被后续属主接走。
        budget.release()
        await budget.acquire("agent-c")
        budget.release()
        assert budget.in_flight == 0
        # 重复撤销幂等。
        budget.cancel_owner("agent-b")
        budget.cancel_owner("nobody")

    asyncio.run(scenario())


def test_cancelled_wait_returns_accounting_consistent() -> None:
    """边缘：等待任务在许可移交前被撤销——摘除排队项，不泄许可、计数回正。"""

    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=2, queue_timeout_s=5.0)
        await budget.acquire("runner")
        waiting = asyncio.ensure_future(budget.acquire("victim"))
        await asyncio.sleep(0)
        assert budget.in_flight == 2
        waiting.cancel()
        with pytest.raises(asyncio.CancelledError):
            await waiting
        await asyncio.sleep(0)
        assert budget.in_flight == 1  # 撤销项已摘除，在途只剩运行项
        # 归还的运行许可可被下一个属主接走（没有泄掉）。
        budget.release()
        next_up = asyncio.ensure_future(budget.acquire("next"))
        await asyncio.sleep(0)
        assert next_up.done()  # 空许可：立即取得
        budget.release()
        assert budget.in_flight == 0

    asyncio.run(scenario())


def test_in_flight_counts_running_plus_queued() -> None:
    async def scenario() -> None:
        budget = SharedRemoteBudget(max_concurrency=2, max_queue_size=2, queue_timeout_s=5.0)
        await budget.acquire("a")
        await budget.acquire("b")
        waiting = asyncio.ensure_future(budget.acquire("c"))
        await asyncio.sleep(0)
        assert budget.in_flight == 3
        waiting.cancel()

    asyncio.run(scenario())


@pytest.mark.parametrize(
    ("concurrency", "queue", "timeout", "expect"),
    [
        (0, 256, 30.0, "并发预算"),
        (-1, 256, 30.0, "并发预算"),
        (16, -1, 30.0, "队列上限"),
        (16, 256, 0.0, "排队等待超时"),
    ],
)
def test_constructor_rejects_invalid_parameters(
    concurrency: int, queue: int, timeout: float, expect: str
) -> None:
    """构造校验与执行器现行规则同档（≤0／负数／非正即拒收，装配期失败）。"""
    with pytest.raises(ValueError, match=expect):
        SharedRemoteBudget(
            max_concurrency=concurrency, max_queue_size=queue, queue_timeout_s=timeout
        )


def test_budget_exposes_configuration_readback() -> None:
    budget = SharedRemoteBudget(max_concurrency=16, max_queue_size=256, queue_timeout_s=30.0)
    assert budget.max_concurrency == 16
    assert budget.max_queue_size == 256
    assert budget.queue_timeout_s == 30.0


def test_a_waiter_cancelled_after_its_slot_expired_does_not_release_a_permit_it_never_got() -> None:
    """排队项已被判超期（许可没交出、持有数已减）后等待任务被撤销，不得再归还一次。

    清单核查 B-01、B-04：取消分支此前把「结果不是撤销」都当成拿到了许可，超期结果也归还一次，
    持有数到 -1，容量 1 时两个新调用同时取得许可。期望值来源：上游 `RemoteInvocationDispatcher`
    只在运行集合移除成功时才归还，超期项只作失败结算；本模块 `release` 的文档「每持有一个许可恰好调用一次」。
    """
    async def scenario() -> tuple[int, bool, bool]:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=0.01)
        await budget.acquire("a")                    # 占满唯一的许可
        waiter = asyncio.ensure_future(budget.acquire("a"))
        await asyncio.sleep(0)                       # 等待者入队
        time.sleep(0.02)                             # 阻塞事件循环：排队期限已过、超时回调尚未执行
        budget.release()                             # 归还：队首已超期 → 判超期、不移交，持有数归零
        waiter.cancel()                              # 等待任务随即被撤销
        with contextlib.suppress(asyncio.CancelledError, RemoteBudgetQueueWaitTimedOut):
            await waiter
        in_flight = budget.in_flight
        first = asyncio.ensure_future(budget.acquire("a"))
        second = asyncio.ensure_future(budget.acquire("a"))
        await asyncio.sleep(0)
        both = (first.done(), second.done())
        for t in (first, second):
            t.cancel()
        await asyncio.gather(first, second, return_exceptions=True)
        return in_flight, both[0], both[1]

    in_flight, first_done, second_done = asyncio.run(scenario())
    assert in_flight == 0, f"超期后被撤销的等待者又归还了一次，在途数为 {in_flight}"
    assert first_done and not second_done, "容量 1 时两个新调用同时取得了许可"


def test_a_waiter_cancelled_right_after_the_handover_returns_the_permit() -> None:
    """许可已移交到排队项、等待任务还没接住就被撤销：许可要还回去，不漏一个。

    与上一条成对：上一条守「没交出的不还」，这一条守「交出了没接住的要还」。修上一条时这条路径
    没有任何判据守着（把归还整句判死，预算相关判据全绿）。期望值来源：`acquire` 文档「若许可恰好
    已移交到本项则先归还，不泄一个许可」。
    """
    async def scenario() -> tuple[int, bool]:
        budget = SharedRemoteBudget(max_concurrency=1, max_queue_size=1, queue_timeout_s=5.0)
        await budget.acquire("a")
        waiter = asyncio.ensure_future(budget.acquire("a"))
        await asyncio.sleep(0)                       # 等待者入队
        budget.release()                             # 移交给等待者（持有数不变）
        waiter.cancel()                              # 等待任务还没接住就被撤销
        with contextlib.suppress(asyncio.CancelledError):
            await waiter
        in_flight = budget.in_flight
        nxt = asyncio.ensure_future(budget.acquire("a"))
        await asyncio.sleep(0)
        got = nxt.done()
        nxt.cancel()
        await asyncio.gather(nxt, return_exceptions=True)
        return in_flight, got

    in_flight, got = asyncio.run(scenario())
    assert in_flight == 0, f"移交后被撤销的等待者没有还回许可，在途数为 {in_flight}"
    assert got, "许可漏了：下一个调用拿不到许可"
