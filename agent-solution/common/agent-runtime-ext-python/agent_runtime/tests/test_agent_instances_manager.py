# coding: utf-8
# 判据按上游 AgentInstanceManagerTest / AgentInstanceCustomizationTest 的语义组织：被测件是
# 管理器的内部状态（槽位表、在途销毁集合），不读这些状态就判不了「占位期间槽位里是什么」。
# pylint: disable=protected-access


"""任务对象管理器（`AgentInstanceManager`）的确定性判据（Feat-DFX-002b 任务对象工厂篇）。

## 覆盖哪几条用例

F13（身份判定与陈旧释放）、F14（不串行创建）、F34（创建挂起期间同会话再获取）、
F37（初始化期间槽位是占位）、F38（初始化失败清理并保留原异常）、F39（回调只绑一次）、
F40（初始化被取消仍销毁一次）；另加设计 §4.1.1 边界条件表「占位（创建中）」三行——
工厂抛错、返回空、创建中被取消——各自撤销占位、会话可再获取（这三组的管理器层判据，
真往返那部分属 F04／F05／F06，本阶段不做）。

## 期望值从哪来

上游 `AgentInstanceManagerTest` 与 `AgentInstanceCustomizationTest`（占位预约、值相等
释放、初始化期间不阻塞其他会话、失败清理、绑定一次）与详设 §2.3.1、§4.1.2 的行为表。
不取被测实现的返回值反推期望：忙冲突文案、`create` 返回空的文案都逐字抄自上游。
"""

from __future__ import annotations

import asyncio
from typing import Dict, List, Optional

import pytest

from agent_runtime.application.agent_instances import (
    AgentInstanceManager,
    ConversationBusyError,
)


class FakeAgent:
    """工厂交给管理器的任务对象：只带标识，供断言对象同一性。"""

    def __init__(self, name: str) -> None:
        self.name = name
        self.destroyed = 0

    def __repr__(self) -> str:  # pragma: no cover - 只在失败信息里出现
        return f"FakeAgent({self.name!r})"


class RecordingFactory:
    """事件日志版工厂替身：可挂起、可抛错、可返回空，按对象同一性记账。

    事件按发生次序追加到 `events`（`create_start`、`create_end`、`destroy_start`、
    `destroy_end`，各带对象名），F13／F14／F34／F37／F38／F40 都靠它比先后与计数。
    """

    def __init__(
        self,
        *,
        create_gate: Optional[asyncio.Event] = None,
        destroy_gate: Optional[asyncio.Event] = None,
        create_error: Optional[BaseException] = None,
        create_returns_none: bool = False,
        destroy_error: Optional[BaseException] = None,
        create_is_coroutine: bool = True,
    ) -> None:
        self.create_gate = create_gate
        self.destroy_gate = destroy_gate
        self.create_error = create_error
        self.create_returns_none = create_returns_none
        self.destroy_error = destroy_error
        self.create_is_coroutine = create_is_coroutine
        self.events: List[str] = []
        self.created = 0
        self.destroyed: Dict[str, int] = {}
        self.in_create = 0
        self.max_in_create = 0

    def _record_create(self, name: str) -> Optional[FakeAgent]:
        self.events.append(f"create_start:{name}")
        self.created += 1
        if self.create_error is not None:
            self.events.append(f"create_error:{name}")
            raise self.create_error
        if self.create_returns_none:
            self.events.append("create_null")
            return None
        agent = FakeAgent(name)
        self.events.append(f"create_end:{name}")
        return agent

    def _record_destroy(self, agent: object) -> None:
        name = getattr(agent, "name", repr(agent))
        self.events.append(f"destroy_start:{name}")
        self.destroyed[name] = self.destroyed.get(name, 0) + 1
        if self.destroy_error is not None:
            self.events.append(f"destroy_error:{name}")
            raise self.destroy_error
        self.events.append(f"destroy_end:{name}")

    def create(self) -> "object":
        if self.create_is_coroutine:
            return self._create_async()
        # 普通函数的形态（工厂可以为同步函数，管理器不把它放进线程池）。
        return self._record_create(f"agent-{self.created + 1}")

    async def _create_async(self) -> Optional[FakeAgent]:
        self.in_create += 1
        self.max_in_create = max(self.max_in_create, self.in_create)
        try:
            self.events.append(f"create_enter:{self.created + 1}")
            if self.create_gate is not None:
                await self.create_gate.wait()
            return self._record_create(f"agent-{self.created + 1}")
        finally:
            self.in_create -= 1

    async def destroy(self, agent: object) -> None:
        if self.destroy_gate is not None:
            await self.destroy_gate.wait()
        self._record_destroy(agent)


