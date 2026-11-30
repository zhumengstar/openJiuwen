# coding: utf-8

"""降级启动时装载态必须为假（宿主义务 H-LIFE-1B）。

## 它守的是什么

初始化钩子失败、而快速失败开关为假时，runtime **降级启动**：进程起来了，
但那个钩子准备的资源不可用。宿主义务 H-LIFE-1B 的后果栏逐字写着
「降级启动时『进程活着但不接活』这一状态外部不可观测」——
**这条义务的全部意义就建立在「装载态会置假」之上**。

## 失守的形态

装载态无条件置真时，宿主的就绪探测返回真，编排系统于是把流量继续打进来，
而那些流量会撞上一个资源不可用的 Agent。**没有任何告警**：
进程活着、探测通过、日志里只有一条几小时前的 error。

## 上游同法

`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/`
`com/openjiuwen/service/app/lifecycle/InitPhaseExecutor.java:53-72` 三处分别置值：
处理器为空置假、装载成功置真、装载失败置假并告警。
本 runtime 此前只有一处无条件置真，`mark_agent_loaded(False)` 全仓零生产调用点。
"""
from __future__ import annotations

import asyncio
from typing import Any

import pytest

from agent_runtime.bootstrap.lifespan import runtime_lifespan
from agent_runtime.bootstrap.readiness import RuntimeReadiness
from agent_runtime.tests.doubles import ConformingHandler


async def _loaded_during_lifespan(**kwargs: Any) -> bool:
    """跑一遍生命周期，返回**启动完成那一刻**的装载态。

    **必须在块内读**：关停段会把装载态置回假（进程要下线了），
    块外读到的永远是假——那样「降级启动装载态为假」这条判据恒真，
    而它本该在无条件置真时红。
    """
    readiness = RuntimeReadiness()
    async with runtime_lifespan(None, readiness=readiness, **kwargs):
        return readiness.is_agent_loaded()


def test_a_failed_init_hook_leaves_the_agent_unloaded() -> None:
    """初始化钩子失败、降级启动 → **装载态为假**（H-LIFE-1B）。

    降级启动的意思是「进程活着但不接活」。装载态仍为真时，
    宿主探测通过、编排系统把流量打进来，而那些流量会撞上不可用的资源——
    **没有任何告警**：进程活着、探测通过、日志里只有一条几小时前的 error。
    """

    async def _boom() -> None:
        raise RuntimeError("这个钩子准备的资源起不来")

    loaded = asyncio.run(
        _loaded_during_lifespan(
            handlers=(ConformingHandler(),),
            init_hooks=(_boom,),
            init_fail_fast=False,
        )
    )
    assert loaded is False, (
        "降级启动之后装载态仍为真——宿主探测会通过，流量继续打进一个资源不可用的 Agent"
    )


def test_no_handler_leaves_the_agent_unloaded() -> None:
    """一个处理器都没有 → 装载态为假。

    上游同法（`InitPhaseExecutor.java:53-54`：`if (handler == null)` 即置假）。
    没有处理器时 runtime 接不了任何活，报就绪等于骗编排系统。
    """
    loaded = asyncio.run(_loaded_during_lifespan(handlers=()))
    assert loaded is False, (
        "没有任何处理器却报装载成功"
    )


def test_a_clean_start_marks_the_agent_loaded() -> None:
    """一切正常时装载态为真——**降级的判定不能把正常启动也拖下水**。

    只测「失败时为假」而不测「成功时为真」的话，把置真那一行整个删掉
    同样能让前两条绿，而 runtime 从此永远报未装载。
    """

    async def _ok() -> None:
        return None

    loaded = asyncio.run(
        _loaded_during_lifespan(
            handlers=(ConformingHandler(),),
            init_hooks=(_ok,),
            init_fail_fast=False,
        )
    )
    assert loaded is True, "正常启动却报未装载"


