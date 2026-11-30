# coding: utf-8

"""关停两处对齐上游 `ShutdownPhaseExecutor`（独立检视 2026-10-26，ITER-4-SLIM 全量检视）。

- 在途执行取消之后只等一个短窗口（上游 `awaitDrain(1000L)`，返回值不看），吞掉取消、继续等待的任务
  不得让整条关停停住：关停钩子、处理器停止、进程下线照常执行；
- 关停钩子按注册的逆序执行（上游执行前 `Collections.reverse(shutdownHooks)`）。

期望值手写：宽限 0.01 秒、取消后的短窗口 1 秒，整条关停应在数秒内完成；两个钩子注册为甲、乙，执行为乙、甲。
"""
from __future__ import annotations

import asyncio
import threading
import time

import pytest

from agent_runtime.bootstrap.lifespan import runtime_lifespan


class _Readiness:
    def __init__(self) -> None:
        self.events: list[str] = []

    def mark_agent_loaded(self, loaded: bool) -> None:
        self.events.append(f"loaded:{loaded}")

    def mark_shutting_down(self) -> None:
        self.events.append("shutting_down")

    def mark_process_down(self) -> None:
        self.events.append("process_down")


def test_a_task_that_ignores_cancellation_does_not_hang_shutdown() -> None:
    """在途任务收到取消后吞掉它、等一个永不到来的事件：关停仍在短窗口后继续，钩子与进程下线照常执行。"""
    readiness = _Readiness()
    hooks_run: list[str] = []

    async def _hook() -> None:
        hooks_run.append("hook")

    async def _stubborn(release: asyncio.Event) -> None:
        while True:
            try:
                await release.wait()
                return
            except asyncio.CancelledError:
                continue  # 吞掉取消，继续等

    async def _run() -> float:
        release = asyncio.Event()
        started = time.monotonic()
        async with runtime_lifespan(drain_grace_s=0.01, shutdown_hooks=(_hook,), readiness=readiness) as drain:
            drain.track(asyncio.get_running_loop().create_task(_stubborn(release)))
            await asyncio.sleep(0)
        elapsed = time.monotonic() - started
        release.set()
        await asyncio.sleep(0)
        return elapsed

    #: 在守护线程里跑、限时等：关停若真的停在排水里，判据要转红而不是跟着挂住（变异验证要能跑完）。
    result: list[float] = []
    worker = threading.Thread(target=lambda: result.append(asyncio.run(_run())), daemon=True)
    worker.start()
    worker.join(timeout=10.0)
    assert not worker.is_alive(), "关停 10 秒仍未结束：取消之后在无期限等待吞掉取消的任务"
    elapsed = result[0]
    assert hooks_run == ["hook"], f"关停停在排水里，钩子没有执行：{hooks_run}"
    assert readiness.events[-1] == "process_down", f"进程下线没有标记：{readiness.events}"
    assert elapsed < 5.0, f"关停应在宽限加短窗口后继续，实耗 {elapsed:.2f} 秒"


def test_shutdown_hooks_run_in_reverse_registration_order() -> None:
    """注册为甲、乙，执行为乙、甲；中间一个抛出不挡其余。"""
    order: list[str] = []

    async def _first() -> None:
        order.append("first")

    async def _boom() -> None:
        order.append("boom")
        raise RuntimeError("故障注入")

    async def _second() -> None:
        order.append("second")

    async def _run() -> None:
        async with runtime_lifespan(shutdown_hooks=(_first, _boom, _second), readiness=_Readiness()):
            pass

    asyncio.run(_run())
    assert order == ["second", "boom", "first"], f"关停钩子应按注册逆序执行：{order}"


class _AuditStore:
    """宿主持有的存储：关停钩子关它，之后再写即失败（同真实客户端关闭后的行为）。"""

    def __init__(self) -> None:
        self.closed = False
        self.events: list[str] = []
        self.records: list[dict] = []

    async def aclose(self) -> None:
        self.events.append("store.close")
        self.closed = True

    async def save(self) -> None:
        self.events.append("write-after-close" if self.closed else "write")
        if self.closed:
            raise RuntimeError("client is closed")
        self.records.append({"audit": "probe"})


def _factory_app(kind: str, store: _AuditStore, link):  # noqa: ANN001, ANN202
    from agent_runtime.tests.doubles import ConformingHandler

    if kind == "rest":
        from agent_runtime.bootstrap.rest_app import create_rest_app

        return create_rest_app(ConformingHandler(), trajectory_link=link, shutdown_hooks=(store.aclose,))
    from agent_runtime.bootstrap.a2a_app import create_a2a_app

    return create_a2a_app(ConformingHandler(), name="probe", trajectory_link=link, shutdown_hooks=(store.aclose,))


@pytest.mark.parametrize("kind", ["rest", "a2a"])
def test_internal_flush_runs_before_the_hosts_store_is_closed(kind: str) -> None:
    """关停钩子逆序执行后，组装处要按「被依赖的先注册」排：宿主钩子（关存储）注册在最前、最后执行，
    轨迹批二的刷空在它之前跑完——退出前排进队列的审计写入要落到存储里。

    期望值手写：事件序列为「批二收尾 → 写入 → 关存储」，落盘一条。检视 2026-10-27 在两版树上实测：
    基准为此序列，组装顺序没跟着调时为「关存储 → 批二收尾 → 关闭后写入」、落盘为空。
    """
    from types import SimpleNamespace

    from agent_runtime.adapters.outbound.trajectory.writer import AsyncTrajectoryWriter

    store = _AuditStore()
    writer = AsyncTrajectoryWriter(store)

    async def _stop() -> None:
        store.events.append("link.stop")
        await writer.stop()

    def _noop(*_args, **_kwargs) -> None:
        return None

    #: A2A 装配另读审计上报面、任务存储装饰与传播索引；这里只验关停次序，给最小形态。
    link = SimpleNamespace(
        start=writer.start, stop=_stop, identity_lookup=None, index=None, store=None,
        decorate_task_store=lambda task_store: task_store,
        audit=SimpleNamespace(record_tool_call=_noop, record_security_decision=_noop),
    )
    app = _factory_app(kind, store, link)

    async def _run() -> None:
        async with app.router.lifespan_context(app):
            writer.enqueue(store.save)

    asyncio.run(_run())
    assert store.events == ["link.stop", "write", "store.close"], f"{kind}：关停次序不对：{store.events}"
    assert store.records == [{"audit": "probe"}], f"{kind}：退出前排入的审计写入没落盘：{store.records}"