#: 「预期忙冲突」的获取最多等这么久。**不是 sleep**：正常路径上忙冲突立即抛出，
#: 只有变异或回归把互斥弄丢时才会等满——那时测试必须以快速判红结束，而不是挂到外层
#: 600 秒超时（2026-10-21 实测：M01 去掉了占位预约，`test_f34` 的第二次获取进了工厂、
#: 卡在尚未放行的创建门上，整套预跑 600 秒超时，红都没红）。
_BUSY_ACQUIRE_BOUND = 5.0


async def _acquire_expecting_busy(manager: AgentInstanceManager, conversation_id: str) -> None:
    """获取一次并断言它得忙冲突；互斥一旦失效就以 `TimeoutError` 快速判红。"""
    await asyncio.wait_for(manager.acquire(conversation_id), timeout=_BUSY_ACQUIRE_BOUND)


async def _wait_until(predicate, *, description: str) -> None:
    """轮询到条件成立（只等事件循环，不睡时间）；超时即判红并说明等的是什么。"""
    for _ in range(1000):
        if predicate():
            return
        await asyncio.sleep(0)
    raise AssertionError(f"等待超时：{description}")


async def _settle_destroys(manager: AgentInstanceManager) -> None:
    """等管理器在途的销毁任务全部完成（`release` 的等待被取消时它们仍在跑）。"""
    while manager._destroying:
        await asyncio.gather(*list(manager._destroying), return_exceptions=True)


# ── F13：身份判定与陈旧释放 ──────────────────────────────────


async def test_f13_release_only_destroys_the_registered_object():
    factory = RecordingFactory()
    manager = AgentInstanceManager(factory)

    agent_a = await manager.acquire("c1")
    await manager.release("c1", agent_a)
    assert factory.destroyed == {agent_a.name: 1}

    agent_b = await manager.acquire("c1")
    # 陈旧释放：会话当前登记的是 B，拿 A 来释放不得销毁 B，也不得动 B 的槽位。
    await manager.release("c1", agent_a)
    assert factory.destroyed == {agent_a.name: 1}, "陈旧释放销毁了别人的对象"
    with pytest.raises(ConversationBusyError):
        await _acquire_expecting_busy(manager, "c1")

    # 重复释放 A 无副作用。
    await manager.release("c1", agent_a)
    assert factory.destroyed == {agent_a.name: 1}

    # 释放 None 也是空操作。
    await manager.release("c1", None)
    with pytest.raises(ConversationBusyError):
        await _acquire_expecting_busy(manager, "c1")

    await manager.release("c1", agent_b)
    assert factory.destroyed == {agent_a.name: 1, agent_b.name: 1}
    assert manager.active_count == 0


# ── F14：不串行创建 ──────────────────────────────────────────


async def test_f14_concurrent_acquire_does_not_serialize_creation():
    gate = asyncio.Event()
    factory = RecordingFactory(create_gate=gate)
    manager = AgentInstanceManager(factory)

    conversations = [f"c{i}" for i in range(5)]
    tasks = [asyncio.ensure_future(manager.acquire(c)) for c in conversations]
    # 五个 create 都进入之后才放行：逐个 `await` 会串行化，读数立刻掉到 1。
    for _ in range(200):
        if factory.in_create == len(conversations):
            break
        await asyncio.sleep(0)
    assert factory.in_create == len(conversations), "创建被串行化了"
    assert factory.max_in_create == len(conversations)

    gate.set()
    agents = await asyncio.gather(*tasks)
    assert len({id(a) for a in agents}) == len(conversations), "并发创建返回了同一个对象"
    assert all(isinstance(a, FakeAgent) for a in agents)
    assert manager.active_count == len(conversations)


async def test_f14_one_stuck_creation_does_not_block_other_conversations():
    stuck_gate = asyncio.Event()

    class SelectiveFactory(RecordingFactory):
        def __init__(self) -> None:
            super().__init__()
            self.entered = 0

        async def _create_async(self) -> Optional[FakeAgent]:
            self.entered += 1
            self.in_create += 1
            try:
                if self.entered == 1:
                    # 第一个（会话 c0）永不返回；按进入次序判，不能按「已完成数」判——
                    # 那一个永远完成不了，用完成数判会把后面每个会话也一起卡住。
                    await stuck_gate.wait()
                return self._record_create(f"agent-{self.created + 1}")
            finally:
                self.in_create -= 1

    factory = SelectiveFactory()
    manager = AgentInstanceManager(factory)

    stuck = asyncio.ensure_future(manager.acquire("c0"))
    await asyncio.sleep(0)
    # 其他会话不受影响：不需要等那一个挂起的创建。
    other = await asyncio.wait_for(manager.acquire("c1"), timeout=1.0)
    assert isinstance(other, FakeAgent)
    assert not stuck.done()

    stuck.cancel()
    with pytest.raises(asyncio.CancelledError):
        await stuck
    assert manager.active_count == 1


