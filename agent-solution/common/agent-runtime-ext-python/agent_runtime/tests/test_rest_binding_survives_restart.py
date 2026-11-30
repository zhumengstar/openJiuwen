# coding: utf-8

"""REST 续接绑定跨进程重启仍能找回 Task 的判据（状态外置：真相源不在进程内）。

## 它锁的是什么

`RestTaskBinding` 是自定义 REST 入口判定「本次消息是不是续接」的唯一寻址入口。
修前它只查进程内字典 `self._task_ids`：**进程重启后该表为空**，于是一个正处于中断
等待中的会话，下一条消息被当作全新查询——而那个中断的 Task 仍以 `INPUT_REQUIRED`
留在存储里。`remember_interrupt` 取不到绑定时还会另建一个 Task，同一会话下挂上多个。

存量在这一点上是跨重启、跨副本的（`.legacy-oracle/applications/
a2a_service/orchestrator/state/task_state_manager.py:13` 的
`CONV_TASK_KEY = "session:{}:a2a_task_id"`，且 Redis 未命中时从数据库回源）。

上游用的是会话索引：`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/
java/com/openjiuwen/service/app/orchestrator/A2AEnabledServeOrchestrator.java:335` 的
`taskStore.list(ListTasksParams.builder().contextId(conversationId).build())`。

## 重启用「换一个新实例、共用同一个存储」表达

那正是重启后的形态：进程内表没了，存储还在。

## 每条判据怎样会失败

- 寻址退回只查进程内表 → 第一条红（新实例找不回锚点）
- 找回时不判可续接、见 Task 就用 → 第二条红（已终态的会被当成可续接）
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

from a2a.types.a2a_pb2 import (
    TASK_STATE_COMPLETED,
    ListTasksRequest,
    ListTasksResponse,
    Task,
)

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding
from agent_runtime.domain.result import QueryChunk


class _Store:
    """带会话索引的最小任务存储——`list(context_id=…)` 是本判据的关键面。"""

    def __init__(self) -> None:
        self.tasks: dict[str, Task] = {}

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        return self.tasks.get(task_id)

    async def save(self, task: Task, context: Any) -> None:
        self.tasks[task.id] = task

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        wanted = params.context_id
        return ListTasksResponse(
            tasks=[t for t in self.tasks.values() if not wanted or t.context_id == wanted]
        )


def test_a_fresh_instance_finds_the_task_through_the_store() -> None:
    """换一个新实例（= 进程重启）后仍能找回续接锚点。

    **这条判据能失败**：把寻址退回只查进程内表立刻转红。
    """
    store = _Store()
    ctx = system_call_context()

    before = RestTaskBinding(store, call_context=ctx)
    asyncio.run(
        before.remember_interrupt(
            "conv-1", QueryChunk.of_interrupt(content="请补充", interaction_id="anchor-1")
        )
    )
    assert asyncio.run(before.recovery_point("conv-1")) == "anchor-1", "前提被破坏"

    # **重启**：新实例、空的进程内表、同一个存储
    after = RestTaskBinding(store, call_context=ctx)
    assert asyncio.run(after.recovery_point("conv-1")) == "anchor-1", (
        "进程重启后找不回续接锚点——那个中断的 Task 还在存储里，"
        "而下一条消息会被当成全新查询"
    )


def test_a_finished_task_is_never_reopened_by_a_new_interrupt() -> None:
    """同一会话下留着已完成的 Task 时，新的中断**另建 Task**，不改写那个已完成的。

    ## 为什么这条走 `remember_interrupt` 而不是 `recovery_point`

    `recovery_point` 自己也判了一次 `can_continue`（**二道防线**），
    从那条路进去，寻址里的状态判定删掉也不会红——判据会锚在错的地方。
    实测过：变异「找回时不判可续接」经 `recovery_point` 验证时不转红。

    而 `remember_interrupt` 与 `cancel` **只有寻址里那一道**：
    取到一个已终态的 Task 就会把它改写成等待输入（或取消），
    **一个已经完成的任务被复活**，且对外可见。

    **这条判据能失败**：寻址时不判可续接立刻转红。
    """
    store = _Store()
    ctx = system_call_context()

    done = Task()
    done.id = "t-done"
    done.context_id = "conv-2"
    done.status.state = TASK_STATE_COMPLETED
    asyncio.run(store.save(done, ctx))

    fresh = RestTaskBinding(store, call_context=ctx)
    asyncio.run(
        fresh.remember_interrupt(
            "conv-2", QueryChunk.of_interrupt(content="请补充", interaction_id="anchor-2")
        )
    )

    assert store.tasks["t-done"].status.state == TASK_STATE_COMPLETED, (
        "已完成的 Task 被新中断改写了状态——一个完成的任务被复活"
    )
    assert len(store.tasks) == 2, (
        f"新中断没有另建 Task，存储里仍只有 {len(store.tasks)} 个"
    )


def test_a_store_without_listing_still_works_in_process() -> None:
    """存储不支持列举时回落到进程内表，不抛。

    那是替身或未注入列举能力的装配，行为与修前相同——**降级要静默可用，不是报错**。
    """

    class _NoList:
        def __init__(self) -> None:
            self.tasks: dict[str, Task] = {}

        async def get(self, task_id: str, context: Any) -> Optional[Task]:
            return self.tasks.get(task_id)

        async def save(self, task: Task, context: Any) -> None:
            self.tasks[task.id] = task

    store = _NoList()
    binding = RestTaskBinding(store, call_context=system_call_context())
    asyncio.run(
        binding.remember_interrupt(
            "conv-3", QueryChunk.of_interrupt(content="请补充", interaction_id="anchor-3")
        )
    )
    assert asyncio.run(binding.recovery_point("conv-3")) == "anchor-3"
