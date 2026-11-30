# coding: utf-8

"""客户端断连时的轮次结算——**未完成的轮次不得落成完成态**。

## 这一组防的是什么

流式入口的 `finally` 按 `interrupted` / `failed` 两个标志结算：两者皆假即判为
「正常完成」，落 `COMPLETED`。而客户端中途断开时，事件循环向生成器注入的是
`asyncio.CancelledError`——**它继承自 `BaseException`，不是 `Exception` 子类**，
因此穿透 `except Exception` 那一层，两个标志都保持假。

后果是状态事实被写错：在途执行落盘为「完成」；若该轮本应留下续接锚点，
锚点随之失效——下一轮客户端的回答会被当成新问题重新执行，两轮都返回 200
且无任何信号。

权威
`Technical-AF/docs/develop/02-features/FEAT-022-custom-rest-api-agent-service-entrypoint.md:174`
原文：「流式连接结束条件**必须**与标准 Task 终态或中断语义一致；异常结束
**应尽量**返回可解析错误事件，**不应**无语义地裸断连接。」

**一句里三种强度**：本组依据的是前半「必须一致」（MUST）；后半两句是 SHOULD 档。
断连结算成 completed 违反 MUST 那一半——完成态既非该轮真实终态，也非任何中断语义。
同文 `:183`「不得把失败包装为 completed」、`:166`「若 Agent 仍在执行、中断或超时，
响应不得声明任务已成功完成」同向。

## 上游未实现，本版自定（R43）

上游 Java 两仓（`openJiuwen/agent-runtime-java`、
`openJiuwen/agent-solution/common/agent-runtime-ext-java`）**没有「断连 → 结算 Task」
这条链路**：自定义 REST 的 SSE 断连钩子在
`.../agent-service-app-custom-rest/src/main/java/com/openjiuwen/service/app/custom/
rest/CustomRestSseTransport.java:131-136`，内容只有置标志与取消订阅，与 TaskStore 无关。
存量 Python 同样不写（`.legacy-oracle/applications/a2a_service/api/dispatch.py:1154-1195` 的 `finally`
只做取消、埋点、trace）。

故本组锁定的是**我方超出上游的自定行为**，不是对齐上游。标注在此，
避免日后对标时误以为有上游依据。

**对外兼容的已知分叉**：存量断连后 Task 停在 `WORKING`，下一轮同会话请求复用
这个非终态 Task；我方落失败态后下一轮新建。该分叉在自定义 REST 的 wire 上不可观测
（响应信封不含 task_id），经标准协议入口按会话列任务可观测。已登记在
`internal/ledger/ISSUE-LEDGER.md`。

## 为什么此前没被发现

同族判据测的是**主动取消**（`RestTaskBinding.cancel()`，客户端显式请求），
而本组测的是**被动断连**（传输层注入 `CancelledError`）。两条路径的入口不同：
前者由业务代码显式调用，后者由事件循环从外部注入，
`except Exception` 拦得住前者拦不住后者。

**判据按「设计说了什么」写，就写不出这一类**——它是运行时的物理事实，
不是任何一条特性条款描述的场景。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("fastapi")

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.inbound.rest.router import _RequestPlan, _sse_frames
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler


class _SlowHandler(ConformingHandler):
    """产一帧后挂起——给客户端「读一帧就走」留出断连时机。

    **继承共享替身而不自建**：`ConformingHandler` 已满足端口全部方法面，
    其 docstring 写明「覆写 `stream_query` 即可定制产出」。各写一份替身会让
    口径漂移，且每份都可能比真实实现宽松——那样测出来的是假绿。

    `drove` 是**正向锚**：断言「某事没发生」的判据（如「不落状态」）在执行流
    空转时同样成立，正向锚让它区分得开「确实跑过且没落」与「压根没跑」。
    """

    def __init__(self) -> None:
        super().__init__()
        self.drove = False

    async def stream_query(self, ctx):  # noqa: ANN001
        self.drove = True
        yield QueryChunk.of_event("thought", content="第一帧")
        await asyncio.sleep(3600)  # 客户端在此期间断开
        yield QueryChunk.of_final_answer("不该走到这里")


class _RecordingBinding:
    """记录 `settle_turn` 收到的结算标志——本组只看这一件事。"""

    def __init__(self) -> None:
        self.settled: list[tuple[bool, bool]] = []
        self.anchor_recovered = False

    @staticmethod
    async def begin_turn(conversation_id, **_kw):  # noqa: ANN001, ARG002
        return None

    @staticmethod
    async def recovery_point(conversation_id):  # noqa: ANN001, ARG002
        return None

    @staticmethod
    async def remember_interrupt(conversation_id, chunk):  # noqa: ANN001, ARG002
        return None

    async def settle_turn(self, conversation_id, *, interrupted, failed):  # noqa: ANN001, ARG002
        self.settled.append((interrupted, failed))


def _sse(binding: _RecordingBinding, conversation_id: str):
    """起一条流式出帧生成器。两种断连驱动方式共用它，避免两处参数漂移。"""
    return _sse_frames(
        _RequestPlan(
            MobileBankChannel(),
            ServeOrchestrator(_SlowHandler()),
            ServeRequest.of_text("查余额", conversation_id=conversation_id),
            agent_id="q", conversation_id=conversation_id,
            waiting={}, recovery_id=None, binding=binding,
        )
    )


def _drive_until_first_frame_then_disconnect() -> _RecordingBinding:
    """消费一帧后 `aclose()` 生成器——注入的是 `GeneratorExit`。"""
    binding = _RecordingBinding()

    async def go() -> None:
        gen = _sse(binding, "conv-disconnect")
        await gen.__anext__()          # 客户端读到第一帧
        await gen.aclose()             # 然后走了

    asyncio.run(go())
    return binding


def _drive_until_first_frame_then_cancel_task() -> _RecordingBinding:
    """把出帧循环放进一个 `asyncio.Task` 里消费，然后 `cancel()` 它。

    **这条注入的是 `asyncio.CancelledError`，与 `aclose()` 的 `GeneratorExit` 是两回事。**
    真实客户端断连时，ASGI 服务器取消的是承载请求的那个 Task，异常由事件循环
    以 `CancelledError` 的形态注入到正在 `await` 的那一点——不是 `GeneratorExit`。

    **为什么必须单独有这一条**：独立复核做变异验证时，把 `except` 的元组
    从 `(asyncio.CancelledError, GeneratorExit)` 改成只留 `GeneratorExit`，
    本模块原有三条判据**全绿**，而真取消下结算读数从 `(False, True)`
    变回 `(False, False)`——**本模块要修的那个缺陷原样复现，判据一条都没红**。
    根因是三条判据全用 `aclose()` 驱动，结构性覆盖不到主场景。

    **取消必须打在生成器正被 `await` 的那一刻**：若消费方拿到帧后自己去 `sleep`，
    取消落在消费方身上，生成器是被 `async for` 的清理逻辑 `aclose()` 掉的——
    注入的又变回 `GeneratorExit`，这条判据就白写了。故消费方拿到第一帧后立刻
    继续要下一帧（处理器在那里挂起），取消打下去时生成器正阻塞在 `__anext__`。
    """
    binding = _RecordingBinding()

    async def go() -> None:
        started = asyncio.Event()

        async def consume() -> None:
            async for _frame in _sse(binding, "conv-task-cancel"):
                started.set()          # 第一帧到手，随即回头要下一帧并阻塞在那里
                # 不在此处 await——那会把取消点挪到消费方，生成器改由 aclose 收尾

        task = asyncio.ensure_future(consume())
        await asyncio.wait_for(started.wait(), timeout=5)
        await asyncio.sleep(0)         # 让出一轮，确保已重新进入 __anext__ 并挂起
        task.cancel()                  # ASGI 服务器在客户端断连时做的正是这件事
        with pytest.raises(asyncio.CancelledError):
            await task

    asyncio.run(go())
    return binding


def test_client_disconnect_does_not_settle_the_turn_as_completed() -> None:
    """客户端断连时，本轮**不得**被结算成「正常完成」。

    `settle_turn(interrupted=False, failed=False)` 会落 `COMPLETED`
    （见 `adapters/inbound/rest/task_binding.py` 的 `settle_turn` 状态表）。
    断连时该轮实际未完成——执行还挂在处理器里，答案一个字都没产出。

    **这条判据能失败**：把 `finally` 里对取消路径的判定去掉，本例立刻转红
    （断连会以 `interrupted=False, failed=False` 结算）。
    """
    binding = _drive_until_first_frame_then_disconnect()

    assert binding.settled, "断连后连结算都没发生——终态无人落，客户端无从观察"
    interrupted, failed = binding.settled[-1]
    assert not (interrupted is False and failed is False), (
        "断连的在途轮次被结算成「正常完成」：这会把未完成的执行落成 COMPLETED，"
        "且该轮若本应留下续接锚点，锚点随之失效"
    )


def test_blocking_path_disconnect_does_not_write_a_wrong_terminal_state() -> None:
    """阻塞路径断连时**不写状态**，而不是写错状态。

    非流式路径（`_aggregate`）没有 `finally` 结算点，且只捕 `Exception`——
    断连注入的 `CancelledError` 直接穿透，一个状态都不落。

    **这是与流式路径不同的形态，且当前是可接受的**：不落状态意味着 Task 停在
    `WORKING`，客户端重连后经查询仍能看到在途；而落错状态（修前的流式路径）
    会让客户端以为已完成。**「什么都不做」优于「做错」。**

    本判据把这个行为**锁定为事实**，而不是让它悬空：日后若给阻塞路径补结算，
    须同时确认补的是失败态而非完成态，届时本判据会转红提醒来对齐。

    **这条判据能失败**：给 `_aggregate` 加一个把断连结算成完成态的分支即转红。

    **带正向锚**：主断言是「没落状态」，而这类断言在执行流空转时同样成立
    （`_aggregate` 若提前返回、压根没驱动处理器，`settled == []` 照样为真）。
    故先断言处理器确实被驱动过，再断言没落状态——两条合起来才是「跑过且没落」。
    """
    from agent_runtime.adapters.inbound.rest.router import _aggregate, _RequestPlan

    binding = _RecordingBinding()
    handler = _SlowHandler()

    async def go() -> None:
        task = asyncio.ensure_future(
            _aggregate(
                _RequestPlan(
                    None,
                    ServeOrchestrator(handler),
                    ServeRequest.of_text("查余额", conversation_id="conv-blocking"),
                    agent_id="",
                    conversation_id="conv-blocking",
                    waiting={}, recovery_id=None, binding=binding,
                )
            )
        )
        await asyncio.sleep(0)      # 让它跑到第一次挂起
        task.cancel()               # 客户端断连
        with pytest.raises(asyncio.CancelledError):
            await task

    asyncio.run(go())

    assert handler.drove, (
        "处理器一次都没被驱动——本例是空转，下面那条「没落状态」的断言"
        "在空转时同样成立，测不到任何东西"
    )
    assert binding.settled == [], (
        f"阻塞路径断连时落了状态：{binding.settled}——"
        "当前设计是不落（Task 停在 WORKING，客户端重连可查），"
        "若要改成落状态，须是失败态而非完成态"
    )


def test_disconnect_settlement_happens_exactly_once() -> None:
    """断连只结算一次——重复结算会把状态推过头。

    `finally` 在生成器被 `aclose()` 时执行一次；若实现里再补一次显式结算，
    同一轮会被推进两遍。

    **这条判据能失败**：在取消分支里额外调一次 `settle_turn`，本例转红。
    """
    binding = _drive_until_first_frame_then_disconnect()

    assert len(binding.settled) == 1, f"断连结算了 {len(binding.settled)} 次，应恰好一次"


def test_task_cancel_is_the_real_disconnect_mechanism_and_is_also_covered() -> None:
    """**真取消**（`asyncio.CancelledError`）下同样不得结算成完成态。

    与本模块第一条判据测的是同一件事，但驱动方式不同——那条用 `aclose()`
    注入 `GeneratorExit`，这条用 `asyncio.Task.cancel()` 注入 `CancelledError`。
    **后者才是真实客户端断连的机制**，前者只是它的近亲。

    **这条判据能失败**：把 `except` 的元组改成只留 `GeneratorExit`，本例转红
    （独立复核实测过：不加这条时，那个变异下三条判据全绿而缺陷原样复现）。
    """
    binding = _drive_until_first_frame_then_cancel_task()

    assert binding.settled, "真取消后连结算都没发生——终态无人落，客户端无从观察"
    interrupted, failed = binding.settled[-1]
    assert not (interrupted is False and failed is False), (
        "被取消的在途轮次被结算成「正常完成」：这正是 `except` 元组漏掉 "
        "`asyncio.CancelledError` 时的形态，而它才是真实断连的机制"
    )


def test_cancellation_keeps_propagating_after_the_branch_runs() -> None:
    """取消分支跑完之后，取消**必须继续上抛**，不得被吞。

    吞掉 `CancelledError`（把分支末尾的 `raise` 改成 `return`）会让事件循环
    无从完成取消：`await task` 不会抛 `CancelledError`，任务卡在 cancelling 态。

    **这条判据能失败**：`raise` 改成 `return`，`pytest.raises` 收不到异常即转红。
    独立复核实测过：不加这条时该变异下判据全绿。

    与上一条同源：取消须打在生成器正被 `await` 的那一刻，否则测到的是
    `GeneratorExit` 路径而非 `CancelledError` 路径。
    """
    binding = _RecordingBinding()

    async def go() -> None:
        started = asyncio.Event()

        async def consume() -> None:
            async for _frame in _sse(binding, "conv-propagate"):
                started.set()

        task = asyncio.ensure_future(consume())
        await asyncio.wait_for(started.wait(), timeout=5)
        await asyncio.sleep(0)
        task.cancel()
        # 取消被吞时这里收不到异常，`pytest.raises` 直接转红
        with pytest.raises(asyncio.CancelledError):
            await task
        assert task.cancelled(), "任务没进入已取消态——取消在链路中途被吞掉了"

    asyncio.run(go())


def test_a_store_failure_during_a_disconnect_surfaces_the_real_cause() -> None:
    """断连叠加存储故障时，调用方拿到的必须是**真正的故障**。

    收尾路径在落盘失败时会先在流上补一帧错误再抛——那在正常收尾时是对的
    （不补的话流戛然而止，在 wire 上与「正常完成、内容为空」逐字节相同）。

    **但断连时不能补**：生成器此刻正在 `GeneratorExit` 展开中，
    在展开期间 yield，Python 抛 `RuntimeError: async generator ignored GeneratorExit`，
    **真正的故障被那条运行时错误盖住**，取消也停在这里传不下去。
    排障会从一条与业务无关的错误出发，走向完全错误的方向。

    `internal/ledger/ISSUE-LEDGER.md` 的 R12-11 登记的就是这条；
    `tools/finally_yield_guard.py` 从静态面守同一件事。

    **这条判据能失败**：把收尾出帧的 `if not consumer_gone:` 去掉，
    本例得到的异常类型就从 `TaskStoreUnavailable` 变成 `RuntimeError`。
    """
    from agent_runtime.adapters.inbound.rest.task_binding import TaskStoreUnavailable

    class _FailingBinding(_RecordingBinding):
        async def settle_turn(self, conversation_id, *, interrupted, failed):  # noqa: ANN001, ARG002
            raise TaskStoreUnavailable("存储不可用")

    async def go() -> BaseException | None:
        gen = _sse(_FailingBinding(), "conv-disc-store")
        await gen.__anext__()
        try:
            await gen.aclose()
        except BaseException as exc:  # noqa: BLE001 —— 就是要看它抛的是什么
            return exc
        return None

    caught = asyncio.run(go())

    assert caught is not None, "落盘失败没有上抛——调用方不会知道状态没落下去"
    assert isinstance(caught, TaskStoreUnavailable), (
        f"真正的故障被盖住了，调用方拿到的是 {type(caught).__name__}: {caught}"
    )
