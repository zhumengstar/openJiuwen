# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""关停排水取消在途流时的轮次结算——**不落任何终态**。

## 这一组防的是什么

关停排水超时后 `bootstrap/lifespan.py` 调 `cancel_all()`，而
`application/active_streams.py` 的 `StreamHandle.cancel()` **只置一个布尔标志**，
不注入异常；`application/serve.py` 的中继循环轮询到它即 `break`——
**生成器正常退出**。于是流式入口 `finally` 里两个失败标志皆假，
据此把这一轮结算成完成态。实测读数 `settle_turn=[(False, False)]`。

它与客户端断连落 `COMPLETED` 是同一个失败模式（把未完成写成完成），
只是触发源在服务端这一侧。**且此前无任何判据守护**——关停这条路径
既不抛异常也不改帧序，从入口层看与「跑完了」完全同形。

## 为什么是「不落」而不是「落失败」

我方依据两处：

- `agent_runtime/bootstrap/lifespan.py` 排水超时日志逐字写「不写 Task 终态、不下发帧」
- `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:596`「不承诺把在途 Task 写成 FAILED」

## 依据是权威文档，不是上游代码

权威 L1 物理视图的关停排水一节把关停后的在途 Task 定性为「**未完成**」（「宿主进程正常关闭｜在关闭排水窗口内等待在途执行结束；默认 InMemory 未完成 Task 不具备跨重启恢复保证，Redis-backed TaskStore 可保留**已写入的** Task 快照」），同节明写不提供跨进程执行迁移、事件队列恢复或平台级排水协调——**权威只承诺保留已写入的快照，不要求补终态**。

**上游代码在此处反而相反**：其取消的常规路径最终落完成态（协作式取消经编排器折算成流的
正常完成信号，在执行器的完成回调里落完成态；显式取消落取消态）。按既定的权威分层，
上游设计文档须遵从且无挑战义务、上游代码须遵从但有挑战义务——两者冲突时以文档为准。
**本处是有依据的偏离上游代码，已入冲突台账。**

