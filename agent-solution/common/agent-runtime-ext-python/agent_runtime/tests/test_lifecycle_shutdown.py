# coding: utf-8

"""关停顺序、就绪三态与幂等（Feat-Func-000b §4.2.1、§9.3，原登记为待建）。

## 关停五步为什么不可调换

| 步 | 动作 | 提前或推后的后果 |
|---|---|---|
| ① | 标记关停中 | 推后则排空期间仍有新流量进来，排水永远收敛不了 |
| ② | 排空在途 | 提前到标记之前，同① |
| ③ | 关停钩子 | 提前到排空之前，钩子会释放掉在途执行还在用的资源 |
| ④ | 停止处理器 | 同③ |
| ⑤ | 标记进程下线 | 提前则平台在在途请求跑完前就重启本副本 |

## 就绪三态为什么两个读数必须同时转假

存活探测与就绪探测答的是不同问题：前者答「要不要重启」，后者答「要不要给流量」。
关停中只让其一转假，两个探针会给出矛盾结论——平台一边认为该副本活着该给流量、
一边认为它没就绪，实际行为取决于哪个探针先跑。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.bootstrap.lifespan import _drain_streams, runtime_lifespan
from agent_runtime.bootstrap.readiness import RuntimeReadiness
from agent_runtime.tests.doubles import ConformingHandler


class _Handler(ConformingHandler):
    def __init__(self, name: str, log: list[str]) -> None:
        super().__init__()   # 基类的调用痕迹表要初始化
        self.name = name
        self._log = log

    async def start(self) -> None:
        self._log.append(f"start:{self.name}")

    async def stop(self) -> None:
        self._log.append(f"stop:{self.name}")


def _hook(name: str, log: list[str], *, boom: bool = False):
    async def _run() -> None:
        log.append(f"hook:{name}")
        if boom:
            raise RuntimeError(f"{name} 故意失败")

    return _run


# ── 就绪三态 ──────────────────────────────────────────────────


def test_initial_state_is_process_up_but_not_loaded():
    """初始态：进程可用、尚未装载。

    **两者初值不同**是有意的：进程一起来就该通过存活探测（否则平台会重启一个
    正在装载的副本），而就绪要等装载完成。
    """
    r = RuntimeReadiness()
    assert r.is_process_up() is True
    assert r.is_agent_loaded() is False


def test_marking_loaded_flips_only_readiness():
    """标记装载只影响就绪读数，存活读数本就为真。"""
    r = RuntimeReadiness()
    r.mark_agent_loaded(True)
    assert r.is_process_up() is True
    assert r.is_agent_loaded() is True


def test_shutting_down_flips_both_readings_at_once():
    """进入关停时**两个读数同时转假**。

    **这条判据能失败**：只让其一转假即转红。那种实现会让存活探测与就绪探测
    给出矛盾结论，平台行为取决于哪个探针先跑。
    """
    r = RuntimeReadiness()
    r.mark_agent_loaded(True)
    r.mark_shutting_down()
    assert r.is_process_up() is False, "关停中存活读数应转假"
    assert r.is_agent_loaded() is False, "关停中就绪读数应转假"


def test_shutdown_is_not_reversible():
    """关停不可逆：标记装载不能把已关停的副本拉回可用。

    一旦进入关停，在途流正在排空，此时若恢复可用会让新流量落在马上要停的副本上。
    """
    r = RuntimeReadiness()
    r.mark_shutting_down()
    r.mark_agent_loaded(True)
    assert r.is_process_up() is False
    assert r.is_agent_loaded() is False


def test_mark_methods_are_idempotent():
    """两个标记方法重复调用不改变状态、不抛出。

    关停信号可能由多条路径触发（信号处理、生命周期钩子、宿主主动调用），
    要求调用方去重是把复杂度推给了调用方。

    「已进入关停」经两个公开读数观察：先标记装载，关停后就绪读数随之转假
    （就绪 = 已装载且未关停），存活读数同样为假。**每轮调用后都读一次**，
    重复调用若把状态翻回（如按开关取反）会在第二轮转红，而不是只看最后一轮。
    """
    r = RuntimeReadiness()
    r.mark_agent_loaded(True)
    for _ in range(3):
        r.mark_shutting_down()
        r.mark_process_down()
        assert r.is_process_up() is False
        assert r.is_agent_loaded() is False, "重复标记关停后就绪读数应仍为假（仍在关停中）"


# ── 关停顺序 ──────────────────────────────────────────────────


@pytest.mark.anyio
async def test_shutdown_runs_five_steps_in_order():
    """关停按五步顺序执行：标记关停中 → 排空 → 关停钩子 → 停处理器 → 标记下线。

    **这条判据能失败**：任意两步调换即转红。
    """
    log: list[str] = []
    readiness = RuntimeReadiness()

    class _Probe(RuntimeReadiness):
        def mark_shutting_down(self) -> None:
            log.append("mark:shutting_down")
            super().mark_shutting_down()

        def mark_process_down(self) -> None:
            log.append("mark:process_down")
            super().mark_process_down()

    readiness = _Probe()
    handler = _Handler("h1", log)

    async def _inflight() -> None:
        # **排空这一步必须在日志里留下位置**：没有在途任务时排空是空转、不记任何条目，
        # 于是「钩子提到排空之前」这种顺序错误在日志序列上完全不可见——
        # 本判据初版即如此，变异验证抓出它对该调换零反应。
        await asyncio.sleep(0.02)
        log.append("drained:inflight")

    async with runtime_lifespan(
        handlers=(handler,),
        shutdown_hooks=(_hook("s1", log),),
        readiness=readiness,
        drain_grace_s=1.0,
    ) as drain:
        log.append("serving")
        drain.track(asyncio.create_task(_inflight()))

    assert log == [
        "start:h1",
        "serving",
        "mark:shutting_down",
        "drained:inflight",
        "hook:s1",
        "stop:h1",
        "mark:process_down",
    ], f"关停顺序不符：{log}"


@pytest.mark.anyio
async def test_shutdown_hook_failure_does_not_block_the_rest():
    """一个关停钩子失败不影响其余钩子与后续步骤。

    **与初始化阶段相反**：那里失败要中断（资源没准备好就不该对外服务），
    这里失败要继续（尽可能多释放）。因第二个钩子失败就跳过第三个，
    会留下真正的资源泄漏。

    **这条判据能失败**：把关停钩子的异常改为上抛即转红。
    """
    log: list[str] = []
    handler = _Handler("h1", log)
    async with runtime_lifespan(
        handlers=(handler,),
        shutdown_hooks=(
            _hook("s1", log),
            _hook("s2", log, boom=True),
            _hook("s3", log),
        ),
        drain_grace_s=0.1,
    ):
        pass

    assert "hook:s3" in log, f"第二个钩子失败后第三个仍须执行：{log}"
    assert "stop:h1" in log, f"钩子失败不得跳过处理器停止：{log}"


def test_each_lifespan_cycle_runs_the_shutdown_sequence_once() -> None:
    """**每个生命周期各跑一遍关停五步**，不多不少（详设 §4.2.3）。

    ## 上一版把跨周期当成了幂等场景

    上一版拿同一个 `partial` 进出两次，断言「关停钩子恰好跑一次」——
    那把**两个生命周期**当成了**同一次关停被重复触发**。
    按它落地之后，第二个周期启动了处理器却不再停它，实测
    `start 2 次 / stop 1 次`：资源泄漏。
    独立复核 2026-08-18 抓出（第五轮·状态外置 §2.1）。

    ## 详设那条幂等要防的是什么

    §4.2.3 逐字「`run_shutdown_phase` 幂等：关停可能被**信号与应用钩子
    同时触发**」——同一次关停的重复触发。本版关停只有一个触发点
    （宿主生命周期退出时的 `finally`），全仓再无第二处调用这五步，
    故不设标志；加第二条触发路径时必须一并加回。
    """
    log: list[str] = []
    handler = _Handler("h1", log)
    from functools import partial

    lifespan = partial(
        runtime_lifespan,
        handlers=(handler,),
        shutdown_hooks=(_hook("s1", log),),
        readiness=RuntimeReadiness(),
    )

    async def _run() -> None:
        async with lifespan():
            log.append("serve1")
        async with lifespan():
            log.append("serve2")

    asyncio.run(_run())

    assert log.count("hook:s1") == 2, f"两个周期的关停钩子各跑一次：{log}"
    assert log.count("stop:h1") == 2, (
        f"两个周期的处理器各停一次：{log}——"
        "少一次即第二个周期的处理器泄漏"
    )
    assert log.count("start:h1") == log.count("stop:h1"), (
        f"启停不成对：{log}"
    )


@pytest.mark.anyio
async def test_drain_waits_for_inflight_then_yields_loop():
    """排空等在途任务结束，且等待期间**让出事件循环**。

    不让出会阻塞整个事件循环，在途任务本身也就跑不完——排水变成死等。
    """
    log: list[str] = []
    done = asyncio.Event()

    async def _inflight() -> None:
        await asyncio.sleep(0.05)
        log.append("inflight:done")
        done.set()

    async with runtime_lifespan(drain_grace_s=1.0) as drain:
        drain.track(asyncio.create_task(_inflight()))

    assert done.is_set(), "排空应等到在途任务结束"
    assert "inflight:done" in log


@pytest.mark.anyio
async def test_drain_timeout_cancels_and_reports():
    """排空超时后取消剩余任务，并**如实上报**未收束数。

    不上报等于静默丢弃——运维无从知道有多少执行被强停了。
    """
    async def _never() -> None:
        await asyncio.sleep(60)

    async with runtime_lifespan(drain_grace_s=0.05) as drain:
        drain.track(asyncio.create_task(_never()))

    assert drain.timed_out is True, "超时须置标志"
    assert drain.timed_out_count == 1, f"须如实上报未收束数，实得 {drain.timed_out_count}"


def test_stream_drain_waits_before_it_cancels() -> None:
    """流排水**先等、后断、再等**，顺序不可颠倒（详设 §4.2.3）。

    ## 这条守的是本篇唯一一处「以上位文档压过代码权威」的裁定

    详设据 L0 的「Runtime 关闭时先调用 `shutdown()` 进入排水阶段，
    **等待在途执行结束**」，定下「先等后断」，并明确它压过对标实现里
    「直接 cancel」的写法。**而这条裁定在 `streams` 路径上此前零验证物**——
    `_drain_streams` 全仓只有两个调用点，都没有判据钉住它的顺序。
    独立复核 2026-08-18 抓出（第五轮 000b 的 R5-03，跨两轮未纠）。

    ## 三步都要判，不能只判「调过 cancel_all」

    - **先等**：`await_drain(宽限)` 在 `cancel_all()` 之前
    - **收束即返回**：等到了就不取消（取消已收束的流会误伤正常收尾）
    - **后等**：`cancel_all()` 之后还有一个短窗口收束，上游同法
      （`ShutdownPhaseExecutor.java` 的 `cancelAll(); awaitDrain(1000L);`）
    """
    calls: list[str] = []

    class _Streams:
        def __init__(self, *, drains: bool) -> None:
            self._drains = drains

        @staticmethod
        def active_count() -> int:
            return 1

        async def await_drain(self, grace_s: float) -> bool:
            calls.append(f"await_drain({grace_s})")
            return self._drains

        @staticmethod
        def cancel_all() -> int:
            calls.append("cancel_all")
            return 1

    # 一、在宽限内收束：等到了就**不取消**
    calls.clear()
    asyncio.run(_drain_streams(_Streams(drains=True), 5.0))
    assert calls == ["await_drain(5.0)"], (
        f"流在宽限内收束了却仍被取消：{calls}——取消已收束的流会误伤正常收尾"
    )

    # 二、超时未收束：先等 → 再断 → 断后还有一个短窗口
    calls.clear()
    asyncio.run(_drain_streams(_Streams(drains=False), 5.0))
    assert calls[0] == "await_drain(5.0)", f"取消排在等待之前：{calls}"
    assert "cancel_all" in calls, f"超时了却没取消：{calls}"
    assert calls.index("await_drain(5.0)") < calls.index("cancel_all"), (
        f"顺序颠倒：{calls}"
    )
    assert calls[-1].startswith("await_drain") and calls[-1] != "await_drain(5.0)", (
        f"取消之后没有第二个收束窗口：{calls}——"
        "在途流还没收尾，关停钩子就开始关它们依赖的东西"
    )


def test_the_assembled_rest_app_starts_and_stops_handlers_once_per_cycle() -> None:
    """**REST 装配面**每进一次生命周期，处理器各启停一次（详设 §4.2.3）。

    ## 为什么两个装配面各要一条

    同文件 `test_the_assembled_app_starts_and_stops_handlers_once_per_cycle`
    从 `create_a2a_app` 出发。**REST 那一条入口此前没有任何判据**——
    缺陷若在 `create_rest_app` 的 `partial` 绑定里复发，全仓一个都不红，
    而那里的注释当时还在讲已被删掉的 `shutdown_state` 机制。

    独立复核 2026-08-18 抓出（第七轮·状态外置 S-1）：
    **同一个原则在同族入口上没闭合**——上一轮只修了 A2A 那一条。
    """
    from agent_runtime.bootstrap.rest_app import create_rest_app

    log: list[str] = []

    class _Recording(ConformingHandler):
        async def start(self) -> None:
            log.append("start")

        async def stop(self) -> None:
            log.append("stop")

    app = create_rest_app(_Recording())

    async def _run() -> None:
        for _ in range(2):
            async with app.router.lifespan_context(app):
                pass

    asyncio.run(_run())

    assert log == ["start", "stop", "start", "stop"], (
        f"REST 装配面的启停不成对：{log}——"
        "少一次 stop 即第二个周期的处理器泄漏"
    )
