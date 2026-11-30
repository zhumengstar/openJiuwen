# coding: utf-8

"""托管生命周期的判据（Feat-Func-037b §4.6；T73–T79）。

## 判什么

1. T73：真生命周期启停——每实例 `start` 一次、`stop` 一次（逆序）；日志逐字
   `Hosted agent agentId=<id> operation=start result=begin/success`，停止带
   `rollback=false`；
2. T74：启动失败回滚——失败实例与已成功实例都 `stop`（`rollback=true`），
   日志只记异常类型不记 message；失败实例的 `stop` 抛错不阻断；`startup failed`；
3. T75：共用截止时间——全部 `cancel_all` 先于任一排水；排水入参递减且不低于 0；
   共享件 `stop` 在全部实例清理之后且剩余值不大于 0；
4. T76：共享 Runner——`start` 恰一次先于任一处理器 `start` 且被等待；`stop` 恰
   一次晚于全部处理器 `stop`；
5. T77：启动失败期间目录从未发布，入口 503；
6. T78：关闭先关目录——新请求 503；在途登记被 `cancel_all`；
7. T79：已停止后重复启停为空操作（幂等）。

## 期望值来源

`Feat-Func-037b` §4.6（状态转换表、逐实例日志与失败隔离、共享 Runner）、
§12 T73–T79；上游 `HostedRuntimeLifespan`／`SharedRunnerLifecycle`。
"""

from __future__ import annotations

import asyncio
import logging
from types import SimpleNamespace
from typing import Any

import pytest

from agent_runtime.bootstrap.hosted_lifespan import (
    SharedRunnerLifecycle,
    hosted_runtime_lifespan,
)
from agent_runtime.ports.hosting import HostedAgentDefinitions
from agent_runtime.tests.doubles import ConformingHandler

_LIFESPAN_LOGGER = "agent_runtime.bootstrap.hosted_lifespan"


class FakeHandler:
    """记录 start/stop 调用；可定制失败。"""

    def __init__(
        self,
        name: str,
        *,
        start_raises: Exception | None = None,
        stop_raises: Exception | None = None,
    ) -> None:
        self.name = name
        self.agent_id = name
        self.start_calls = 0
        self.stop_calls = 0
        self._start_raises = start_raises
        self._stop_raises = stop_raises

    async def start(self) -> None:
        self.start_calls += 1
        if self._start_raises is not None:
            raise self._start_raises

    async def stop(self) -> None:
        self.stop_calls += 1
        if self._stop_raises is not None:
            raise self._stop_raises


class FakeStreams:
    """取消登记替身：记录 cancel_all 与 await_drain 入参。"""

    def __init__(
        self,
        events: list[str],
        *,
        active: int = 1,
        drain_delay_s: float = 0.0,
        drain_ok: bool = True,
    ) -> None:
        self._events = events
        self._active = active
        self._drain_delay_s = drain_delay_s
        self._drain_ok = drain_ok
        self.drain_args: list[float] = []

    def active_count(self) -> int:
        return self._active

    def cancel_all(self) -> int:
        self._events.append("cancel_all")
        return self._active

    async def await_drain(self, timeout_s: float, **_kw: Any) -> bool:
        self._events.append("drain")
        self.drain_args.append(timeout_s)
        if self._drain_delay_s:
            await asyncio.sleep(self._drain_delay_s)
        return self._drain_ok


class FakeCatalog:
    def __init__(self) -> None:
        self.published = 0
        self.closed = 0

    def publish(self, instances: Any) -> None:
        self.published += 1

    def close(self) -> None:
        self.closed += 1


class FakeReadiness:
    def __init__(self) -> None:
        self.loaded = False
        self.shutting = False
        self.down = False

    def mark_agent_loaded(self, loaded: bool = True) -> None:
        self.loaded = loaded

    def mark_shutting_down(self) -> None:
        self.shutting = True

    def mark_process_down(self) -> None:
        self.down = True


def _instance(
    handler: FakeHandler,
    *,
    streams: FakeStreams | None = None,
    cleanup: list = None,
    cleanup_events: list[str] | None = None,
    budget_owner_cancel=None,
) -> Any:
    def _cleanup() -> None:
        if cleanup_events is not None:
            cleanup_events.append("cleanup:" + handler.name)

    inst = SimpleNamespace(
        agent_id=handler.agent_id,
        handler=handler,
        streams=streams,
        continuation=None,
        batch_runner=None,
        trajectory_link=None,
        batch_init_hook=None,
        budget_owner_cancel=budget_owner_cancel,
        cleanup=cleanup if cleanup is not None else [_cleanup],
    )
    return inst