# ── F34：创建挂起期间同会话再获取 ────────────────────────────


async def test_f34_second_acquire_during_creation_is_busy():
    gate = asyncio.Event()
    factory = RecordingFactory(create_gate=gate)
    manager = AgentInstanceManager(factory)

    first = asyncio.ensure_future(manager.acquire("c1"))
    await asyncio.sleep(0)
    with pytest.raises(ConversationBusyError) as excinfo:
        await _acquire_expecting_busy(manager, "c1")
    assert (
        str(excinfo.value)
        == "Conversation already has an active or initializing agent: c1"
    ), "忙冲突文案必须是上游逐字那一句"

    assert factory.created == 0 and factory.in_create == 1, "占位未生效：第二个请求也进了工厂"
    gate.set()
    agent = await first
    assert factory.created == 1, "占位预约失效，做了白费的创建"
    assert isinstance(agent, FakeAgent)


# ── F37：初始化期间槽位是占位 ────────────────────────────────


async def test_f37_slot_is_placeholder_during_initialization():
    init_gate = asyncio.Event()
    seen: List[object] = []

    async def initializer(agent: object) -> None:
        seen.append(agent)
        if len(seen) == 1:
            await init_gate.wait()

    factory = RecordingFactory()
    manager = AgentInstanceManager(factory)
    manager.set_agent_initializer(initializer)

    first = asyncio.ensure_future(manager.acquire("c1"))
    await _wait_until(lambda: len(seen) == 1, description="初始化回调进入")

    # 回调挂起期间：槽位里不是该对象（占位），同会话再获取得忙冲突，另一会话不被阻塞。
    assert len(seen) == 1, "初始化回调没被调用"
    assert manager._slots["c1"] is not seen[0], "初始化未完成就把对象登记成了活跃"
    with pytest.raises(ConversationBusyError):
        await _acquire_expecting_busy(manager, "c1")
    other = await asyncio.wait_for(manager.acquire("c2"), timeout=1.0)
    assert manager.active_count == 1, "占位符被 active_count 计入了活跃对象"
    assert factory.created == 2

    init_gate.set()
    agent = await first
    assert manager._slots["c1"] is agent
    assert manager.active_count == 2
    assert seen == [agent, other], "初始化回调收到了占位符或不是各自的对象"

    await manager.release("c1", agent)
    await manager.release("c2", other)
    assert factory.destroyed == {agent.name: 1, other.name: 1}
    assert manager.active_count == 0


# ── F38：初始化失败清理且保留原异常 ──────────────────────────


async def test_f38_failed_initialization_cleans_up_and_preserves_primary_failure():
    failure = ValueError("init-failed")

    async def initializer(agent: object) -> None:
        raise failure

    factory = RecordingFactory(destroy_error=RuntimeError("teardown-broke"))
    manager = AgentInstanceManager(factory)
    manager.set_agent_initializer(initializer)

    with pytest.raises(ValueError) as excinfo:
        await manager.acquire("c1")
    assert excinfo.value is failure, "抛出的不是初始化失败那个异常实例"
    notes = getattr(excinfo.value, "__notes__", [])
    assert any("destroy failed" in note for note in notes), "销毁失败没有作为附带原因"
    assert any("RuntimeError" in note for note in notes), "附带原因里没有销毁异常的类型名"

    # 槽位已撤回；对失败对象再 release 不再销毁（它已恰销毁一次）。
    assert "c1" not in manager._slots
    assert factory.destroyed == {"agent-1": 1}
    await manager.release("c1", FakeAgent("agent-1"))
    assert factory.destroyed == {"agent-1": 1}

    # 同会话再获取成功（换一个不抛错的回调场景：清掉回调即可）。
    manager._initializer = None
    agent = await manager.acquire("c1")
    assert isinstance(agent, FakeAgent)


# ── F39：初始化回调只绑一次且不能在获取开始之后 ──────────────


async def test_f39_initializer_is_bound_once_and_before_first_acquire():
    factory = RecordingFactory()
    manager = AgentInstanceManager(factory)

    async def initializer(agent: object) -> None:
        return None

    manager.set_agent_initializer(initializer)
    with pytest.raises(RuntimeError):
        manager.set_agent_initializer(initializer)

    agent = await manager.acquire("c1")
    await manager.release("c1", agent)
    with pytest.raises(RuntimeError):
        manager.set_agent_initializer(initializer)

    # 第一次 acquire 以忙冲突结束也算「获取已开始」。
    gate = asyncio.Event()
    busy_factory = RecordingFactory(create_gate=gate)
    busy_manager = AgentInstanceManager(busy_factory)
    first = asyncio.ensure_future(busy_manager.acquire("c1"))
    await asyncio.sleep(0)
    with pytest.raises(ConversationBusyError):
        await _acquire_expecting_busy(busy_manager, "c1")
    gate.set()
    await first
    with pytest.raises(RuntimeError):
        busy_manager.set_agent_initializer(initializer)


