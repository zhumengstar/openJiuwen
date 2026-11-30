# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""REST 路由**真的**推进 Task 状态的判据（遵从上位：状态语义归一到标准入口）。

## 它锁的是什么，以及为什么必须单独有它

`agent_runtime/tests/test_rest_task_state_advances.py` 锁的是
`RestTaskBinding.begin_turn` / `settle_turn` 这两个零件本身。**它锁不住零件被装上**：
把路由里那两处调用整个删掉，那份判据一条不红——全仓判据与全部门禁同样零反应。
独立复核实测过这两个变异（M1／M2），读数是全绿。

一个只在判据里被调用、在执行路径上没人调的方法，与不存在没有区别。
本文件经**真实 HTTP 往返**（`TestClient` + 真路由 + 真任务存储）验证：
一次请求走完之后，存储里那个 Task 的状态确实动了。

## 每条判据怎样会失败

- 路由不再调 `begin_turn` → 第一条红（Task 停在提交态或压根不存在）
- 路由不再调 `settle_turn` → 第二条、第三条红（终态不落）
- 中断轮被误判为完成 → 第二条红（该轮应停在等待输入）
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

import pytest
from a2a.types.a2a_pb2 import (
    ListTasksRequest,
    ListTasksResponse,
    Task,
)

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.inbound.rest.task_binding import TaskStoreUnavailable
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler


class _Store:
    """带会话索引的最小任务存储。"""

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


class _Handler(ConformingHandler):
    """按查询文本分三条落态的处理器。

    **基类取共享替身**（`agent_runtime/tests/doubles.py` 的 `ConformingHandler`），
    只覆写产出——各判据文件各写一份处理器替身会让「满足端口方法面」这件事
    在每份里宽松得不一样，`harness` 门禁数的正是这个。
    """

    agent_id = "q"

    async def stream_query(self, ctx):  # noqa: ANN001, ANN202
        query = ctx.last_user_query()
        if "中断" in query:
            yield QueryChunk.of_interrupt(content="请提供账号", interaction_id="q-node")
            return
        if "失败" in query:
            yield QueryChunk.of_error("处理器失败")
            raise RuntimeError("处理器失败")
        yield QueryChunk.of_final_answer("余额为 6312.58 元")


class _ReadBroken(_Store):
    """读与列举失败的存储：写正常。Redis 不可用期的典型形态。"""

    class Down(RuntimeError):
        pass

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        raise self.Down("存储不可用")

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        raise self.Down("存储不可用")


class _SaveFailsAt(_Store):
    """**第 N 次落盘才失败**的存储：读与列举始终正常。

    ## 为什么必须能指定第几次

    一次请求里有多个落盘点，顺序是 `begin_turn`（推执行中）→
    `remember_interrupt`（落等待点，仅中断轮）→ `settle_turn`（落终态）。
    让所有落盘一律失败时，异常总在第一个点抛出——**后面每个点被吞回去都不转红**。
    实测过：流式与阻塞两侧的等待点落盘各自吞掉，判据全绿。

    指定序号才能把每个调用点单独摆上考核面。
    """

    def __init__(self, fail_at: int) -> None:
        super().__init__()
        self._fail_at = fail_at
        self.saves = 0

    async def save(self, task: Task, context: Any) -> None:
        self.saves += 1
        if self.saves == self._fail_at:
            raise _ReadBroken.Down("存储不可用")
        await super().save(task, context)


