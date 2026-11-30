# coding: utf-8

"""批次上下文用完即复位的判据（状态外置：不留跨调用的隐式状态）。

## 它锁的是什么

`adapters/outbound/remote/batch_context.py` 的上下文变量（此前定义在 `batch_runner.py`）——其 `set()` 修前不保存 token、
不复位。上下文变量的值随执行流走，`set` 之后它就一直在**调用方**的上下文里，
直到那个执行流结束。

## 报告给的两个后果，实测只有一个成立

外部测试报告（`delivery@594df17` 问题矩阵 H-2）列了两条后果，实测读数：

| 报告的说法 | 实测 |
|---|---|
| 嵌套批次时内层 `set` **永久覆盖**外层 | **不成立**——成员经 `asyncio.gather` 跑，Task 复制上下文，内层 set 只改自己那份 |
| 同一执行流后续读到陈旧批次上下文 | **成立**，但只在**直接 await** 时；经 `ensure_future` 驱动则不残留 |

当前编排层 `application/serve.py` 正是经 `asyncio.ensure_future` 驱动批次，
**恰好绕开了残留形态**。但那是装配方式的副产物，不是这里的保证——
装配一改，残留立刻回来，而没有任何东西会告诉你。本判据锁的就是那个保证。

## 判据必须直接 await，不能经 ensure_future

**这是本判据唯一的设计要点**：经 `ensure_future` 驱动时，删掉复位读数一样，
判据成了假锚点。直接 await 才测得到复位这个动作本身。

## 每条判据怎样会失败

- 去掉 `finally` 里的复位 → 第一条红（读到残留的批次上下文）
- 复位改成置空而非 `reset(token)` → 第二条红（嵌套时外层丢上下文）
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_context import _BATCH_CONTEXT
from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)


async def _caller(delegation: RemoteDelegation, member_ctx: str, cancel_signal=None):  # noqa: ANN202
    return MemberOutcome(
        tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
    )


def _runner() -> RemoteBatchExecutor:
    return RemoteBatchExecutor(_caller, concurrency=2, queue_limit=0)


def _members(count: int = 2) -> list[RemoteDelegation]:
    return [
        RemoteDelegation(tool_call_id=f"c{i}", agent_id="remote", node_id=f"n{i}")
        for i in range(count)
    ]


def test_the_batch_context_does_not_leak_into_the_caller() -> None:
    """直接 await 一次批次之后，调用方的上下文回到调用前的样子。

    **直接 await，不经 `ensure_future`**——后者会让 Task 复制上下文，
    删掉复位读数也一样，判据就成了假锚点。

    **这条判据能失败**：去掉 `finally` 里的复位立刻转红。
    """
    seen: dict = {}

    async def _drive() -> None:
        seen["before"] = _BATCH_CONTEXT.get()
        await _runner().run_batch(
            _members(), parent_task_id="T1", agent_id="A1", parent_context_id="ctx-1"
        )
        # **快照必须在协程内取**：`asyncio.run` 返回后再读，读到的是它收尾的结果，
        # 不是「某处复位了它」。
        seen["after"] = _BATCH_CONTEXT.get()

    asyncio.run(_drive())

    assert seen["before"] is None, "判据前提被破坏：调用前上下文就非空"
    assert seen["after"] is None, (
        f"批次结束后调用方上下文仍留着 {seen['after']}——"
        f"后续任何读取都会把成员登记进一个已经结束的批次"
    )


def test_constructing_an_executor_does_not_touch_the_running_context() -> None:
    """**只构造**一个批次执行器，不改变当前执行流的批次上下文。

    这一条是查 H-2 时实测出来的、比报告所述更实的形态：构造器里那行
    `self._batch_context: dict[str, str] = {}` 看起来是初始化实例字段，
    而 `_batch_context` 是同名 property——那行实际调 setter，
    **把当前执行流的上下文清成空字典**。

    后果比「残留」严重：外层批次执行中构造一个新执行器，外层的父任务标识当场丢失，
    此后该流上的成员登记全部静默不发生（`on_member_remote_id` 读到空
    `parent_task_id` 即 return）。**没有任何日志**。

    **这条判据能失败**：把构造期那行赋值加回来立刻转红。
    """
    seen: dict = {}

    async def _drive() -> None:
        _BATCH_CONTEXT.set({"parent_task_id": "OUTER", "agent_id": "A0"})
        _runner()  # 只构造，不跑任何批次
        seen["after"] = _BATCH_CONTEXT.get()

    asyncio.run(_drive())

    assert seen["after"], "构造一个执行器就把当前批次上下文清空了"
    assert seen["after"].get("parent_task_id") == "OUTER", (
        f"构造动作改写了当前执行流的批次上下文，读到 {seen['after']}——"
        f"此后该流上的成员登记会全部静默不发生"
    )


def test_a_nested_batch_restores_the_outer_context_not_clears_it() -> None:
    """内层批次结束后，外层的上下文**回到外层那一份**，不是被清空。

    复位若写成 `set(None)` 而非 `reset(token)`，嵌套时外层会丢掉自己的上下文——
    那是另一种错，且比残留更难查（登记会静默不发生）。

    **这条判据能失败**：把复位改成置空立刻转红。
    """
    seen: dict = {}

    async def _drive() -> None:
        outer = {"parent_task_id": "OUTER", "agent_id": "A0"}
        _BATCH_CONTEXT.set(outer)
        await _runner().run_batch(
            _members(), parent_task_id="T2", agent_id="A2", parent_context_id="ctx-2"
        )
        seen["after"] = _BATCH_CONTEXT.get()

    asyncio.run(_drive())

    assert seen["after"] is not None, "内层批次把外层上下文清空了——外层的成员登记会静默不发生"
    assert seen["after"]["parent_task_id"] == "OUTER", (
        f"外层上下文没被恢复，读到 {seen['after']}"
    )
