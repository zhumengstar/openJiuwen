# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access

"""影子任务快照的并发读改写：同批成员不得互相覆盖。

## 它锁的是什么

`RemoteBatchExecutor` 对影子任务快照做的是「读 → 就地改 → 写」，
而读与写之间有 `await`（真实 Redis 往返必然让出事件循环）。
同批成员经 `asyncio.gather` 并发登记远端任务标识时，多个协程读到同一份旧快照、
各自追加自己那条、依次写回——**后写的整份覆盖先写的**。

独立审计实测：并发登记三个成员，落盘只剩一个，`register_member` 与 `save`
全部成功返回、**零错误信号**；被抹掉那两个成员的远端回调此后永远认领不到，
一直等到超时，父智能体拿不到它们的结果。

上游对应处不做持久化读改写：`RemoteInvocationCoordinatorState.java:121`
`synchronized void captureRemoteTaskId` 只改内存里的批次对象，
快照由 `RemoteInvocationBatchCoordinator.java:440` 在批次里程碑处整份重生成、单点写入。
我方拆成了每成员一次持久化读改写，故须自行补齐互斥。

## 为什么替身要让出事件循环

**不让出就测不到这个缺陷**：`asyncio` 单线程协作式调度下，
没有 await 点的读改写天然原子。真实存储必然有 await 点，替身必须复现这一点，
否则判据在这个缺陷面前永远是绿的。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.tests.doubles import YieldingTaskStore


class _Task:
    def __init__(self, **kw) -> None:
        self.id = kw.get("id") or kw.get("task_id")
        self.metadata = kw.get("metadata") or {}
        for key, value in kw.items():
            setattr(self, key, value)


def _members(executor: RemoteBatchExecutor, store: YieldingTaskStore) -> list:
    task = next(iter(store.tasks.values()))
    return (executor._snapshot_of(task) or {}).get("members") or []


@pytest.mark.anyio
async def test_concurrent_member_registration_keeps_every_member() -> None:
    """并发登记同批三个成员，三条全部落盘。

    这条判据能失败：去掉 `register_member` 的快照锁即转红——
    实测落盘只剩最后写入的那一条。
    """
    store = YieldingTaskStore()
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)
    await asyncio.gather(*[
        executor.register_member(
            parent_task_id="parent-1", agent_id="agent-A",
            tool_call_id=f"call-{i}", remote_task_id=f"remote-{i}",
        )
        for i in range(3)
    ])
    got = sorted(m.get("toolCallId") for m in _members(executor, store))
    assert got == ["call-0", "call-1", "call-2"], (
        f"同批成员互相覆盖，落盘只剩 {got}——被抹掉的成员回调永远认领不到，"
        "而登记与保存都成功返回，全程零错误信号"
    )


@pytest.mark.anyio
async def test_registration_and_batch_id_save_do_not_clobber_each_other() -> None:
    """登记成员与写批次标识争同一份快照，两者的写入都要留下。

    它们是两个不同的方法，读改写的却是同一份快照——**只给其中一个加锁不够**。

    这条判据能失败：去掉 `_save_batch_id` 的快照锁即转红。
    """
    store = YieldingTaskStore()
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)
    await asyncio.gather(
        executor.register_member(
            parent_task_id="parent-1", agent_id="agent-A",
            tool_call_id="call-0", remote_task_id="remote-0",
        ),
        executor._save_batch_id("parent-1", "agent-A", "batch-9"),
    )
    task = next(iter(store.tasks.values()))
    snapshot = executor._snapshot_of(task) or {}
    assert [m.get("toolCallId") for m in (snapshot.get("members") or [])] == ["call-0"], (
        "写批次标识时把成员登记覆盖掉了"
    )
    assert snapshot.get("batchId") == "batch-9", "登记成员时把批次标识覆盖掉了"


class _StaleFirstReadStore(YieldingTaskStore):
    """指定影子的第一次读：先取值、再停在闸门前，放行后交回**取值那一刻**的内容（读改写窗口被拉长）。"""

    def __init__(self, gated_id: str) -> None:
        super().__init__()
        self.gated_id = gated_id
        self.first_read_taken = asyncio.Event()
        self.gate = asyncio.Event()

    async def get(self, task_id, context):  # noqa: ANN001
        if task_id == self.gated_id and not self.first_read_taken.is_set():
            value = self.tasks.get(task_id)
            self.first_read_taken.set()
            await self.gate.wait()
            return value
        return await super().get(task_id, context)


@pytest.mark.anyio
async def test_a_held_lock_is_not_replaced_while_many_other_shadows_come_and_go() -> None:
    """同一影子的读改写正在进行时，进程里又有 300 个别的影子被读写：第二条读改写仍要等第一条（待修清单 N70）。

    期望来源：上游 `RemoteInvocationCoordinatorState` 以 `synchronized` 互斥，同一时刻只有一条读改写，
    与进程里有多少个别的批次无关。两个成员都登记成功时，快照里两条都在（与本文件首条判据同一个期望）。

    怎样会失败：锁表按容量逐出最旧的一把、不看它是否正被占用（修前容量 256）——第一条读改写持有的锁被逐出，
    第二条取到新建的锁同时进入，两条各自从空快照写回，先登记的成员被抹掉。
    """
    store = _StaleFirstReadStore(gated_id="shadow:agent-A:parent-hot")
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)
    first = asyncio.ensure_future(executor.register_member(
        parent_task_id="parent-hot", agent_id="agent-A", tool_call_id="call-1", remote_task_id="remote-1",
    ))
    await store.first_read_taken.wait()
    for index in range(300):
        await executor.register_member(
            parent_task_id=f"parent-{index}", agent_id="agent-A",
            tool_call_id="call-x", remote_task_id=f"remote-x-{index}",
        )
    second = asyncio.ensure_future(executor.register_member(
        parent_task_id="parent-hot", agent_id="agent-A", tool_call_id="call-2", remote_task_id="remote-2",
    ))
    for _ in range(5):
        await asyncio.sleep(0)
    store.gate.set()
    await asyncio.gather(first, second)

    hot = store.tasks["shadow:agent-A:parent-hot"]
    got = sorted(m.get("toolCallId") for m in (executor._snapshot_of(hot) or {}).get("members") or [])
    assert got == ["call-1", "call-2"], f"同一影子的两条读改写同时进入，落盘只剩 {got}"


@pytest.mark.anyio
async def test_locks_nobody_uses_do_not_accumulate() -> None:
    """300 个影子各读写一次之后，锁表里不留它们的锁——表不随影子任务数只进不出（待修清单 N70 的另一半）。

    怎样会失败：锁表换成普通字典、又不逐出——每个影子任务在进程里留一把常驻的锁。
    """
    store = YieldingTaskStore()
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)
    for index in range(300):
        await executor.register_member(
            parent_task_id=f"parent-{index}", agent_id="agent-A",
            tool_call_id="call-x", remote_task_id=f"remote-x-{index}",
        )

    assert len(executor._snapshot_locks) == 0, f"没人用的锁留在表里 {len(executor._snapshot_locks)} 把"
