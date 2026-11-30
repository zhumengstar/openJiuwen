# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""关停排水（L2-overview §9.3，承接 L1 physical §5.4）。

## 为什么补这一层

§9.3 把排水写成了四步规格：停止接新 → 宽限内等在途收束（默认 10s，配置项
`runtime.lifecycle.shutdown_timeout_s`）→ 超时取消并**如实上报读数**（`timed_out` / `timed_out_count` + error 日志）→ LIFO 调 `handler.stop()`。
而实现里**关停只有一句 `task.cancel()`**：清扫任务被取消，在途执行与在途 SSE
**硬截断**，`handler.stop()` 从不被调用。

委员会领域席位把它列为 P-5，理由是 §9.1 自陈「在途执行态实例亲和、不做 failover」——
**滚动重启是每次发版必然发生的计划内事件**，无排水等于每次发版静默制造孤儿 Task
与断掉的客户端流。这不是可选的健壮性，是这套亲和架构的必需项。

## 判据一律是行为

不测「有没有 drain 这个函数」（那正是本仓踩过四次的形状），测：宽限内在途执行**真的被
等到完成**、超时**真的被取消且读数如实上报而非静默丢**、`handler.stop()` **真的按
LIFO 被调到**、以及默认宽限值与配置项**真的生效**。
"""
from __future__ import annotations

import asyncio
import gc
import math

import pytest

from agent_runtime.bootstrap.lifespan import DEFAULT_DRAIN_GRACE_S, runtime_lifespan
from agent_runtime.tests.doubles import ConformingHandler


class _Handler(ConformingHandler):
    """记录 stop 调用顺序与次数的替身。"""

    def __init__(self, name: str, log: list[str], stop_delay: float = 0.0) -> None:
        super().__init__()   # 基类的调用痕迹表要初始化
        self.name, self._log, self._delay = name, log, stop_delay
        self.stopped = 0

    async def stop(self) -> None:
        if self._delay:
            await asyncio.sleep(self._delay)
        self.stopped += 1
        self._log.append(self.name)


class _InFlight:
    """一个在途执行：`done` 表示它自己跑完了；`cancelled` 表示被取消。"""

    def __init__(self, duration: float) -> None:
        self.duration, self.done, self.cancelled = duration, False, False

    async def run(self) -> None:
        try:
            await asyncio.sleep(self.duration)
            self.done = True
        except asyncio.CancelledError:
            self.cancelled = True
            raise


@pytest.mark.asyncio
async def test_in_flight_finishes_within_grace_is_awaited_not_cancelled():
    """宽限内能收束的在途执行必须被**等到完成**，不得一律 cancel。

    §9.3 ②「在途 asyncio Task（执行中 stream_query）：await 完成」。
    现状是关停即 `task.cancel()`，这条会红。
    """
    work = _InFlight(0.02)
    async with runtime_lifespan(drain_grace_s=1.0) as rt:
        rt.track(asyncio.create_task(work.run()))
    assert work.done and not work.cancelled, "宽限内可收束的在途执行被硬截断了"


@pytest.mark.asyncio
async def test_in_flight_exceeding_grace_is_cancelled_and_reported():
    """超出宽限的在途执行必须被取消，且**如实上报**——不静默丢。

    §9.3 ③「超时未收束：取消剩余 asyncio Task，并**如实上报**（`timed_out` 标志 +
    `timed_out_count` 计数 + error 级日志）」。

    **本段引文被改正过（2026-07-27 第三轮改动复核抓出，此前三轮点名未改）**：原文引作
    「对客户端下发确定性 error 帧」与「不承诺」行的「在途 Task 落 FAILED」——**两处都已撤回**，
    且后者与出处意思相反：`L2-overview` 的「不承诺」行现在说的正是**不承诺**把在途 Task 写成
    FAILED、不承诺补推 error 帧（上游 Java 版 L1 physical.md §5.4（`:290`）亦只承诺 shutdownNow() 强停）。
    断言本体一直只查 `timed_out` / `timed_out_count`，故未假绿；错的是这段自述。
    """
    slow = _InFlight(5.0)
    async with runtime_lifespan(drain_grace_s=0.05) as rt:
        rt.track(asyncio.create_task(slow.run()))
    assert slow.cancelled and not slow.done
    assert rt.timed_out, "超时未被记录——静默丢弃正是 §9.3 要防的"
    assert rt.timed_out_count == 1


@pytest.mark.asyncio
async def test_handlers_stopped_in_lifo_order():
    """§9.3 ④「调各 handler.stop()（LIFO）」——注册顺序的逆序。

    LIFO 不是风格问题：后注册的 handler 可能依赖先注册的资源（连接池、session），
    先停后者会让前者的 stop 落在已失效的依赖上。
    """
    log: list[str] = []
    hs = [_Handler("a", log), _Handler("b", log), _Handler("c", log)]
    async with runtime_lifespan(handlers=hs, drain_grace_s=1.0):
        pass
    assert log == ["c", "b", "a"], f"stop 顺序不是 LIFO：{log}"
    assert all(h.stopped == 1 for h in hs), "有 handler 未被 stop 或被重复 stop"


@pytest.mark.asyncio
async def test_handler_stop_failure_does_not_block_the_rest():
    """一个 handler 的 stop 抛异常，不得让其余 handler 停不掉。

    与清扫循环那条同源：单点失败打死整条关停链，比"这一个没停干净"严重得多。
    """
    log: list[str] = []

    class _Bad(_Handler):
        async def stop(self) -> None:
            raise RuntimeError("stop 失败")

    hs = [_Handler("a", log), _Bad("bad", log), _Handler("c", log)]
    async with runtime_lifespan(handlers=hs, drain_grace_s=1.0):
        pass
    assert log == ["c", "a"], f"异常阻断了其余 handler 的 stop：{log}"


@pytest.mark.asyncio
async def test_default_grace_matches_the_settled_value():
    """默认宽限期 = 30 秒 —— 锁的是**已裁定的规格值本身**。

    取 30 而非上位写的 10，是门禁 T1 的裁定结果（上位内部不一致时遵从对标实现，
    其生命周期配置为 30000 毫秒）；总体设计 §9.3 表与宿主义务 H-LIFE-3 均已按 30 秒落地。

    改小则排水形同虚设。改大方向的风险不在这里防——宿主义务 H-LIFE-3 要求
    K8s 的 `terminationGracePeriodSeconds` 不小于此值，那是宿主的责任。

    **这条判据此前锁的是 10.0**，与裁定和详设都对不上：代码停在旧值而文档已更新，
    判据反过来把旧值钉死，使这处偏离在门禁上完全不显形。
    """
    # 浮点判等用 `math.isclose`：G.TYP.02 不允许直接 `==`。
    assert math.isclose(DEFAULT_DRAIN_GRACE_S, 30.0)


@pytest.mark.asyncio
async def test_no_in_flight_shuts_down_immediately():
    """无在途时不得空等满宽限——否则每次发版都白白多花一个宽限期。"""
    loop = asyncio.get_running_loop()
    t0 = loop.time()
    async with runtime_lifespan(drain_grace_s=5.0):
        pass
    assert loop.time() - t0 < 1.0, "无在途却等满了宽限期"


def _capture_loop_errors(loop: asyncio.AbstractEventLoop, errors: list) -> None:
    """把循环异常处理器的消息收进 `errors`，替掉默认处理器（否则消息只进日志，判据读不到）。"""

    def _capture(_loop: asyncio.AbstractEventLoop, context: dict) -> None:
        errors.append(context.get("message"))

    loop.set_exception_handler(_capture)


def _never_retrieved(errors: list) -> list:
    return [m for m in errors if isinstance(m, str) and "never retrieved" in m]


@pytest.mark.asyncio
async def test_exception_raised_in_post_cancel_cleanup_is_retrieved():
    """被排水取消的任务在取消后的清理里抛出：结局要取回，循环不得报「Task exception was never retrieved」。

    镜像检视 2026-10-27 复现（`probe_lifecycle.py` 第二场景）：任务吞掉取消、再等 0.01 秒抛出——在取消后的等待
    窗口内结束，排水 `asyncio.wait` 等到了它但**不取结局**，任务析构时异常无人取回、进了循环异常处理器。
    期望值手写：排水收束、`gc.collect()` 之后，循环异常处理器零条消息；`events` 证明任务确实走了抛出的分支
    （不然是空心绿）。
    """
    errors: list = []
    events: list = []
    ended = asyncio.Event()
    _capture_loop_errors(asyncio.get_running_loop(), errors)

    async def _cleanup_then_fail() -> None:
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            await asyncio.sleep(0.01)
            events.append("raised")
            raise RuntimeError("REVIEW_CLEANUP_FAILURE") from None
        finally:
            ended.set()  # 只报「我结束了」；不 await 任务本身——await 会把异常取回，判据就假绿了

    async with runtime_lifespan(drain_grace_s=0.001) as rt:
        rt.track(asyncio.create_task(_cleanup_then_fail()))
        await asyncio.sleep(0)

    await ended.wait()
    await asyncio.sleep(0)
    gc.collect()
    assert events == ["raised"], "任务没走取消后抛出的分支，判据落到了空心上"
    assert _never_retrieved(errors) == [], f"循环异常处理器收到未取回的异常：{errors}"


@pytest.mark.asyncio
async def test_exception_raised_after_the_cancel_settle_window_is_retrieved():
    """放弃等待、在取消后的等待窗口之外才结束并抛出的任务，结局同样要取回，循环同样不报。

    排水取消后只等一个短窗口（`lifespan._CANCEL_SETTLE_S`，1 秒）就继续关停；本任务的清理等 1.2 秒才抛出，
    落在窗口外——关停照常走完，任务之后才结束。镜像检视 2026-10-27：放弃等待不等于可以不取回结局。
    期望值手写：`gc.collect()` 之后循环异常处理器零条消息；`events` 证明任务确实抛出了。
    """
    errors: list = []
    events: list = []
    ended = asyncio.Event()
    _capture_loop_errors(asyncio.get_running_loop(), errors)

    async def _late_cleanup_then_fail() -> None:
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            await asyncio.sleep(1.2)  # 超出 1 秒的取消后等待窗口（lifespan._CANCEL_SETTLE_S）
            events.append("raised")
            raise RuntimeError("REVIEW_CLEANUP_LATE") from None
        finally:
            ended.set()

    async with runtime_lifespan(drain_grace_s=0.001) as rt:
        rt.track(asyncio.create_task(_late_cleanup_then_fail()))
        await asyncio.sleep(0)

    await ended.wait()
    await asyncio.sleep(0)
    gc.collect()
    assert events == ["raised"], "任务没走取消后抛出的分支，判据落到了空心上"
    assert _never_retrieved(errors) == [], f"循环异常处理器收到未取回的异常：{errors}"
