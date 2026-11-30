# coding: utf-8

"""会话清理的判据（Feat-Func-002b《本地框架适配》L7，权威 `FEAT-002:59` MUST）。

## 判什么

此前是空实现——重置会话时框架侧什么都不清，而**重置路径确实会调用它**。

两步都要做：释放框架会话、清理会话上下文。只做一步的后果各不相同：
只释放会话不清上下文，重置后的下一轮仍会看见旧对话；只清上下文不释放会话，
框架侧资源留到进程退出。

## 期望值来源

对标 `JiuwenCoreAgentHandler.clearSession` 的实现形态：空标识守卫 → 释放框架会话 →
取上下文引擎并按会话清理。**不由被测代码推出**。

## 怎样才会失败

- 去掉任一步 → 对应那条转红
- 去掉空标识守卫 → 守卫那条转红
- 让单步失败上抛 → 失败不阻断那两条转红
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")

from agent_runtime.adapters.outbound.agentcore.handler import (  # noqa: E402
    ReActAgentHandler,
)


class _ContextEngine:
    def __init__(self, *, boom: bool = False) -> None:
        self.cleared: list[str] = []
        self._boom = boom

    async def clear_context(self, context_id=None, session_id=None):  # noqa: ANN001,ANN201
        if self._boom:
            raise RuntimeError("上下文引擎炸了")
        self.cleared.append(session_id)


class _Agent:
    def __init__(self, engine) -> None:  # noqa: ANN001
        self.context_engine = engine


class _ResourceMgr:
    def __init__(self, agent) -> None:  # noqa: ANN001
        self._agent = agent

    def get_agent(self, agent_id: str):  # noqa: ANN201
        return self._agent


class _Runner:
    """框架替身：记录被调用的清理动作。"""

    def __init__(self, *, engine=None, release_boom: bool = False) -> None:  # noqa: ANN001
        self.released: list[str] = []
        self._release_boom = release_boom
        self.resource_mgr = _ResourceMgr(_Agent(engine)) if engine is not None else None

    async def release(self, session_id: str) -> None:
        if self._release_boom:
            raise RuntimeError("释放会话炸了")
        self.released.append(session_id)


def _handler(runner: _Runner) -> ReActAgentHandler:
    return ReActAgentHandler("agent-x", runner)


# ── 两步都做 ────────────────────────────────────────────────


def test_clear_session_releases_framework_session() -> None:
    """第一步：释放框架会话。

    **这条判据能失败**：去掉释放那一步立刻转红。
    """
    runner = _Runner(engine=_ContextEngine())
    asyncio.run(_handler(runner).clear_session("conv-1"))

    assert runner.released == ["conv-1"], (
        "未释放框架会话——框架侧资源会留到进程退出"
    )


def test_clear_session_clears_conversation_context() -> None:
    """第二步：按会话清理上下文。

    **为什么两步都要**：只释放会话不清上下文，重置后的下一轮仍会看见旧对话——
    而「重置」这个动作的语义恰恰是让下一轮从头开始。

    **这条判据能失败**：去掉清理那一步立刻转红。
    """
    engine = _ContextEngine()
    asyncio.run(_handler(_Runner(engine=engine)).clear_session("conv-1"))

    assert engine.cleared == ["conv-1"], (
        "未清理会话上下文——重置后的下一轮仍会看见旧对话"
    )


def test_context_is_cleared_by_session_not_by_context_id() -> None:
    """按**会话**清理，不是按上下文标识。

    两个参数指向不同的清理范围；传错会清到非预期的位置，或什么都没清到
    （而调用方以为清了）。
    """
    calls: list[dict] = []

    class _Recording(_ContextEngine):
        async def clear_context(self, context_id=None, session_id=None):  # noqa: ANN001,ANN201
            calls.append({"context_id": context_id, "session_id": session_id})

    asyncio.run(_handler(_Runner(engine=_Recording())).clear_session("conv-1"))

    assert calls == [{"context_id": None, "session_id": "conv-1"}]


# ── 空标识守卫 ───────────────────────────────────────────────


@pytest.mark.parametrize("empty", ["", None], ids=["空串", "空值"])
def test_empty_conversation_id_clears_nothing(empty) -> None:  # noqa: ANN001
    """空标识**什么都不清**，直接返回。

    空标识在框架侧不对应任何会话，传下去会清到非预期的位置。对标同样有这道守卫。

    **这条判据能失败**：去掉守卫立刻转红——空标识会被传进框架。
    """
    engine = _ContextEngine()
    runner = _Runner(engine=engine)
    asyncio.run(_handler(runner).clear_session(empty))

    assert runner.released == [], f"空标识被传进框架释放：{runner.released}"
    assert engine.cleared == [], f"空标识被传进上下文清理：{engine.cleared}"


# ── 失败不阻断、不上抛 ───────────────────────────────────────


def test_release_failure_does_not_block_context_cleanup() -> None:
    """释放会话失败时，上下文清理**照做**。

    两步互相独立。第一步失败就跳过第二步，会让一次部分失败变成完全没清。
    """
    engine = _ContextEngine()
    runner = _Runner(engine=engine, release_boom=True)
    asyncio.run(_handler(runner).clear_session("conv-1"))

    assert engine.cleared == ["conv-1"], "第一步失败导致第二步被跳过"


def test_cleanup_failure_does_not_propagate() -> None:
    """任一步失败都**不上抛**。

    清理是尽力而为的收尾动作，调用方（会话重置路径）拿它的失败没有可做的处置；
    让它抛出只会把一次重置变成一次报错。

    **这条判据能失败**：把异常改为上抛立刻转红。
    """
    runner = _Runner(engine=_ContextEngine(boom=True), release_boom=True)
    # 不抛出即为通过
    asyncio.run(_handler(runner).clear_session("conv-1"))


# ── 缺件是正常形态 ───────────────────────────────────────────


def test_missing_context_engine_is_not_a_failure() -> None:
    """智能体没配上下文引擎时，只做第一步，不抛出。

    **不是每种智能体都配上下文引擎**——缺失是正常形态不是故障。
    """
    runner = _Runner(engine=None)      # 无资源管理器，取不到引擎
    asyncio.run(_handler(runner).clear_session("conv-1"))

    assert runner.released == ["conv-1"], "缺上下文引擎时第一步仍应执行"


def test_runner_without_release_is_tolerated() -> None:
    """框架替身不提供释放方法时不抛出。

    本模块对框架是 duck-typed 调用，方法缺失即跳过——这使本适配器能对接
    只实现了部分能力的框架版本。
    """

    class _Bare:
        resource_mgr = None

    asyncio.run(_handler(_Bare()).clear_session("conv-1"))  # type: ignore[arg-type]
