# coding: utf-8
# pylint: disable=protected-access
"""任务对象工厂在处理器上的接缝（Feat-DFX-002b §4.1.1，F24／F19／F26／F44／F41）。

## 判据分工

- 本文件判**处理器侧**：构造期校验、`start()` 的工作流校验、`prepare_task` 的
  「取不到就抛、不返回令牌」、卡片标识核对、`complete_task` 的销毁与清登记次序、
  `drained` 的极性、外来／陈旧令牌的空操作。
- 管理器自身的互斥、占位、销毁恰好一次由 `test_agent_instances_manager.py` 判。
- 编排器与真 Runner 的联动（F25／F43／F45）需要 `serve.py` 与 DFX-003 M4，本文件不冒充。

## 期望值来源

文案、码、可重试位逐字取自详设 §2.3.2 与 §4.1.1 的分类表；`drained` 的极性取自
§4.1.1「回调登记清理的判据」的实测结论（失败安全方向是「不清」）。
每一条都写明改了哪处会让它红。
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.agentcore.handler import (
    AGENT_EXECUTION_FAILED_TEXT,
    CONVERSATION_BUSY_TEXT,
    AgentCoreHandler,
    _TaskLease,
)
from agent_runtime.domain.context import ServeRequest
from agent_runtime.ports.task_agent import TaskAgentRejected


class _Card:
    def __init__(self, agent_id: str) -> None:
        self.id = agent_id


class _Agent:
    """任务对象替身：带卡片、带可观测的回调管理器。"""

    def __init__(self, agent_id: str = "agent-1", *, with_card: bool = True) -> None:
        if with_card:
            self.card = _Card(agent_id)
        self.cleared = 0
        self.agent_callback_manager = self

    def clear(self) -> None:
        self.cleared += 1


class _InnerAgent:
    """`DeepAgent` 内层对象的替身：只带回调管理器。"""

    def __init__(self) -> None:
        self.cleared = 0
        self.agent_callback_manager = self

    def clear(self) -> None:
        self.cleared += 1


class _DeepAgent(_Agent):
    """`DeepAgent` 形态：外层带 `react_agent`，两处各有一份回调登记。"""

    def __init__(self, agent_id: str = "agent-1") -> None:
        super().__init__(agent_id)
        self.react_agent = _InnerAgent()


class _Factory:
    """工厂替身：`create` 产出一个新对象，`destroy` 记下被销毁的是谁。"""

    def __init__(
        self,
        *,
        agent_id: str = "agent-1",
        raises: Optional[BaseException] = None,
        agent_factory: Optional[Any] = None,
        card_id: Optional[str] = None,
    ) -> None:
        self.created: list[object] = []
        self.destroyed: list[object] = []
        self._agent_id = agent_id
        self._raises = raises
        self._make = agent_factory
        # 任务对象的卡片标识缺省与处理器一致；给别的值用来判 F19 的核对腿。
        self._card_id = card_id if card_id is not None else agent_id

    def create(self) -> object:
        if self._raises is not None:
            raise self._raises
        agent = self._make() if self._make is not None else _Agent(self._card_id)
        self.created.append(agent)
        return agent

    def destroy(self, agent: object) -> None:
        self.destroyed.append(agent)


class _Runner:
    def __init__(self, *, workflow: bool = False) -> None:
        self._workflow = workflow
        self.resource_mgr = self
        self.started = 0

    async def start(self) -> None:
        self.started += 1

    async def get_agent(self, agent_id: str):
        return None

    async def get_workflow(self, agent_id: str):
        return object() if self._workflow else None

    async def run_agent_streaming(self, agent_or_id, payload, **kwargs):  # noqa: ARG002
        return
        yield  # pragma: no cover

    async def run_workflow_streaming(self, agent_or_id, payload, **kwargs):  # noqa: ARG002
        return
        yield  # pragma: no cover


def _handler(factory: Optional[Any] = None, *, workflow: bool = False) -> AgentCoreHandler:
    return AgentCoreHandler(
        agent_id="agent-1", runner=_Runner(workflow=workflow), agent_factory=factory
    )


def _request(conversation_id: Optional[str] = "conv-1") -> ServeRequest:
    return ServeRequest.of_text("hi", conversation_id=conversation_id)


# ── F24：构造期校验 ─────────────────────────────────────────────


@pytest.mark.parametrize(
    "factory",
    [
        object(),  # 两个方法都没有
        type("OnlyCreate", (), {"create": lambda self: None})(),
        type("NotCallable", (), {"create": None, "destroy": None})(),
    ],
)
def test_f24_factory_missing_methods_is_a_type_error(factory):
    """F24：缺 `create`／`destroy` 或二者不可调用 → 构造期 `TypeError`。

    **为什么在构造期**：这是装配错误，晚到第一个请求才发现，等于把装配问题留成运行期故障。

    **能红的改法**：去掉构造期校验（构造不再抛）；或改用 `isinstance(factory, AgentFactory)`
    判（协议不可 `runtime_checkable`，且只查成员存在，三组里前两组会漏过——第一组缺两个方法
    仍非空对象、第三组两个属性都在但不可调用）。
    """
    with pytest.raises(TypeError):
        _handler(factory)


def test_f24_no_factory_is_allowed():
    """未配工厂是正常形态：不抛，且 `prepare_task` 返回 `None`（与引入前逐字相同）。"""
    handler = _handler(None)
    assert handler.prepare_task is not None
    assert asyncio.run(handler.prepare_task(_request())) is None
    assert handler.task_agent_factory is None


def test_f24_function_container_factory_is_accepted():
    """普通函数容器（不是类实例）也是合法工厂：判据是 `callable`，不是类型。

    **能红的改法**：改成 `isinstance(factory, AgentFactory)` 或要求 `__call__` 形态。
    """

    class Container:
        def __init__(self) -> None:
            self.created = 0

        def create(self) -> object:
            self.created += 1
            return _Agent("agent-1")

        @staticmethod
        def destroy(agent: object) -> None:  # noqa: ARG004
            return None

    handler = _handler(Container())
    lease = asyncio.run(handler.prepare_task(_request()))
    assert isinstance(lease, _TaskLease)


# ── F44：`start()` 的工作流校验 ────────────────────────────────


@pytest.mark.asyncio
async def test_f44_start_rejects_a_workflow_when_a_factory_is_configured():
    """F44：配了工厂而 `agent_id` 已登记为工作流 → `start()` 抛 `ValueError`。

    **为什么在校验而不是构造期**：构造时运行器的资源表未必已登记。**为什么必须有**：
    配工厂的处理器只走智能体入口，工作流入口不认工厂对象；不拦就会在运行期以框架报错失败。

    **能红的改法**：去掉 `start()` 里的校验（不再抛）；或把它挪到构造期（本判据的
    `start()` 不再抛，且构造就抛会让另一组判据全红）。
    """
    handler = _handler(_Factory(), workflow=True)
    with pytest.raises(ValueError) as excinfo:
        await handler.start()
    assert "agent-1" in str(excinfo.value)


@pytest.mark.asyncio
async def test_f44_start_is_unchanged_without_a_factory_or_for_an_agent():
    """未配工厂、或配了工厂而登记的是智能体：`start()` 行为与改动前相同（只启动运行器）。"""
    runner = _Runner(workflow=True)
    plain = AgentCoreHandler(agent_id="agent-1", runner=runner)
    await plain.start()
    assert runner.started == 1

    agent_handler = _handler(_Factory(), workflow=False)
    await agent_handler.start()
    assert agent_handler._runner.started == 1


# ── 成功路径与卡片核对 ─────────────────────────────────────────


@pytest.mark.asyncio
async def test_prepare_task_returns_a_lease_and_complete_task_destroys_once():
    """正常一轮：创建一次、销毁恰好一次、令牌条目清空、回调登记被清（`drained` 缺省真）。

    **能红的改法**：`prepare_task` 不存令牌（`complete_task` 判为陈旧、销毁不发生）；
    `complete_task` 不清条目（条目残留，会话永久「忙」）；销毁后不清登记（`cleared` 仍为 0）。
    """
    factory = _Factory()
    handler = _handler(factory)

    lease = await handler.prepare_task(_request())
    assert isinstance(lease, _TaskLease)
    assert lease.conversation_id == "conv-1"
    assert factory.created == [lease.agent], "工厂应恰好创建一次"

    await handler.complete_task(lease)
    assert factory.destroyed == [lease.agent], "销毁应恰好一次且是同一个对象"
    assert handler._task_leases == {}, "令牌条目必须清掉，否则该会话永久忙"
    assert lease.agent.cleared == 1, "drained 为真时销毁之后应清回调登记"


@pytest.mark.asyncio
async def test_f19_card_id_mismatch_destroys_and_rejects_with_fixed_text(caplog):
    """F19：卡片标识不符 → 销毁一次、拒绝文案逐字 `Agent execution failed`、码空、不可重试。

    期望与实际标识**只进日志**，不上线。

    **能红的改法**：去掉核对（请求成功）；核对失败不销毁（`destroyed` 为空、槽位泄漏）；
    把期望与实际拼进文案（线上文案不再是固定那一句）。
    """
    factory = _Factory(agent_factory=lambda: _Agent("other-agent"))
    handler = _handler(factory)

    with pytest.raises(TaskAgentRejected) as excinfo:
        await handler.prepare_task(_request())
    rejected = excinfo.value
    assert rejected.message == AGENT_EXECUTION_FAILED_TEXT
    assert rejected.code == ""
    assert rejected.numeric_code is None
    assert rejected.retryable is False
    assert "other-agent" not in rejected.message and "agent-1" not in rejected.message
    assert factory.destroyed == factory.created, "标识不符的对象必须销毁一次"
    assert handler._task_leases == {}, "标识不符不该留令牌"
    assert handler._instances.active_count == 0, "槽位必须撤回"
    assert "other-agent" in caplog.text, "期望与实际标识应进 ERROR 日志"


@pytest.mark.asyncio
async def test_objects_without_a_card_are_treated_as_mismatch():
    """没有 `card` 的鸭子类型对象同样判不符（详设 §4.1.1 末表）。

    **能红的改法**：用 `getattr(agent, "card", None) is None` 放行（缺卡片被当成「不核对」）。
    """
    factory = _Factory(agent_factory=lambda: _Agent("agent-1", with_card=False))
    handler = _handler(factory)
    with pytest.raises(TaskAgentRejected):
        await handler.prepare_task(_request())
    assert factory.destroyed == factory.created


# ── 忙冲突两处 ──────────────────────────────────────────────────


@pytest.mark.asyncio
async def test_busy_conflict_from_the_cache_does_not_create_anything():
    """令牌缓存命中 → 忙冲突，且**不再创建**（创建了就白烧一次对象与一次销毁）。

    **能红的改法**：去掉缓存检查（第二次请求会再创建一个对象，随后被 `acquire` 以忙冲突拒，
    但工厂的 `create` 计数已经涨了）。
    """
    factory = _Factory()
    handler = _handler(factory)
    first = await handler.prepare_task(_request())

    with pytest.raises(TaskAgentRejected) as excinfo:
        await handler.prepare_task(_request())
    assert excinfo.value.message == CONVERSATION_BUSY_TEXT
    assert excinfo.value.code == "CONVERSATION_BUSY"
    assert excinfo.value.retryable is True
    assert len(factory.created) == 1, "忙冲突不该再创建对象"
    await handler.complete_task(first)


@pytest.mark.asyncio
async def test_busy_conflict_from_the_manager_is_mapped_to_the_same_rejection():
    """管理器抛 `ConversationBusyError`（占位仍在）→ 同一个 `TaskAgentRejected`。

    这一腿覆盖「缓存里没有令牌、但槽位已被占」的形态：缓存与槽位不是同一张表，两者都要拦。

    **能红的改法**：不捕获 `ConversationBusyError`（原异常直接漏给编排器，码与可重试位都丢了）。
    """
    factory = _Factory()
    handler = _handler(factory)
    assert handler._instances is not None
    # 绕过处理器直接占住槽位，模拟「另一个副本/上一轮还在销毁」
    await handler._instances.acquire("conv-1")

    with pytest.raises(TaskAgentRejected) as excinfo:
        await handler.prepare_task(_request())
    assert excinfo.value.code == "CONVERSATION_BUSY"
    assert excinfo.value.retryable is True
    assert excinfo.value.message == CONVERSATION_BUSY_TEXT


@pytest.mark.asyncio
async def test_empty_conversation_id_returns_none_and_does_not_mutex():
    """空会话标识 → 返回 `None`（不走令牌），且不按 `""` 互斥。

    **能红的改法**：把空串也当键（两个空标识请求互相拒绝）。
    """
    factory = _Factory()
    handler = _handler(factory)
    assert await handler.prepare_task(_request(None)) is None
    assert await handler.prepare_task(_request("")) is None
    assert factory.created == [], "空标识不取令牌，也就没有创建"


# ── 创建失败分类 ────────────────────────────────────────────────


@pytest.mark.parametrize(
    ("exc", "expected"),
    [
        (ValueError("create-failed"), "create-failed"),
        (RuntimeError("boom"), "boom"),
        (NotImplementedError("nope"), AGENT_EXECUTION_FAILED_TEXT),
        (RecursionError("deep"), AGENT_EXECUTION_FAILED_TEXT),
        (OSError("disk"), AGENT_EXECUTION_FAILED_TEXT),
        (KeyError("k"), AGENT_EXECUTION_FAILED_TEXT),
        (TypeError("t"), AGENT_EXECUTION_FAILED_TEXT),
        (AttributeError("a"), AGENT_EXECUTION_FAILED_TEXT),
        (ValueError("   "), AGENT_EXECUTION_FAILED_TEXT),
    ],
)
@pytest.mark.asyncio
async def test_creation_failure_classification(exc, expected, caplog):
    """创建失败分类（照上游 `publicErrorMessage`）：放行两类原文，其余固定文案。

    **能红的改法**：改成流式规则（`OSError('disk')` 会上线 `disk`）；或不排除
    `NotImplementedError`／`RecursionError`（原文上线）；或空白消息不判（上线空白串）。

    另判：**不可重试、码为空**（不是忙冲突），且 ERROR 日志带异常链。
    """
    handler = _handler(_Factory(raises=exc))
    with pytest.raises(TaskAgentRejected) as excinfo:
        await handler.prepare_task(_request())
    rejected = excinfo.value
    assert rejected.message == expected
    assert rejected.code == ""
    assert rejected.retryable is False
    assert "任务对象创建失败" in caplog.text


@pytest.mark.asyncio
async def test_factory_returning_none_uses_the_upstream_text():
    """工厂返回 `None` → 文案逐字取自上游（属放行类，原文上线）。

    **能红的改法**：管理器不判 `None`（随后对 `None` 取 `card` 得 `AttributeError`，
    文案变成固定那一句），或处理器不沿用异常原文。
    """
    handler = _handler(_Factory(agent_factory=lambda: None))
    with pytest.raises(TaskAgentRejected) as excinfo:
        await handler.prepare_task(_request())
    assert excinfo.value.message == "AgentFactory.create() returned null for conversation: conv-1"


# ── `complete_task` 的空操作与次序 ─────────────────────────────


@pytest.mark.asyncio
async def test_complete_task_ignores_none_and_foreign_tokens():
    """`None` 静默空操作；外来令牌记警告后空操作（不销毁任何东西）。

    **能红的改法**：对任何对象都尝试 `release`（外来令牌的会话被误释放）。
    """
    factory = _Factory()
    handler = _handler(factory)
    await handler.complete_task(None)
    await handler.complete_task(object())
    await handler.complete_task("not-a-lease")
    assert factory.destroyed == []


@pytest.mark.asyncio
async def test_complete_task_ignores_a_stale_token():
    """陈旧令牌（缓存里已是另一枚）→ 空操作，不扰动在途任务。

    **能红的改法**：只按会话标识释放（陈旧令牌会把新任务的对象销毁掉）。
    """
    factory = _Factory()
    handler = _handler(factory)
    first = await handler.prepare_task(_request())
    await handler.complete_task(first)
    cleared_when_first_finished = first.agent.cleared
    second = await handler.prepare_task(_request())

    await handler.complete_task(first)  # 陈旧令牌
    assert factory.destroyed == [first.agent], "陈旧令牌不该销毁新对象"
    assert first.agent.cleared == cleared_when_first_finished, (
        "陈旧令牌也不得再清那个对象的回调登记——它可能仍在别的在飞任务里执行，"
        "清掉就撤了那边的护栏（这条是本判据对「陈旧令牌是空操作」的实质要求）"
    )
    assert second.agent.cleared == 0, "在途任务的对象一个登记都不许动"
    assert handler._task_leases["conv-1"] is second
    await handler.complete_task(second)


@pytest.mark.asyncio
async def test_f41_drained_false_keeps_callback_registrations():
    """F41：`drained` 为假（放弃路径）时销毁之后**不**清回调登记。

    **为什么方向是「不清」**：放弃路径上框架的生产侧可能仍在跑，清掉登记就撤了在飞任务的护栏；
    漏清只多残留。误清是安全方向的错，所以用这个极性。

    **能红的改法**：无条件清（`cleared` 变 1——旧极性）；或按「放弃时置真」写（等价于无条件清）。
    """
    factory = _Factory()
    handler = _handler(factory)
    lease = await handler.prepare_task(_request())
    lease.drained = False
    await handler.complete_task(lease)
    assert factory.destroyed == [lease.agent]
    assert lease.agent.cleared == 0, "放弃路径不得清回调登记"
    assert handler._task_leases == {}, "条目照清"


@pytest.mark.asyncio
async def test_clear_callback_registrations_reaches_the_deep_agent_inner_object():
    """`DeepAgent` 形态：外层与内层各有一份回调登记，两处都要清。

    **能红的改法**：只清外层（内层 `cleared` 仍 0）。
    """
    factory = _Factory(agent_factory=lambda: _DeepAgent("agent-1"))
    handler = _handler(factory)
    lease = await handler.prepare_task(_request())
    await handler.complete_task(lease)
    assert lease.agent.cleared == 1
    assert lease.agent.react_agent.cleared == 1, "内层对象（react_agent）的回调登记也要清"


@pytest.mark.asyncio
async def test_clear_callback_registrations_swallows_failures(caplog):
    """清登记失败只记警告，不影响还对象（销毁已完成，条目已清）。

    **能红的改法**：让异常逸出（`complete_task` 抛异常，编排器的 `finally` 收尾被打断）。
    """

    class _Broken(_Agent):
        def clear(self) -> None:
            raise RuntimeError("clear failed")

    factory = _Factory(agent_factory=lambda: _Broken("agent-1"))
    handler = _handler(factory)
    lease = await handler.prepare_task(_request())
    await handler.complete_task(lease)
    assert factory.destroyed == [lease.agent]
    assert handler._task_leases == {}
    assert "清回调登记失败" in caplog.text


@pytest.mark.asyncio
async def test_complete_task_propagates_cancellation_but_still_clears_the_entry():
    """取消在销毁等待期间到达：`CancelledError` 照常传播，令牌条目仍被清（`finally`）。

    **为什么必须清**：不清则该会话永久「忙」，后续请求全部 409 式拒绝。

    **能红的改法**：把清条目写成 `try` 后的顺序语句（取消时跳过）；或把 `CancelledError`
    也吞掉（任务从 CANCELED 翻成 COMPLETED）。
    """
    factory = _Factory()
    handler = _handler(factory)
    lease = await handler.prepare_task(_request())
    assert handler._instances is not None

    original_release = handler._instances.release

    async def _release_then_cancel(conversation_id: str, agent: object) -> None:
        await original_release(conversation_id, agent)
        raise asyncio.CancelledError

    handler._instances.release = _release_then_cancel  # type: ignore[method-assign]
    with pytest.raises(asyncio.CancelledError):
        await handler.complete_task(lease)
    assert handler._task_leases == {}, "取消照常传播，但条目必须已清"
    assert factory.destroyed == [lease.agent], "销毁已完成（shield 于管理器内）"

# ── F27：执行对象的单一取法（`_execution_target` 守卫） ────────────────


@pytest.mark.asyncio
async def test_f27_execution_target_refuses_to_fall_back_when_the_binding_is_lost():
    """F27：配了工厂而 `task_agent` 为空 → `RuntimeError`，**不回退**到登记对象。

    **为什么必须抛**：回退会把护栏、工具、轨迹装到一个本次根本不执行的对象上，最后执行的
    是另一个——`CL-358cd381693c` 当场失效，且没有异常、没有日志，比失败更难发现。
    文案含 `Per-task agent binding lost at` 与调用点名，用于定位是哪一处丢的。

    **能红的改法**：去掉这个判断（返回 `resolve_skill_target()` 的结果，五处都不再抛）；
    或只在部分调用点判（另一处仍静默回退）。
    """
    factory = _Factory()
    handler = _handler(factory)
    assert handler._instances is not None
    assert handler._execution_target is not None

    for call in (
        lambda: handler._execution_target(None, "install_remote_tools"),
        lambda: handler._execution_target(None, "bind_client_tools"),
        lambda: handler._execution_target(None, "bind_trajectory"),
        lambda: handler._execution_target(None, "install_guardrail"),
        lambda: handler._execution_target(None, "make_session"),
        lambda: handler._execution_target(None, "invoke"),
    ):
        with pytest.raises(RuntimeError) as excinfo:
            await call()
        assert "Per-task agent binding lost at" in str(excinfo.value)
        assert "refusing to fall back to the registered agent" in str(excinfo.value)


@pytest.mark.asyncio
async def test_f27_without_a_factory_the_target_is_still_the_registered_object():
    """未配工厂：`_execution_target(None)` 不抛，返回登记对象的现取结果（与 003b 落地后相同）。

    **能红的改法**：把守卫写成无条件的（未配工厂也抛，所有既有部署与判据全红）。
    """
    handler = _handler(None)
    assert await handler._execution_target(None, "install_guardrail") is None


@pytest.mark.asyncio
async def test_f27_each_call_site_raises_when_the_binding_is_lost():
    """F27 第一组：**五个取目标的调用点**各自在缺绑定时抛，而不是静默回退。

    五个点：远端工具安装（注入安装件）、端侧工具绑定（非空视图）、轨迹绑定（注入装配件）、
    运行入口（`_invoke`）、取会话卡片（`_make_session`）。护栏安装那一处由 F54 判。

    **为什么逐点判**：只判 `_execution_target` 本身不够——某个调用点若忘了把 `task_agent`
    传进去，`_execution_target` 照样抛，但抛的是「这一处」而不是「那一处」，而真正要防的是
    「某处自己又向资源管理器要了一次」：那不会抛，护栏就装到登记对象上了。本判据的前半
    （抛得出）与 `test_f27_six_call_sites_all_use_the_task_object`（六处同一对象、`get_agent`
    计数 0）合起来才封住这个缺口。

    **能红的改法**：任一处改回 `resolve_skill_target()`（该处不再抛，本判据红）。
    """

    class _Installer:
        async def install_remote_tools(self, agent: object) -> None:  # noqa: ARG002
            raise AssertionError("不该走到安装件：缺绑定应在取目标时先抛")

    class _Trajectory:
        async def bind(self, agent: object, **_kwargs: Any) -> Any:  # noqa: ARG002
            raise AssertionError("不该走到轨迹装配件：缺绑定应在取目标时先抛")

    from agent_runtime.domain.client_tool_view import CLIENT_TOOLS_KEY

    handler = _handler(_Factory())
    handler.set_remote_tools(_Installer())
    handler.set_trajectory(_Trajectory())
    request = ServeRequest.of_text(
        "hi", conversation_id="conv-1", metadata={CLIENT_TOOLS_KEY: [{"name": "probe"}]}
    )

    for point, call in (
        ("install_remote_tools", lambda: handler._install_remote_tools()),
        ("bind_client_tools", lambda: handler._bind_client_tools(request)),
        ("bind_trajectory", lambda: handler._bind_trajectory(request)),
        ("invoke", lambda: handler._invoke({}, None, request)),
        ("make_session", lambda: handler._make_session("conv-1")),
    ):
        with pytest.raises(RuntimeError) as excinfo:
            await call()
        assert "Per-task agent binding lost at" in str(excinfo.value), point
        assert point in str(excinfo.value), f"失败文案应点名调用点：{point}"


@pytest.mark.asyncio
async def test_f27_six_call_sites_all_use_the_task_object(monkeypatch):
    """六处取目标全部拿到**同一个**任务对象，且不再触碰资源管理器（F27、F54）。

    六处：远端工具安装、端侧工具绑定、轨迹绑定、护栏安装、取会话卡片、运行入口。
    配了工厂时各步**不**按资源键解析——运行器的 `get_agent` 计数必须为 0，
    否则说明某处还在解析登记对象（护栏会装到那个对象上）。

    **能红的改法**：任一处仍调 `resolve_skill_target()`（该处拿到 None，计数变成 1）；
    或各取各的（「同一个对象」不成立，本判据按同一性比对）。
    """

    import agent_runtime.adapters.outbound.agentcore.client_tool as client_tool_mod

    seen: dict[str, list[Any]] = {"remote": [], "client": [], "trajectory": [], "guardrail": []}
    entry_objects: list[Any] = []
    cards: list[Any] = []

    class _Installer:
        async def install_remote_tools(self, agent: object) -> None:
            seen["remote"].append(agent)

    class _Guardrail:
        async def install(self, agent: object) -> None:
            seen["guardrail"].append(agent)

    class _Binding:
        async def close(self) -> None:
            return None

    class _Trajectory:
        async def bind(self, agent: object, **_kwargs: Any) -> Any:
            seen["trajectory"].append(agent)
            return _Binding()

    async def _fake_bind_client_tool_view(target, _view, **_kwargs):
        seen["client"].append(target)
        return _Binding()

    def _fake_create_agent_session(*, session_id=None, card=None, envs=None):  # noqa: ARG001
        cards.append(card)
        return object()

    monkeypatch.setattr(client_tool_mod, "bind_client_tool_view", _fake_bind_client_tool_view)
    import openjiuwen.core.session.agent as framework_session

    monkeypatch.setattr(framework_session, "create_agent_session", _fake_create_agent_session)

    factory = _Factory()
    runner = _Runner()

    async def _run(agent_or_id, payload, **kwargs):  # noqa: ARG001
        entry_objects.append(agent_or_id)
        return
        yield  # pragma: no cover

    runner.run_agent_streaming = _run  # type: ignore[assignment]
    get_agent_calls: list[str] = []

    async def _get_agent(agent_id: str):
        get_agent_calls.append(agent_id)
        return None

    runner.get_agent = _get_agent  # type: ignore[assignment]

    handler = AgentCoreHandler(agent_id="agent-1", runner=runner, agent_factory=factory)
    handler.set_remote_tools(_Installer())
    handler.set_guardrail(_Guardrail())
    handler.set_trajectory(_Trajectory())

    # 端侧工具视图必须非空，才会走到取目标那一行：粘一个待决调用即可（不需要真工具）
    from agent_runtime.domain.client_tool_view import CLIENT_TOOLS_KEY

    request = ServeRequest.of_text(
        "hi",
        conversation_id="conv-1",
        metadata={
            ServeRequest.TASK_ID_META_KEY: "task-1",
            CLIENT_TOOLS_KEY: [{"name": "probe", "description": "d"}],
        },
    )
    await _drain(handler.stream_query(request))

    target = factory.created[0]
    assert factory.created == [target], "只该创建一个任务对象"
    assert seen["remote"] == [target]
    assert seen["guardrail"] == [target], "护栏必须装到任务对象上，而不是登记对象"
    assert seen["trajectory"] == [target]
    assert seen["client"] == [target]
    assert entry_objects == [target], "运行入口应收到任务对象，而不是资源键字符串"
    assert cards == [getattr(target, "card", None)], "会话卡片取自任务对象"
    assert get_agent_calls == [], "配了工厂时不该再按资源键解析（六处都经单一取法）"
    assert factory.destroyed == [target], "直接路径结束时释放该对象（恰好一次）"
    assert target.cleared == 1, "自然收尾（源流耗尽）后 drained 为真，销毁之后应清回调登记"


@pytest.mark.asyncio
async def test_direct_path_releases_the_object_when_an_install_step_raises():
    """F16／F35：远端工具安装抛错时槽位仍被释放、对象被销毁恰好一次。

    **能红的改法**：把现场获取放在外层 `try` 之内而不罩住安装（安装抛错时漏释放，
    槽位永久占用，同会话后续请求全部忙冲突）。
    """

    class _Installer:
        async def install_remote_tools(self, agent: object) -> None:  # noqa: ARG002
            raise RuntimeError("install failed")

    factory = _Factory()
    handler = _handler(factory)
    handler.set_remote_tools(_Installer())

    with pytest.raises(RuntimeError, match="install failed"):
        await _drain(handler.stream_query(_request()))

    assert factory.created == factory.destroyed, "早退路径也必须销毁恰好一次"
    assert handler._instances.active_count == 0, "槽位必须已释放"
    assert handler._task_leases == {}, "直接路径的临时令牌不进缓存"


@pytest.mark.asyncio
async def test_direct_path_card_id_mismatch_produces_a_single_error_frame():
    """F19 的直接路径那一腿：卡片标识不符 → 单帧固定文案、销毁恰好一次、槽位释放、不进缓存。

    **为什么两腿都要判**：「卡片标识不符就丢弃」在编排器路径与直接路径各产出一个出口
    （前者抛 `TaskAgentRejected`，后者产出错误帧），共用同一份「发现不符—记日志—销毁」。
    只判一条腿时，另一条被改坏（写反、删掉）没有任何信号，而危害同档：换了卡片的会话会在
    新对象上静默续跑，上一轮的历史读不到，请求却成功。

    **能红的改法**：直接路径不核对（`if False`）——本判据拿到的是空流而非错误帧。
    """
    factory = _Factory(card_id="other-agent")
    handler = _handler(factory)
    assert handler._instances is not None

    chunks = await _drain(handler.stream_query(_request()))

    assert len(chunks) == 1, f"只该一帧错误：{[(c.type, c.message) for c in chunks]}"
    assert chunks[0].type == chunks[0].TYPE_ERROR
    assert chunks[0].message == AGENT_EXECUTION_FAILED_TEXT
    assert chunks[0].retryable is False, "标识不符是装配错误，不是可重试的忙冲突"
    assert factory.destroyed == factory.created, "不符的对象必须销毁（恰好一次）"
    assert handler._instances.active_count == 0, "槽位必须释放，否则该会话永久忙"
    assert handler._task_leases == {}, "直接路径的临时令牌不进缓存"


@pytest.mark.asyncio
async def test_direct_path_busy_conflict_produces_the_same_error_frame():
    """F16 第三处忙冲突：直接调处理器（不经编排器）时，第二个并发请求得错误帧。

    帧上三项与 `prepare_task` 的拒绝逐项相同：文案、`CONVERSATION_BUSY`、可重试为真。

    **能红的改法**：不捕获 `ConversationBusyError`（异常穿透，调用方拿到 500 而不是错误帧）。
    """
    factory = _Factory()
    handler = _handler(factory)
    assert handler._instances is not None
    await handler._instances.acquire("conv-1")  # 模拟同会话已有任务在跑

    chunks = await _drain(handler.stream_query(_request()))
    assert len(chunks) == 1
    frame = chunks[0]
    assert frame.type == frame.TYPE_ERROR
    assert frame.message == CONVERSATION_BUSY_TEXT
    assert frame.code == "CONVERSATION_BUSY"
    assert frame.retryable is True


@pytest.mark.asyncio
async def test_direct_path_creation_failure_produces_the_classified_error_frame():
    """直接路径的创建失败同样按分类表产出错误帧（不是异常穿透）。

    **能红的改法**：直接路径不捕获创建异常（`TaskAgentRejected` 不出现在帧上）。
    """
    handler = _handler(_Factory(raises=ValueError("create-failed")))
    chunks = await _drain(handler.stream_query(_request()))
    assert len(chunks) == 1
    assert chunks[0].type == chunks[0].TYPE_ERROR
    assert chunks[0].message == "create-failed"
    assert chunks[0].code == ""


@pytest.mark.asyncio
async def test_lease_from_the_cache_is_reused_and_not_released_by_the_handler():
    """编排器路径：令牌在缓存里 → 用令牌里的对象，**处理器不释放**（由 `complete_task` 释放）。

    **能红的改法**：直接路径无条件现场取（同一请求两轮变成两个对象，F09 的跨轮同一性丢失）；
    或在本层也调一次 release（对象在 `complete_task` 之前就被销毁，第二轮执行落在死对象上）。
    """
    factory = _Factory()
    handler = _handler(factory)
    lease = await handler.prepare_task(_request())

    await _drain(handler.stream_query(_request()))
    assert factory.created == [lease.agent], "有令牌就不该再创建"
    assert factory.destroyed == [], "本层不得释放编排器持有的对象"

    await handler.complete_task(lease)
    assert factory.destroyed == [lease.agent]


async def _drain(stream) -> list[Any]:
    return [chunk async for chunk in stream]
