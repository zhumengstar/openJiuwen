# coding: utf-8

"""生命周期接线的判据（Feat-Func-000b §4.2、Feat-Func-002b §4.3）。

这组判据防的是一类**静默断开**：契约声明了某个方法由组合根调用，而组合根从不调它。
代码能跑、单测能绿、E2E 也能过——因为那些路径都不经过启动与关停。

三处曾经断开的接线：

1. `handler.start()` 全程无调用点——「启动/就绪」是纸面承诺
2. 关停排水看的是生命周期模块自己的任务集合，而真正的在途执行登记在编排层，两者从未接上
3. 自定义 REST 入口的组合根根本没挂生命周期——那条路径上启动与关停一件事都不做

**每条判据都写明了怎样会失败**，否则它们会退化成「跑一遍没报错」。
"""
from __future__ import annotations

import asyncio

from agent_runtime.application.active_streams import ActiveStreamRegistry

# ── 二 · 排水看的是编排层真正登记在途流的那张表 ──────────────────


def test_registry_drains_when_empty():
    async def _run():
        reg = ActiveStreamRegistry()
        return await reg.await_drain(0.5)
    assert asyncio.run(_run()) is True


def test_registry_reports_not_drained_on_timeout():
    """有未注销的句柄时排水必须超时返回假——**它不能假装排空了**。"""
    async def _run():
        reg = ActiveStreamRegistry()
        reg.register("stuck")           # 登记后不注销，模拟卡住的在途流
        return await reg.await_drain(0.15)
    assert asyncio.run(_run()) is False


def test_registry_drain_does_not_cancel_within_grace():
    """宽限期内**只等不断**——中断在途执行会把优雅关停变成立即强停。

    **这条判据能失败**：让 await_drain 在超时时顺手 cancel_all 立刻转红。
    """
    async def _run():
        reg = ActiveStreamRegistry()
        handle = reg.register("c1")
        await reg.await_drain(0.1)      # 必然超时
        return handle.cancelled
    assert asyncio.run(_run()) is False, "排水在宽限期内取消了在途流"


def test_cancel_all_places_every_handle():
    async def _run():
        reg = ActiveStreamRegistry()
        h1, h2 = reg.register("a"), reg.register("b")
        n = reg.cancel_all()
        return n, h1.cancelled, h2.cancelled
    n, c1, c2 = asyncio.run(_run())
    assert (n, c1, c2) == (2, True, True)


# ── 三 · 登记与注销的正确性 ──────────────────────────────────────


def test_unregister_only_removes_own_handle():
    """注销只摘自己，不影响同会话的兄弟句柄。"""
    reg = ActiveStreamRegistry()
    h1 = reg.register("same")
    h2 = reg.register("same")
    reg.unregister(h1)
    assert reg.active_count() == 1
    reg.cancel("same")
    assert h2.cancelled is True
    assert h1.cancelled is False, "已注销的句柄不该再被取消影响"


def test_unregister_is_idempotent():
    """收尾路径可能被走两次（正常结束 + 异常清理），重复注销必须是空操作。"""
    reg = ActiveStreamRegistry()
    h = reg.register("c")
    reg.unregister(h)
    reg.unregister(h)
    assert reg.active_count() == 0


def test_cancel_unknown_conversation_is_noop():
    """取消一个不存在的会话返回 0 且不抛——调用方可能在执行结束后才发来取消。"""
    assert ActiveStreamRegistry().cancel("never-existed") == 0


def test_registry_is_not_externalizable():
    """登记表不得提供任何外置入口。

    上位明写不把流取消句柄迁入外部存储；句柄引用的是本进程内的执行，
    外置副本对其他副本没有意义。

    **这条判据能失败**：给登记表加一个接受存储契约的构造参数或序列化方法立刻转红。
    """
    import inspect

    params = set(inspect.signature(ActiveStreamRegistry.__init__).parameters)
    assert not (params & {"store", "cache", "redis", "client", "repository"})
    exported = {m for m in dir(ActiveStreamRegistry) if not m.startswith("_")}
    assert not (exported & {"dump", "serialize", "to_redis", "persist", "restore"})