此前这里两版依据都是错的：第一版写「对齐上游」（假，上游会落终态），第二版写「偏离上游」
但仍拿上游代码当讨论基准——**真正的依据一直是权威文档那条「未完成」定性，而它当时没被查到**。
"""
from __future__ import annotations

import asyncio
from typing import Any, cast

import pytest

pytest.importorskip("fastapi")

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.inbound.rest.router import (
    _aggregate,
    _RequestPlan,
    _sse_frames,
)
from agent_runtime.application.active_streams import ActiveStreamRegistry
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler, FakeRequestContext, RecordingEventQueue


class _LongRunningHandler(ConformingHandler):
    """一直产帧，永不自然收尾——模拟宽限期内没跑完的在途执行。

    `drove` 是正向锚：本组的主断言是「没落状态」，而那类断言在执行流空转时
    同样成立。有了它才分得开「跑过且没落」与「压根没跑」。
    """

    def __init__(self) -> None:
        super().__init__()
        self.drove = False

    async def stream_query(self, ctx):  # noqa: ANN001
        self.drove = True
        for i in range(1000):
            yield QueryChunk.of_event("thought", content=f"第{i}帧")
            await asyncio.sleep(0)


class _RecordingBinding:
    """记录 `settle_turn` 收到的结算标志——本组只看这一件事。"""

    def __init__(self) -> None:
        self.settled: list[tuple[bool, bool]] = []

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


def _drain_then_cancel_all(conversation_id: str) -> tuple[_RecordingBinding, _LongRunningHandler]:
    """消费几帧让流真正在途，随后走关停排水超时的动作：全量取消。"""
    binding = _RecordingBinding()
    handler = _LongRunningHandler()
    registry = ActiveStreamRegistry()

    async def go() -> None:
        plan = _RequestPlan(
            MobileBankChannel(),
            ServeOrchestrator(handler, streams=registry),
            ServeRequest.of_text("查余额", conversation_id=conversation_id),
            agent_id="q", conversation_id=conversation_id,
            waiting={}, recovery_id=None, binding=binding,
        )
        gen = _sse_frames(plan)
        for _ in range(3):
            await gen.__anext__()
        assert registry.active_count() == 1, "流没登记进在途表，后面的取消打不到它"
        registry.cancel_all()          # 这正是 lifespan.py 排水超时做的事
        async for _frame in gen:       # 让它按协作式取消收束
            pass

    asyncio.run(go())
    return binding, handler


def test_shutdown_cancel_does_not_write_any_terminal_state() -> None:
    """关停排水取消在途流时，本轮**一个终态都不落**。

    **这条判据能失败**：把入口 `finally` 里对协作式取消的判断去掉，本例立刻转红
    （读数会变成 `[(False, False)]`，即 `COMPLETED`）。
    """
    binding, handler = _drain_then_cancel_all("conv-shutdown")

    assert handler.drove, "处理器一次都没被驱动——本例是空转，下面的断言测不到东西"
    assert binding.settled == [], (
        f"关停取消的在途轮次落了终态：{binding.settled}——"
        "裁定是不落（Task 停在执行中直到过期回收）——依据见本模块说明；"
        "其中 (False, False) 即 COMPLETED，是把被掐断的执行写成了完成"
    )


def test_shutdown_cancel_is_not_mistaken_for_normal_completion() -> None:
    """被取消与跑完了必须分得开——这正是修前分不开的那件事。

    对照组：同一条路径**不取消**时，本轮应正常结算（完成态）。两例合起来
    才说明「不落状态」是取消带来的，而不是这条路径本来就不落。

    **这条判据能失败**：让入口对所有情形都跳过结算，本例转红。
    """
    binding = _RecordingBinding()
    handler = ConformingHandler()

    async def go() -> None:
        plan = _RequestPlan(
            MobileBankChannel(),
            ServeOrchestrator(handler),
            ServeRequest.of_text("查余额", conversation_id="conv-normal"),
            agent_id="q", conversation_id="conv-normal",
            waiting={}, recovery_id=None, binding=binding,
        )
        gen = _sse_frames(plan)
        async for _frame in gen:
            pass

    asyncio.run(go())

    assert binding.settled, "正常跑完的轮次没有结算——那样客户端永远看不到终态"
    assert binding.settled[-1] == (False, False), (
        f"正常完成的轮次结算读数是 {binding.settled[-1]}，应为 (False, False) 即完成态"
    )


# ── 四条驱动路径都要覆盖 ────────────────────────────────────────────
#
# 自定义 REST 入口有两条驱动路径（流式出帧、阻塞聚合）× 每条各有两轮形态
# （新轮、续接轮）= 四条。**标准协议入口另算**，见本文件末尾那条判据——
# 上一版这里写「入口有两个」，把它整个漏了。
# **上一版只锁了「流式 · 新轮」一条**，另外三条的透传各自漏接，实测仍落完成态——
# 独立复核用四路径探针抓出来的。而详设写的是无限定的「一个终态都不落」。
#
# 现在四条共用同一个驱动件（`router._drive`），但**判据仍逐条锁**：
# 共用是当下的实现形态，不是不变量；哪天有人再拆出一条驱动路径，
# 这四条里对应的那条会红。


def _cancel_during(*, blocking: bool, resuming: bool) -> tuple[list, bool]:
    """在执行中途发起关停排水的全量取消，返回结算记录与处理器是否被驱动过。"""
    binding = _RecordingBinding()
    handler = _LongRunningHandler()
    registry = ActiveStreamRegistry()
    orch = ServeOrchestrator(handler, streams=registry)
    conversation_id = f"conv-{'blk' if blocking else 'sse'}-{'resume' if resuming else 'new'}"
    ctx = ServeRequest.of_text("查余额", conversation_id=conversation_id)
    recovery_id = "node-7" if resuming else None

    async def go() -> None:
        if blocking:
            task = asyncio.ensure_future(
                _aggregate(_RequestPlan(
                    None, orch, ctx, "", conversation_id, {}, recovery_id, binding,
                ))
            )
            for _ in range(20):        # 让它真正跑起来并登记进在途表
                await asyncio.sleep(0)
                if registry.active_count():
                    break
            assert registry.active_count() == 1, "流没登记进在途表，取消打不到它"
            registry.cancel_all()
            await task
        else:
            gen = _sse_frames(_RequestPlan(
                MobileBankChannel(), orch, ctx, "q", conversation_id, {}, recovery_id, binding,
            ))
            for _ in range(3):
                await gen.__anext__()
            assert registry.active_count() == 1, "流没登记进在途表，取消打不到它"
            registry.cancel_all()
            async for _frame in gen:
                pass

    asyncio.run(go())
    return binding.settled, handler.drove


@pytest.mark.parametrize(
    ("blocking", "resuming", "路径"),
    [
        (False, False, "流式 · 新轮"),
        (False, True, "流式 · 续接轮"),
        (True, False, "阻塞 · 新轮"),
        (True, True, "阻塞 · 续接轮"),
    ],
)
def test_every_drive_path_skips_settlement_on_cooperative_cancel(
    blocking: bool, resuming: bool, 路径: str
) -> None:
    """**四条驱动路径**在关停取消下都不落终态，不是只有流式新轮那一条。

    **这条判据能失败**：把任意一条路径的取消出参透传去掉（或让它不共用
    `_drive`），对应那条即转红——读数会变成 `[(False, False)]` 即完成态。
    """
    settled, drove = _cancel_during(blocking=blocking, resuming=resuming)

    assert drove, f"{路径}：处理器一次都没被驱动，本例是空转，下面的断言测不到东西"
    assert settled == [], (
        f"{路径}：关停取消的轮次落了终态 {settled}——四条路径必须一致；"
        "其中 (False, False) 即完成态，是把被掐断的执行写成了跑完"
    )


# ── 标准协议入口同样不补终态 ──────────────────────────────────────
#
# 上一版本模块的注释写「入口有两个（流式出帧、阻塞聚合）」——**那是对代码库的事实错误**。
# 还有第三个：标准协议入口，它也在关停排水射程内（关停编排器拿的正是编排层那张在途流
# 登记表）。实测它在关停取消下补完成态，与本文件锁定的行为相反，而详设写的是无限定的
# 「一个终态都不落」。独立复核指出后修复。
#
# **依据是权威而非上游代码**：L1 物理视图的关停排水一节把关停后的在途 Task 定性为
# 「未完成」、只承诺保留已写入的快照；上游 Java 的该入口反而会补完成态，本处是有依据的
# 偏离，已入冲突台账。


def _a2a_context() -> FakeRequestContext:
    """协议入口所需的最小请求上下文面。"""
    return FakeRequestContext(
        user_input="查余额", task_id="task-a2a-shutdown", context_id="conv-a2a-shutdown"
    )


def test_protocol_entrypoint_also_skips_terminal_on_cooperative_cancel() -> None:
    """标准协议入口在关停取消下**不补完成态**——与自定义 REST 入口同解。

    该入口的补终态是为「流正常结束」设计的（处理器协议里没有完成帧类型，入口须替它
    落终态，否则每次正常调用完 Task 都悬挂）。关停取消时流同样「正常退出」，于是被
    同一个条件罩住。**同一个补帧动作，正常结束时是修缺陷、关停时是造假象。**

    **这条判据能失败**：把补终态处对取消的判断去掉，末事件即回到完成态。
    """
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    handler = _LongRunningHandler()
    registry = ActiveStreamRegistry()
    queue = RecordingEventQueue()

    async def go() -> None:
        executor = A2AAgentExecutor(
            ServeOrchestrator(handler, streams=registry), agent_id="q"
        )
        # 两个替身只提供该入口实际读取的那几项；`cast` 与仓内既有 A2A 判据同形
        # （`test_remote_output_reaches_both_entrypoints.py` 亦如此），
        # 协议库的真实类型带大量本组用不到的字段。
        task = asyncio.ensure_future(
            executor.execute(cast(Any, _a2a_context()), cast(Any, queue))
        )
        for _ in range(50):
            await asyncio.sleep(0)
            if registry.active_count():
                break
        assert registry.active_count() == 1, "协议入口的流没登记进在途表，取消打不到它"
        registry.cancel_all()
        await task

    asyncio.run(go())

    assert handler.drove, "处理器一次都没被驱动——本例是空转，下面的断言测不到东西"
    # **锁「没有任何终态」而不只是「没有完成态」**：上一版只查完成态，
    # 变异改成补失败终态时判据不红——而落失败态同样是替一个未完成的执行下结论。
    from a2a.types.a2a_pb2 import (
        TASK_STATE_CANCELED,
        TASK_STATE_COMPLETED,
        TASK_STATE_FAILED,
    )

    terminal_states = [
        getattr(getattr(e, "status", None), "state", None) for e in queue.events
    ]
    landed = [
        s for s in terminal_states
        if s in (TASK_STATE_COMPLETED, TASK_STATE_FAILED, TASK_STATE_CANCELED)
    ]
    assert not landed, (
        f"协议入口在关停取消下落了终态 {landed}（状态序列 {terminal_states}）"
        "——权威把关停后的在途 Task 定性为「未完成」，落任何终态都是替它下结论"
    )


def test_cancel_active_passes_the_reason_down_to_the_handle() -> None:
    """按会话取消时，**理由必须传到句柄上**。

    编排层的取消入口收一个理由参数，句柄据它区分「调用方主动取消」与「进程关停」，
    入口层再据句柄的理由决定要不要落终态。**上一版收了参数却不往下传**，
    句柄拿到的永远是默认值——那个参数在这条路上是空转，生命周期中断经此入口
    会被当成主动取消。独立复核实测点名，而当时这条路径零判据。

    **这条判据能失败**：把 `self._streams.cancel(conversation_id, reason)` 改回
    不传理由，两个断言都转红。
    """
    from agent_runtime.ports.interrupt import InterruptReason

    registry = ActiveStreamRegistry()
    orch = ServeOrchestrator(ConformingHandler(), streams=registry)

    async def go() -> tuple:
        handle = registry.register("conv-reason")
        await orch.cancel_active("conv-reason", reason=InterruptReason.LIFECYCLE_SHUTDOWN)
        shutdown_reason = handle.reason

        handle2 = registry.register("conv-reason-2")
        await orch.cancel_active("conv-reason-2")          # 不写理由 = 主动取消
        default_reason = handle2.reason
        return shutdown_reason, default_reason

    shutdown_reason, default_reason = asyncio.run(go())

    assert shutdown_reason is InterruptReason.LIFECYCLE_SHUTDOWN, (
        f"生命周期中断的理由没传到句柄上：{shutdown_reason}——"
        "入口层据此判要不要落终态，拿不到理由就会把关停当成主动取消"
    )
    assert default_reason is InterruptReason.USER_REQUEST, (
        f"不写理由时应默认主动取消，实得 {default_reason}——"
        "既有调用点都不写理由，默认值错了会把主动取消当成关停、不落终态"
    )


def test_the_blocking_degraded_path_keeps_the_waiting_anchor_on_cancel() -> None:
    """**阻塞聚合 + 退化路径**（未注入任务存储）被协作式取消时，等待态不动。

    该组合把等待态记在入口自持的登记表里而非标准 Task 上。取消守护上一版只套在
    「接了任务存储」那一支，这条路径照样清等待态——**清掉等待态会让下一轮把用户
    对智能体那句提问的回答当成新问题重新执行**，两轮都返回 200 且无任何信号。

    **必须用阻塞入口驱动**：流式出帧那条路早有守护，用它驱动就走不到本条要测的分支——
    上一版判据正是这么锚错的，变异后仍全绿。

    **这条判据能失败**：把阻塞入口 `finally` 里的 `if not report.settles_normally` 那一支去掉
    （让它落回 `elif binding is None` 的正常结算），本例转红。
    """

    registry = ActiveStreamRegistry()
    handler = _LongRunningHandler()
    waiting = {"conv-blk-degraded": "interaction-42"}

    async def go() -> None:
        task = asyncio.ensure_future(
            _aggregate(_RequestPlan(
                None,
                ServeOrchestrator(handler, streams=registry),
                ServeRequest.of_text("查余额", conversation_id="conv-blk-degraded"),
                agent_id="",
                conversation_id="conv-blk-degraded",
                waiting=waiting, recovery_id=None, binding=None,
            ))
        )
        for _ in range(20):
            await asyncio.sleep(0)
            if registry.active_count():
                break
        assert registry.active_count() == 1, "流没登记进在途表，取消打不到它"
        registry.cancel_all()
        await task

    asyncio.run(go())

    assert handler.drove, "处理器一次都没被驱动——本例是空转"
    assert waiting.get("conv-blk-degraded") == "interaction-42", (
        f"取消后等待态被动了：{waiting}——下一轮会把用户的回答当成新问题重新执行"
    )


def test_protocol_cancel_terminal_is_not_overwritten_by_a_completed_event() -> None:
    """协议取消端点落的取消态，**不得被随后的完成态覆盖**。

    取消端点先入队 `CANCELED`，执行流随后收束；若执行侧照常补一个完成态，
    客户端按最后一个事件读到的就是「完成」——**取消这件事在 wire 上消失了**。
    实测事件序列曾是 `[SUBMITTED, WORKING, artifact, CANCELED, COMPLETED]`，
    独立复核用真执行器抓到。

    **这条判据能失败**：让执行侧在显式取消下照常补终态（例如把补帧条件改回
    只认关停理由），末事件即回到完成态。
    """
    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    handler = _LongRunningHandler()
    registry = ActiveStreamRegistry()
    queue = RecordingEventQueue()

    async def go() -> None:
        orch = ServeOrchestrator(handler, streams=registry)
        executor = A2AAgentExecutor(orch, agent_id="q")
        ctx = _a2a_context()
        task = asyncio.ensure_future(
            executor.execute(cast(Any, ctx), cast(Any, queue))
        )
        for _ in range(50):
            await asyncio.sleep(0)
            if registry.active_count():
                break
        assert registry.active_count() == 1, "流没登记进在途表"
        # 协议取消端点：它自己落 CANCELED，并让编排层停掉在途流
        await executor.cancel(cast(Any, ctx), cast(Any, queue))
        await task

    asyncio.run(go())

    # **用具名常量而非裸数字**：本组第一版写了 `s in (3, 4)` 并注「4=已取消」，
    # 实际 4 是失败、5 才是取消——裸数字既写错了也读不出错。
    from a2a.types.a2a_pb2 import (
        TASK_STATE_CANCELED,
        TASK_STATE_COMPLETED,
        TASK_STATE_FAILED,
    )

    states = [getattr(getattr(e, "status", None), "state", None) for e in queue.events]
    terminal = [
        s for s in states
        if s in (TASK_STATE_COMPLETED, TASK_STATE_FAILED, TASK_STATE_CANCELED)
    ]
    assert terminal, f"一个终态都没有：{states}"
    assert terminal[-1] == TASK_STATE_CANCELED, (
        f"取消态被覆盖了——终态序列 {terminal}"
        f"（完成={TASK_STATE_COMPLETED} 失败={TASK_STATE_FAILED} 取消={TASK_STATE_CANCELED}）。"
        "客户端按最后一个事件读，会以为这一轮正常完成了"
    )


@pytest.mark.parametrize(
    ("reason", "落终态"),
    [
        ("USER_REQUEST", True),          # 取消端点自己落取消态，本轮照常结算
        ("LIFECYCLE_SHUTDOWN", False),   # 进程关停：这一轮没跑完
        ("LIFECYCLE_INTERRUPT", False),  # 生命周期中断：同上
        ("OTHER", False),                # 其余原因：同上
    ],
)
def test_every_interrupt_reason_gets_the_right_settlement(reason: str, 落终态: bool) -> None:
    """**四个中断原因逐个覆盖**，不是只测进程关停那一个。

    上一版判据只认「进程关停」一个取值（`by_shutdown`），而中断原因有四个取值、
    三个落在「照常结算」一侧——**其中 `LIFECYCLE_INTERRUPT` 正是裁定时所引那条
    上游依据用的值**（上游中断件传的就是它，而那条依据的原话是「全程不触碰
    Task 状态」）。漏掉它意味着：裁定引以为据的那条路径，在实现里恰恰落完成态。

    判据取白名单（只有主动取消照常结算），新增取值默认落在「不落终态」这一侧。

    **这条判据能失败**：把 `settles_normally` 改回只认进程关停
    （`self._reason is InterruptReason.LIFECYCLE_SHUTDOWN`），
    `LIFECYCLE_INTERRUPT` 与 `OTHER` 两个参数立刻转红。
    """
    from agent_runtime.adapters.inbound.cooperative_cancel import CooperativeCancelReport
    from agent_runtime.ports.interrupt import InterruptReason

    report = CooperativeCancelReport()
    report.mark(getattr(InterruptReason, reason))

    assert report.cancelled, "标记过就该是已取消"
    assert report.settles_normally is 落终态, (
        f"中断原因 {reason} 的结算判定是 {report.settles_normally}，应为 {落终态}——"
        "主动取消之外的理由都意味着这一轮没跑完，给它落终态是替它下结论"
    )


def test_an_untouched_report_settles_normally() -> None:
    """没被取消的轮次照常结算——反面判据，防「拒绝一切」。

    没有这一条，把 `settles_normally` 写成恒假也能让上面那组全绿，
    而那会让**每一个正常轮次都不落终态**。实测踩过：翻转判定时漏了这一支，
    两条既有判据当场转红。
    """
    from agent_runtime.adapters.inbound.cooperative_cancel import CooperativeCancelReport

    report = CooperativeCancelReport()
    assert not report.cancelled
    assert report.settles_normally, "没取消的轮次必须照常结算，否则终态永远落不下去"


def test_the_streaming_degraded_path_keeps_the_waiting_anchor_on_cancel() -> None:
    """**流式出帧 + 退化路径**（未注入任务存储）被取消时，等待态同样不动。

    与阻塞侧那条是同一条不变量的两个落点。上一版只给阻塞侧补了判据——
    变异把流式侧的取消判断挪到 `binding is None` 之后（正是阻塞侧修前的错误形态），
    全量 2034 条一条不红。**本仓自己的纪律逐字写在同一文件里：
    「在每个消费点各接一次，漏一个就是缺陷」——判据也一样。**

    **这条判据能失败**：把流式 `finally` 里的取消判断挪到 `elif binding is None`
    之后（或去掉它），本例转红——登记表里的等待态会被清掉。
    """
    registry = ActiveStreamRegistry()
    handler = _LongRunningHandler()
    waiting = {"conv-sse-degraded": "interaction-77"}

    async def go() -> None:
        gen = _sse_frames(_RequestPlan(
            MobileBankChannel(),
            ServeOrchestrator(handler, streams=registry),
            ServeRequest.of_text("查余额", conversation_id="conv-sse-degraded"),
            agent_id="q",
            conversation_id="conv-sse-degraded",
            waiting=waiting, recovery_id=None, binding=None,
        ))
        for _ in range(3):
            await gen.__anext__()
        assert registry.active_count() == 1, "流没登记进在途表，取消打不到它"
        registry.cancel_all()
        async for _frame in gen:
            pass

    asyncio.run(go())

    assert handler.drove, "处理器一次都没被驱动——本例是空转"
    assert waiting.get("conv-sse-degraded") == "interaction-77", (
        f"取消后等待态被动了：{waiting}——下一轮会把用户的回答当成新问题重新执行"
    )


@pytest.mark.parametrize("blocking", [False, True], ids=["流式出帧", "阻塞聚合"])
@pytest.mark.parametrize(
    ("reason_name", "等待点还在"),
    [
        ("LIFECYCLE_SHUTDOWN", True),    # 进程关停：这一轮没跑完
        ("LIFECYCLE_INTERRUPT", True),   # 生命周期中断：同上（上游中断件用的正是它）
        ("OTHER", True),                 # 其余原因：同上
        ("USER_REQUEST", False),         # 主动取消：取消端点自己会落终态，本轮照常结算
    ],
)
def test_each_reason_reaches_the_entrypoint_not_just_the_report_class(
    reason_name: str, 等待点还在: bool, blocking: bool
) -> None:
    """四种取消理由**逐个驱动到入口层**，不是只测报告类那一层。

    本文件另有一组四取值判据，但它直接 `report.mark(reason)` 再读属性，
    **一条入口都不驱动**；而其余驱动入口的判据全用 `registry.cancel_all()`，
    那只产生进程关停一个取值。结果是：把白名单从属性搬回调用点（即第五轮那个
    失败模式原样装回），全量一条不红——**修复只锁在类那一层**。

    本条经编排层的取消入口驱动，理由真正流到入口的结算判断上。

    **这条判据能失败**：在入口的取消判断处把「主动取消之外一律不落」改回
    「只有关停不落」，生命周期中断与其余原因两个参数立刻转红。
    """
    from agent_runtime.ports.interrupt import InterruptReason

    registry = ActiveStreamRegistry()
    handler = _LongRunningHandler()
    orch = ServeOrchestrator(handler, streams=registry)
    conversation_id = f"conv-reason-{reason_name.lower()}-{'blk' if blocking else 'sse'}"
    waiting = {conversation_id: "interaction-9"}
    ctx = ServeRequest.of_text("查余额", conversation_id=conversation_id)
    reason = getattr(InterruptReason, reason_name)

    async def go() -> None:
        # **两条驱动路径都要覆盖**：只驱动流式时，阻塞侧把白名单搬回调用点的变异
        # 不会转红——实测过（复核方的 A4）。
        if blocking:

            task = asyncio.ensure_future(
                _aggregate(_RequestPlan(
                    None, orch, ctx, "", conversation_id, waiting, None, None,
                ))
            )
            for _ in range(20):
                await asyncio.sleep(0)
                if registry.active_count():
                    break
            assert registry.active_count() == 1, "流没登记进在途表"
            await orch.cancel_active(conversation_id, reason=reason)
            await task
        else:
            gen = _sse_frames(_RequestPlan(
                MobileBankChannel(), orch, ctx, "q", conversation_id, waiting, None, None,
            ))
            for _ in range(3):
                await gen.__anext__()
            assert registry.active_count() == 1, "流没登记进在途表"
            await orch.cancel_active(conversation_id, reason=reason)
            async for _frame in gen:
                pass

    asyncio.run(go())

    assert handler.drove, f"{reason_name}：处理器一次都没被驱动，本例是空转"
    still_there = waiting.get(conversation_id) == "interaction-9"
    assert still_there is 等待点还在, (
        f"取消理由 {reason_name} 下等待点{'应留' if 等待点还在 else '应清'}，"
        f"实际{'还在' if still_there else '被清了'}——"
        "主动取消之外的理由都意味着这一轮没跑完，清掉等待点会让下一轮把用户的回答当新问题"
    )


def test_reset_conversation_cancels_with_the_lifecycle_reason() -> None:
    """会话重置走的是**生命周期中断**理由，不是默认的主动取消。

    这条是权威 SPI 面上的方法，宿主嵌入本 SDK 时会调它。传错理由的后果具体：
    按主动取消处置意味着「本轮照常结算」，而重置时这一轮根本没跑完——
    等待点被清、终态被落，下一轮把用户的回答当新问题重跑。

    **零判据是怎么被发现的**：独立复核变异该行（改回默认理由），全量一条不红。

    **这条判据能失败**：把 `reason=InterruptReason.LIFECYCLE_INTERRUPT` 去掉
    （落回默认的主动取消），本例转红。
    """
    from agent_runtime.ports.interrupt import InterruptReason

    registry = ActiveStreamRegistry()
    orch = ServeOrchestrator(ConformingHandler(), streams=registry)

    async def go() -> "InterruptReason | None":
        handle = registry.register("conv-reset")
        await orch.reset_conversation("conv-reset")
        return handle.reason

    reason = asyncio.run(go())

    assert reason is InterruptReason.LIFECYCLE_INTERRUPT, (
        f"会话重置的取消理由是 {reason}，应为生命周期中断——"
        "按主动取消处置会让这一轮被当成正常完成结算"
    )