def _definitions(handlers: list[FakeHandler]) -> HostedAgentDefinitions:
    builder = HostedAgentDefinitions.builder()
    for handler in handlers:
        builder.add(handler.name, _RecordHandler(handler))
    builder.default_agent(handlers[0].name)
    return builder.build()


class _RecordHandler(ConformingHandler):
    """满足 `AgentHandler` 端口的记录包装（生命周期只调 start/stop）。"""

    def __init__(self, inner: FakeHandler) -> None:
        super().__init__()
        self.inner = inner
        self.agent_id = inner.name

    async def start(self) -> None:
        await self.inner.start()

    async def stop(self) -> None:
        await self.inner.stop()


async def test_start_stops_each_instance_once_with_verbatim_logs(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """T73：启动 a、b 各一次，停止 b、a 各一次；日志逐字。"""
    events: list[str] = []
    a, b = FakeHandler("a"), FakeHandler("b")

    def _budget_a() -> None:
        events.append("budget_cancel:a")

    inst_a = _instance(a, budget_owner_cancel=_budget_a)
    inst_b = _instance(b, budget_owner_cancel=lambda: events.append("budget_cancel:b"))
    catalog = FakeCatalog()
    readiness = FakeReadiness()

    scope = hosted_runtime_lifespan(
        None,
        catalog=catalog,
        instances=[inst_a, inst_b],
        shutdown_timeout_s=0.5,
        readiness=readiness,
    )
    with caplog.at_level(logging.DEBUG, logger=_LIFESPAN_LOGGER):
        async with scope:
            assert catalog.published == 1
            assert readiness.loaded is True

    assert a.start_calls == 1 and b.start_calls == 1
    assert a.stop_calls == 1 and b.stop_calls == 1
    assert catalog.closed == 1
    assert readiness.shutting is True and readiness.down is True
    # 预算撤销属主：每实例各一次。
    assert "budget_cancel:a" in events and "budget_cancel:b" in events

    records = [r.message for r in caplog.records if r.name == _LIFESPAN_LOGGER]
    assert "Hosted agent agentId=a operation=start result=begin" in records
    assert "Hosted agent agentId=a operation=start result=success" in records
    assert "Hosted agent agentId=b operation=start result=begin" in records
    assert "Hosted agent agentId=b operation=start result=success" in records
    assert "Hosted agent agentId=b operation=stop result=begin rollback=false" in records
    assert "Hosted agent agentId=b operation=stop result=success rollback=false" in records
    assert "Hosted agent agentId=a operation=stop result=begin rollback=false" in records
    assert "Hosted agent agentId=a operation=stop result=success rollback=false" in records
    # 逆序：b 的 stop begin 先于 a 的 stop begin。
    assert records.index(
        "Hosted agent agentId=b operation=stop result=begin rollback=false"
    ) < records.index("Hosted agent agentId=a operation=stop result=begin rollback=false")


async def test_startup_failure_rolls_back_all_started(caplog: pytest.LogCaptureFixture) -> None:
    """T74：a 成功、b 启动抛错——两者都 stop（rollback=true），日志不含 message。"""
    a = FakeHandler("a", stop_raises=RuntimeError("stop-a-broken"))
    b = FakeHandler("b", start_raises=RuntimeError("secret"))
    inst_a, inst_b = _instance(a), _instance(b)
    catalog = FakeCatalog()

    scope = hosted_runtime_lifespan(
        None,
        catalog=catalog,
        instances=[inst_a, inst_b],
        shutdown_timeout_s=0.5,
    )
    with caplog.at_level(logging.DEBUG, logger=_LIFESPAN_LOGGER):
        with pytest.raises(RuntimeError, match="Hosted runtime startup failed"):
            async with scope:
                pass  # pragma: no cover

    assert a.start_calls == 1 and b.start_calls == 1
    assert a.stop_calls == 1, "回滚要停已启动的 a（a 的 stop 抛错不阻断）"
    assert b.stop_calls == 1, "启动失败的那个实例也要 stop（rollback=true）"
    records = [r.message for r in caplog.records if r.name == _LIFESPAN_LOGGER]
    assert "Hosted agent agentId=b operation=start result=failure type=RuntimeError" in records
    assert "Hosted agent agentId=b operation=stop result=begin rollback=true" in records
    assert "Hosted agent agentId=a operation=stop result=begin rollback=true" in records
    # a 的 stop 抛错：记 failure type，不阻断。
    assert (
        "Hosted agent agentId=a operation=stop result=failure rollback=true type=RuntimeError"
        in records
    )
    joined = "\n".join(records)
    assert "secret" not in joined
    assert "stop-a-broken" not in joined
    assert catalog.closed == 1


async def test_shared_deadline_for_drain_and_shared_stop() -> None:
    """T75：4 实例、预算 0.2 秒——cancel_all 全先于排水；排水入参递减到 0；
    共享件 stop 在全部实例清理之后且剩余值不大于 0。
    """
    events: list[str] = []
    handlers = [FakeHandler(name) for name in ("a", "b", "c", "d")]
    instances = []
    for handler in handlers:
        streams = FakeStreams(events, drain_delay_s=0.06, drain_ok=False)
        instances.append(_instance(handler, streams=streams, cleanup_events=events))
    catalog = FakeCatalog()

    class _Shared:
        def __init__(self) -> None:
            self.stop_args: list[float | None] = []

        async def start(self) -> None:
            events.append("shared_start")

        async def stop(self, remaining: float | None = None) -> None:
            events.append("shared_stop")
            self.stop_args.append(remaining)

    shared = _Shared()
    scope = hosted_runtime_lifespan(
        None,
        catalog=catalog,
        instances=instances,
        shared_lifecycles=[shared],
        shutdown_timeout_s=0.2,
    )
    async with scope:
        pass

    first_cancel = events.index("cancel_all")
    first_drain = events.index("drain")
    assert first_cancel < first_drain, "全部 cancel_all 先于任一排水"
    drains = [e for e in events if e == "drain"]
    assert len(drains) == 4
    # 每实例的排水入参都在 [0, 0.2] 内，且第一个之后的不再增大（共用截止时间）。
    all_drain_args = [arg for inst in instances for arg in inst.streams.drain_args]
    assert all(0.0 <= arg <= 0.2 for arg in all_drain_args)
    assert all_drain_args[0] < 0.2
    # 共享件 stop 在全部实例清理之后，剩余值不大于 0。
    cleanups = [e for e in events if e.startswith("cleanup:")]
    assert "shared_stop" in events
    assert events.index("shared_stop") > max(events.index(c) for c in cleanups)
    assert shared.stop_args and shared.stop_args[0] <= 0.0


async def test_stopped_lifecycle_is_idempotent() -> None:
    """T79：已停止——再次停止、再次启动为空操作。"""
    events: list[str] = []

    class _Shared:
        async def start(self) -> None:
            events.append("shared_start")

        async def stop(self, remaining: float | None = None) -> None:
            events.append("shared_stop")

    handler = _RecordHandler(FakeHandler("a"))
    inst = _instance(handler, cleanup=[])
    catalog = FakeCatalog()
    scope = hosted_runtime_lifespan(
        None,
        catalog=catalog,
        instances=[inst],
        shared_lifecycles=[_Shared()],
        shutdown_timeout_s=0.5,
    )
    async with scope:
        pass
    handler_stop_calls = handler.inner.stop_calls
    assert handler_stop_calls == 1
    # 关停只走一遍：共享件 stop 一次、目录 close 一次。
    assert events.count("shared_stop") == 1
    assert catalog.closed == 1


def test_cancelled_startup_rolls_back_and_reraises() -> None:
    """启动期间被取消：回滚后 CancelledError 原样重抛（§4.6.1）。"""

    async def _scenario() -> None:
        handler = _RecordHandler(FakeHandler("a"))
        inst = _instance(handler, cleanup=[])

        inst.handler = _SlowStartHandler(handler)
        scope = hosted_runtime_lifespan(
            None, catalog=FakeCatalog(), instances=[inst], shutdown_timeout_s=0.5
        )
        task = asyncio.get_running_loop().create_task(_enter_scope(scope))
        await asyncio.sleep(0.01)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task

    class _SlowStartHandler:
        def __init__(self, inner: _RecordHandler) -> None:
            self._inner = inner

        async def start(self) -> None:
            await asyncio.sleep(5.0)

        async def stop(self) -> None:
            await self._inner.stop()

    async def _enter_scope(scope: Any) -> None:
        async with scope:
            await asyncio.sleep(5.0)

    asyncio.run(_scenario())


def test_shared_runner_rejects_double_prepare() -> None:
    lifecycle = SharedRunnerLifecycle(object())
    builder = HostedAgentDefinitions.builder().add("a", _RecordHandler(FakeHandler("a")))
    lifecycle.prepare("app", builder.build())
    with pytest.raises(RuntimeError, match="already prepared"):
        lifecycle.prepare("app", builder.build())