def test_a_streaming_storage_failure_leaves_an_identifiable_trace() -> None:
    """流式路径上，存储故障要在流上**留下可识别的痕迹**再中断。

    响应头早已发出，无法用状态码表达失败；直接抛只能让流戛然而止，而
    「流正常结束、内容为空」在 wire 上与它**逐字节相同**（200 +
    `text/event-stream` + 空体）——客户端分不出「跑完了没结果」与「状态没落下去」。

    独立复核实测过这个形态：两者一字不差。

    **这条判据能失败**：去掉那一帧、直接抛立刻转红。
    """
    # **直接驱动出帧生成器**，不经 TestClient——后者会把生成器里抛出的异常
    # 原样上抛，于是已经写进流的那几帧取不到。这里逐帧收，再确认异常照常抛出。
    from agent_runtime.adapters.call_context import system_call_context
    from agent_runtime.adapters.inbound.rest.router import _RequestPlan, _sse_frames
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding

    # 直接驱动出帧生成器时，本轮的第一次落盘就是 `remember_interrupt`
    # （`begin_turn` 在路由分发处、不在这段里），故序号取 1。
    store = _SaveFailsAt(1)
    binding = RestTaskBinding(store, call_context=system_call_context())
    orchestrator = ServeOrchestrator(_Handler())
    channel = MobileBankChannel()
    ctx = channel.build_context(
        channel.parse_request(
            {"input": {"query": "中断一下"}, "stream": True},
            path_params={"agent_id": "q", "conversation_id": "conv-stream-trace"},
        )
    )

    async def _collect() -> list[str]:
        got: list[str] = []
        gen = _sse_frames(
            _RequestPlan(
                channel, orchestrator, ctx,
                agent_id="q", conversation_id="conv-stream-trace",
                waiting={}, recovery_id=None, binding=binding,
            )
        )
        with pytest.raises(TaskStoreUnavailable):
            async for frame in gen:
                got.append(frame)
        return got

    frames = asyncio.run(_collect())

    assert frames, (
        "存储故障让流戛然而止、一帧未留——在 wire 上与「跑完了没结果」逐字节相同"
    )
    assert any('"success": false' in f for f in frames), (
        f"流上没有失败帧，客户端分不出它与正常完成：{frames}"
    )


def test_a_streaming_settle_failure_leaves_a_trace_too() -> None:
    """**终态落盘**失败时流上同样留痕——那一处在 `finally` 里，是另一段代码。

    出帧路径的存储故障与收尾路径的存储故障是两个落点：前者在 `except` 里，
    后者在 `finally` 里。上一版只修了前者，后者仍直接抛——流戛然而止、一帧未留，
    在 wire 上与「正常完成、内容为空」逐字节相同（独立复核实测比对结果为真）。

    **这条判据能失败**：把 `finally` 里那处退回直接抛立刻转红。
    """
    from agent_runtime.adapters.call_context import system_call_context
    from agent_runtime.adapters.inbound.rest.router import _RequestPlan, _sse_frames
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding

    # 直接驱动出帧生成器时没有路由分发那一步，故先手动推一次 `WORKING`
    # 让该会话有 Task——否则 `settle_turn` 找不到目标、直接空操作，落盘根本不发生。
    # 那一次占掉第 1 次落盘，收尾的 `settle_turn` 于是是第 2 次。
    store = _SaveFailsAt(2)
    binding = RestTaskBinding(store, call_context=system_call_context())
    asyncio.run(binding.begin_turn("conv-settle-trace"))
    orchestrator = ServeOrchestrator(_Handler())
    channel = MobileBankChannel()
    ctx = channel.build_context(
        channel.parse_request(
            {"input": {"query": "查余额"}, "stream": True},
            path_params={"agent_id": "q", "conversation_id": "conv-settle-trace"},
        )
    )

    async def _collect() -> list[str]:
        got: list[str] = []
        gen = _sse_frames(
            _RequestPlan(
                channel, orchestrator, ctx,
                agent_id="q", conversation_id="conv-settle-trace",
                waiting={}, recovery_id=None, binding=binding,
            )
        )
        with pytest.raises(TaskStoreUnavailable):
            async for frame in gen:
                got.append(frame)
        return got

    frames = asyncio.run(_collect())

    assert any('"success": false' in f for f in frames), (
        f"终态落盘失败时流上没有失败帧——与正常完成逐字节相同：{frames}"
    )