def test_fail_fast_still_raises() -> None:
    """快速失败开关为真时照旧抛出——本条改动不吞异常。"""

    async def _boom() -> None:
        raise RuntimeError("起不来")

    with pytest.raises(RuntimeError):
        asyncio.run(
            _loaded_during_lifespan(
                handlers=(ConformingHandler(),),
                init_hooks=(_boom,),
                init_fail_fast=True,
            )
        )


def test_a_host_marked_shutdown_still_runs_the_full_shutdown() -> None:
    """宿主先标记关停中，关停流程**照样跑完五步**（详设 §4.2.3）。

    宿主义务 H-LIFE-2 要宿主先让就绪探针翻假、再进排水——照做即触发这条路径。

    **两个标志是两个东西**，详设逐字写着不可合并：

    | 标志 | 谁置 | 表示什么 |
    |---|---|---|
    | 编排器的已关停标志 | 关停流程自己，进入即置位 | 这套流程跑过了 |
    | 就绪状态的关停中标志 | 宿主或关停流程 | 对外不再接活 |

    合并之后「外部标记了关停中」会被误判成「关停流程已跑过」——
    于是标记关停、排水、关停钩子、处理器停止、进程下线**五步全部静默跳过**。
    不报错、不告警，只是那些资源没被释放。

    独立复核 2026-08-18 抓出（000b F-02）。
    """
    stopped: list[str] = []

    class _Recording(ConformingHandler):
        async def stop(self) -> None:
            stopped.append("stopped")

    async def _run() -> None:
        readiness = RuntimeReadiness()
        # **宿主先标记关停中**——H-LIFE-2 要求的正是这个次序
        readiness.mark_shutting_down()
        async with runtime_lifespan(
            None, readiness=readiness, handlers=(_Recording(),)
        ):
            pass

    asyncio.run(_run())
    assert stopped, (
        "宿主先标记关停中之后，整个关停流程被跳过——"
        "处理器没有停止，那些资源不会被释放，而且不报错、不告警"
    )


def test_cancel_is_followed_by_a_settle_window() -> None:
    """`cancel_all()` 之后**再等一个短窗口**（上游 `ShutdownPhaseExecutor.java:90-91`）。

    `cancel_all()` 只置句柄上的标志——在途流要到下一轮检查到它才收尾并注销。
    不等这一下就直接进关停钩子，那些流仍在事件循环里跑，
    而钩子可能正在关它们要用的连接池：**对外表现是关停期偶发的连接错误，
    而它与关停顺序的关系不看代码根本推不出来**。

    **判法按调用顺序**：排水函数里 `cancel_all` 之后必须还有一次 `await_drain`。
    按运行期抓时序要造一条「检查到取消才收尾」的真流，而顺序是静态决定的。

    独立复核 2026-08-18 抓出该窗口缺失且全部判据零覆盖（000b F-03）。
    """
    import ast
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1] / "bootstrap" / "lifespan.py"
    ).read_text(encoding="utf-8")
    fn = next(
        (
            n for n in ast.walk(ast.parse(src))
            if isinstance(n, ast.AsyncFunctionDef) and "drain_streams" in n.name
        ),
        None,
    )
    assert fn is not None, "找不到排水函数——形态变了，本判据要跟着改"

    cancel_at: int | None = None
    settle_at: int | None = None
    for node in ast.walk(fn):
        if isinstance(node, ast.Attribute):
            if node.attr == "cancel_all" and cancel_at is None:
                cancel_at = node.lineno
            if node.attr == "await_drain" and cancel_at is not None:
                if node.lineno > cancel_at and settle_at is None:
                    settle_at = node.lineno

    assert cancel_at is not None, "排水里没有取消动作"
    assert settle_at is not None, (
        "取消之后没有第二次等待——在途流还没收尾，关停钩子就开始关它们要用的资源"
    )


