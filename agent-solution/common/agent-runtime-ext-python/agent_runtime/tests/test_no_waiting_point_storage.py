# coding: utf-8

"""Feat-Func-008b 原则 P1 的守门判据：runtime 不持有等待点存储。

## 判什么

中断—续接这条路径上，runtime 侧对存储的写入次数为零。Task 快照的写入由 A2A 协议库
执行，不计在本特性。

## 期望值来源

上位规格 `FEAT-008` §6「不得在 FEAT-008 的名义下承诺 Task 状态缓存、冷热转换、
持久化存储、跨实例或重启恢复」，以及我方总体设计的领域对象归属表把「等待点与等待截止」
判为不建、恢复责任归 `AgentHandler` 自身会话与 checkpoint。**不由被测代码推出**。

## 怎样才会失败

任何一处在续接路径上新增存储写入即转红。本文件的两条判据从不同角度守：

- 行为判据：走一遍完整续接，断言注入的存储替身零写入；
- 结构判据：断言续接编排的构造签名里没有存储端口——**有人想加写入，得先加依赖**，
  这一条把门设在依赖出现的那一刻，比等到写入发生更早。

## 为什么需要结构判据

只有行为判据是不够的：新增的写入可能落在一条本判据没走到的分支上（如失败路径、
远端投影路径），行为判据照样绿。而依赖是绕不过去的——要写存储就得先拿到存储。
"""
from __future__ import annotations

import asyncio
import inspect
from typing import AsyncIterator

import pytest

pytest.importorskip("a2a")

from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests.doubles import ConformingCache


class _EchoHandler:
    """最小 handler：续接时产出一条终答，不碰任何存储。"""

    agent_id = "probe"
    priority = 0

    @staticmethod
    def is_healthy() -> bool:
        return True

    @staticmethod
    async def start() -> None:
        ...

    @staticmethod
    async def stop() -> None:
        ...

    @staticmethod
    async def clear_session(conversation_id: str) -> None:
        ...

    @staticmethod
    def stream_query(request: ServeRequest) -> AsyncIterator[QueryChunk]:
        async def _gen():
            yield QueryChunk.of_final_answer(f"已收到：{request.resume_user_supplement}")

        return _gen()

    @staticmethod
    async def query(request: ServeRequest):
        return None


def test_resume_path_writes_nothing_to_storage(monkeypatch: pytest.MonkeyPatch) -> None:
    """走一遍完整续接，断言**没有任何一条通往存储的路被走到**。

    ## 上一版是假绿（State-r9-A，2026-08-24 独立审计报出）

    上一版建了存储替身却**从未把它注入被测件**——
    `ServeOrchestrator.__init__` 的签名里根本没有 cache/store 参数
    （那正是下一条判据守着的东西）。于是「零写入」的断言**恒真**，
    续接路径日后静默加一次存储写入，这条也不会红。

    ## 「真注入」在这里不是加构造参数

    加参数会与下一条判据直接冲突：它禁止 `__init__` 出现存储端口。
    要写存储就得先**拿到**存储，而拿法只有两条——构造参数（下一条守着）
    与**在函数体里现建**。本条守的是后者：把两个建存储的入口都换成会记账的替身，
    续接跑完断言两处都零调用。

    这样日后有人在续接路径里 `from ...cache_redis.factory import build_cache_store`
    再写一笔，本条立刻转红——而那正是上一版漏掉的那条路。

    **本条能失败**（实测）：在 `resume_query` 里插一句 `build_cache_store(...)`，
    `built` 非空即红；插一次 `setnx` 亦然。
    """
    from agent_runtime.adapters.outbound.cache_redis import factory as _factory  # noqa: PLC0415
    from agent_runtime.bootstrap import cache_wiring as _wiring  # noqa: PLC0415

    cache = ConformingCache()
    built: list[str] = []

    def _no_store_may_be_built(*_args, **_kwargs):
        built.append("build_cache_store")
        return cache

    def _no_a2a_store_may_be_built(*_args, **_kwargs):
        built.append("build_a2a_stores")
        return None, cache

    monkeypatch.setattr(_factory, "build_cache_store", _no_store_may_be_built)
    monkeypatch.setattr(_wiring, "build_cache_store", _no_store_may_be_built, raising=False)
    monkeypatch.setattr(_wiring, "build_a2a_stores", _no_a2a_store_may_be_built)

    orchestrator = ServeOrchestrator(_EchoHandler())

    async def scenario():
        ctx = ServeRequest.of_text("补充信息", conversation_id="conv-1")
        out = []
        async for chunk in orchestrator.resume_query(
            ctx, ResumeInput(user_supplement="补充信息")
        ):
            out.append(chunk)
        return out

    chunks = asyncio.run(scenario())

    assert chunks, "续接未产出任何结果——判据失效，须修判据而非放行"
    assert built == [], (
        f"续接路径去建了存储：{built}。"
        "上位规格 FEAT-008 §6 明禁在该特性名义下承诺持久化存储"
    )
    writes = [op for op in cache.ops if not op.startswith(("get:", "mget:", "exists:"))]
    assert writes == [], (
        f"续接路径对存储产生了写入：{writes}。"
        "上位规格 FEAT-008 §6 明禁在该特性名义下承诺持久化存储"
    )


def test_serve_orchestrator_does_not_depend_on_cache_port() -> None:
    """续接编排的构造签名里不得出现存储端口。

    **这条才是防「以后有人加回来」的那道门**：上一条只覆盖它走到的分支，
    而依赖是绕不过去的——要写存储就得先拿到存储。

    **它能失败**：给 `ServeOrchestrator.__init__` 加一个 cache/redis/store 参数立刻转红。
    """
    params = inspect.signature(ServeOrchestrator.__init__).parameters
    offending = [
        name
        for name in params
        if any(k in name.lower() for k in ("cache", "redis", "store", "waiting"))
    ]
    assert not offending, (
        f"续接编排引入了存储依赖：{offending}。"
        "等待点不落存储（总体设计的领域对象归属表：等待点与等待截止不建）"
    )


def test_no_waiting_point_module_remains() -> None:
    """等待点实体不得复活。

    删掉一个模块容易，防它被重新加回来难——本条把「不建等待点」从一次性清理
    变成持续约束。**它能失败**：重新创建 `domain/waiting/waiting_point.py` 即转红。
    """
    import agent_runtime.domain.waiting as waiting_pkg

    pkg_dir = waiting_pkg.__path__[0]
    import pathlib

    names = {p.name for p in pathlib.Path(pkg_dir).glob("*.py")}
    assert "waiting_point.py" not in names, (
        "等待点实体重新出现。恢复责任归 AgentHandler 自身的会话与 checkpoint；"
        "runtime 侧建等待点等于在 FEAT-008 名义下承诺持久化恢复，上位规格 §6 明禁"
    )


def test_empty_supplement_is_still_forwarded() -> None:
    """空补充输入照常进入执行链路——业务判断归 Agent（原则 P5）。

    期望值来源：上位规格 §5.3「runtime 不应校验『文本是否回答了问题』」与场景表
    「同 Task 发送业务语义不匹配的续接消息」——runtime 不做业务语义拒绝。

    **这条判据能失败**：在 runtime 侧加任何「补充输入不能为空」的校验即转红。
    """
    orchestrator = ServeOrchestrator(_EchoHandler())

    async def scenario():
        ctx = ServeRequest.of_text("", conversation_id="conv-2")
        return [c async for c in orchestrator.resume_query(ctx, ResumeInput(user_supplement=""))]

    chunks = asyncio.run(scenario())
    assert chunks, "空补充输入被拦下了——runtime 不得做业务语义拒绝"