# ── F40：初始化被取消 ────────────────────────────────────────


async def test_f40_cancelled_initialization_still_destroys_once():
    init_gate = asyncio.Event()

    async def initializer(agent: object) -> None:
        await init_gate.wait()

    factory = RecordingFactory()
    manager = AgentInstanceManager(factory)
    manager.set_agent_initializer(initializer)

    task = asyncio.ensure_future(manager.acquire("c1"))
    await _wait_until(lambda: factory.created == 1, description="创建已发生")
    await _wait_until(lambda: "c1" in manager._slots, description="槽位已占")

    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task

    await _settle_destroys(manager)
    assert factory.destroyed == {"agent-1": 1}, "取消的初始化没有销毁已创建的对象"
    assert "c1" not in manager._slots, "取消的初始化没有撤销占位"

    # 同会话可再获取。
    manager._initializer = None
    agent = await manager.acquire("c1")
    assert isinstance(agent, FakeAgent)


# ── 创建失败的三条边界（§4.1.1 边界条件表「占位（创建中）」行）──


async def test_create_failure_withdraws_placeholder_and_leaves_conversation_acquirable():
    failure = ValueError("create-failed")
    factory = RecordingFactory(create_error=failure)
    manager = AgentInstanceManager(factory)

    with pytest.raises(ValueError) as excinfo:
        await manager.acquire("c1")
    assert excinfo.value is failure, "工厂的原异常必须原样抛出"
    assert "c1" not in manager._slots
    assert factory.destroyed == {}, "没有对象可销毁，destroy 必须 0 次"
    assert manager.active_count == 0

    # 换一个好的工厂形态：同会话可再获取（这里直接把抛错撤掉）。
    factory.create_error = None
    agent = await manager.acquire("c1")
    assert isinstance(agent, FakeAgent)


async def test_create_returning_none_is_an_error_and_withdraws_placeholder():
    factory = RecordingFactory(create_returns_none=True)
    manager = AgentInstanceManager(factory)

    with pytest.raises(RuntimeError) as excinfo:
        await manager.acquire("c1")
    assert (
        str(excinfo.value)
        == "AgentFactory.create() returned null for conversation: c1"
    ), "文案必须逐字取自上游"
    assert "c1" not in manager._slots
    assert factory.destroyed == {}


async def test_cancelled_create_withdraws_placeholder_and_leaves_conversation_acquirable():
    gate = asyncio.Event()
    factory = RecordingFactory(create_gate=gate)
    manager = AgentInstanceManager(factory)

    task = asyncio.ensure_future(manager.acquire("c1"))
    await asyncio.sleep(0)
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert "c1" not in manager._slots, "创建被取消后占位没有撤销"
    assert factory.destroyed == {}, "运行时拿不到尚未返回的对象，destroy 必须 0 次"

    gate.set()
    agent = await manager.acquire("c1")
    assert isinstance(agent, FakeAgent)


# ── release 的等待被取消：销毁仍在 shield 下完成一次 ────────────


async def test_release_wait_cancelled_still_destroys_exactly_once():
    destroy_gate = asyncio.Event()
    factory = RecordingFactory(destroy_gate=destroy_gate)
    manager = AgentInstanceManager(factory)

    agent = await manager.acquire("c1")
    releaser = asyncio.ensure_future(manager.release("c1", agent))
    await asyncio.sleep(0)
    assert "c1" not in manager._slots, "移出登记必须先在第一次挂起之前完成"

    releaser.cancel()
    with pytest.raises(asyncio.CancelledError):
        await releaser

    destroy_gate.set()
    await _settle_destroys(manager)
    assert factory.destroyed == {agent.name: 1}, "销毁没有恰好完成一次"

    # 槽位早已释放：同会话可获取新对象。
    second = await manager.acquire("c1")
    assert second is not agent


# ── 工厂形态：普通函数与协程函数都容得下（允许第 1 条）──────────


async def test_manager_accepts_synchronous_factory_methods():
    factory = RecordingFactory(create_is_coroutine=False)
    manager = AgentInstanceManager(factory)

    agent = await manager.acquire("c1")
    assert isinstance(agent, FakeAgent)
    assert manager.active_count == 1
    await manager.release("c1", agent)
    assert factory.destroyed == {agent.name: 1}
    assert manager.active_count == 0