def test_each_lifespan_cycle_starts_and_stops_its_handlers_once() -> None:
    """**每进一次生命周期，处理器各启动一次、各关停一次**（详设 §4.2.3）。

    ## 上一版判据把缺陷当成了正确行为

    上一版断言「连进两次生命周期，处理器只被停一次」，理由写的是
    「停两次意味着关闭已关闭的连接池」。**那个理由不成立**：
    两次 `async with` 是两个生命周期，各自启动了一次处理器，
    自然也各自要停一次——第二次停的是第二次启动的那一份，不是重复停第一份。

    按那条判据落地之后，实测读数是 `start 2 次 / stop 1 次`：
    第二个周期启动了处理器却不停它，**资源泄漏**。
    独立复核 2026-08-18 抓出（第五轮·状态外置 §2.1）。

    ## 幂等标志守的是什么

    详设 §4.2.3 写的是「`run_shutdown_phase` 幂等：关停可能被**信号与应用钩子
    同时触发**」——那是**同一次关停的重复触发**，不是「这个 runtime 一辈子
    只能关停一次」。本版关停只有一个触发点（宿主生命周期退出时的 `finally`），
    没有第二条路径，故不设标志；详设已按此如实登记。
    """
    from functools import partial

    log: list[str] = []

    class _Recording:
        agent_id = "rec"
        priority = 0

        @staticmethod
        async def start() -> None:
            log.append("start")

        @staticmethod
        async def stop() -> None:
            log.append("stop")

        @staticmethod
        async def query(*a: object, **k: object) -> None:
            ...

        @staticmethod
        async def stream_query(*a: object, **k: object) -> None:
            ...

        @staticmethod
        async def clear_session(*a: object, **k: object) -> None:
            ...

        @staticmethod
        def is_healthy() -> bool:
            return True

    async def _run() -> None:
        # **照装配处的形态绑定**（`bootstrap/a2a_app.py` 与 `rest_app.py` 的
        # `partial(runtime_lifespan, ...)`）：同一个 partial 进出两次。
        lifespan = partial(
            runtime_lifespan, None, readiness=RuntimeReadiness(), handlers=(_Recording(),)
        )
        async with lifespan():
            log.append("serve1")
        async with lifespan():
            log.append("serve2")

    asyncio.run(_run())

    assert log == ["start", "serve1", "stop", "start", "serve2", "stop"], (
        f"两个生命周期的启停不成对：{log}——"
        "少一次 stop 即第二个周期的处理器泄漏，多一次即重复关停已关停的资源"
    )


def test_fail_fast_marks_unloaded_before_raising() -> None:
    """快速失败抛出**之前**先把装载态置假（详设 §4.1 流程图）。

    详设逐字：「任一钩子抛出时先标记未装载，再按 init_fail_fast 决定抛出」；
    上游同法（`InitPhaseExecutor.java:74-76`：catch 内先
    `readiness.markAgentLoaded(false)` 再判 `isInitFailFast()`）。

    **不置的后果在重入时现形**：`readiness` 是可注入参数，装配处经 partial
    把同一实例绑给该 app 的每一次生命周期。启动失败抛出之后，
    那个实例上的装载态还是上一次的真——**第二次进来时读到
    「启动已失败而装载态为真」**，探测照样通过。

    此前的判据只断言抛出、不看装载态（独立复核 2026-08-18，000b R4-04）。
    """

    async def _boom() -> None:
        raise RuntimeError("起不来")

    readiness = RuntimeReadiness()
    readiness.mark_agent_loaded(True)  # 模拟上一次成功启动留下的真

    async def _run() -> None:
        async with runtime_lifespan(
            None,
            readiness=readiness,
            handlers=(ConformingHandler(),),
            init_hooks=(_boom,),
            init_fail_fast=True,
        ):
            pass

    with pytest.raises(RuntimeError):
        asyncio.run(_run())

    assert readiness.is_agent_loaded() is False, (
        "快速失败抛出之后装载态仍为真——重入时会读到「启动已失败而装载态为真」"
    )
