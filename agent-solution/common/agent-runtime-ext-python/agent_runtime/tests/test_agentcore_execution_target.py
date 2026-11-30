# coding: utf-8
# pylint: disable=protected-access
"""执行对象单一取法的判据（Feat-DFX-003b §C03、§4.4「安装目标的取法」）。

判据对象：`_AgentCoreRuntimeHandler._execution_target()`。详设原文把它定成「取这个
对象的**单一取法**」，本篇恒为 `resolve_skill_target()` 的结果，`Feat-Func-*b` 的
对象工厂篇在这一处扩展「配了工厂时取任务对象」。

**期望值只从详设取，不由实现归纳**：返回值就是 `resolve_skill_target()` 的返回值，
且**每轮都现取**——详设 §4.4 明写「运行时每次运行再取一次」，把结果缓存下来会让
对象工厂篇的扩展点失去时相（它要按当轮的任务对象作答）。

**这组判据必须能红**：把方法体改成返回 `None`、或改成构造期快照，两处断言分别失败。
"""
from __future__ import annotations

import pytest


class FakeResourceMgr:
    """资源管理器替身：记录被问了几次，按调用序号返回不同对象。"""

    def __init__(self) -> None:
        self.asked: list[str] = []
        self._targets: list[object] = []
        self.workflow_asked: list[str] = []
        self.workflow_target: object = None
        self.get_agent_raises: BaseException | None = None
        self.has_workflow = False  # 子类探测会先看 get_workflow，没有才看 has_workflow

    def enqueue(self, target: object) -> None:
        self._targets.append(target)

    async def get_agent(self, agent_id: str):
        self.asked.append(agent_id)
        if self.get_agent_raises is not None:
            raise self.get_agent_raises
        if self._targets:
            return self._targets.pop(0)
        return None

    async def get_workflow(self, agent_id: str):
        self.workflow_asked.append(agent_id)
        return self.workflow_target


class FakeInstaller:
    """安装件替身：只记录被装了哪个对象。"""

    def __init__(self) -> None:
        self.installed: list[object] = []

    async def install(self, agent):
        self.installed.append(agent)
        return True


class FakeRunner:
    def __init__(self, resource_mgr=None) -> None:
        if resource_mgr is not None:
            self.resource_mgr = resource_mgr


def _handler(runner):
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    return AgentCoreHandler(agent_id="agent-1", runner=runner)


@pytest.mark.asyncio
async def test_execution_target_is_the_registered_agent_object():
    """目标就是宿主登记的那个智能体对象（详设 §C03「恒为 resolve_skill_target() 取到的对象」）。"""
    mgr = FakeResourceMgr()
    registered = object()
    mgr.enqueue(registered)

    target = await _handler(FakeRunner(mgr))._execution_target()

    assert target is registered
    assert mgr.asked == ["agent-1"]


@pytest.mark.asyncio
async def test_execution_target_resolves_afresh_each_call():
    """每次调用都现取，不是构造期快照（详设 §4.4「运行时每次运行再取一次」）。

    同一处理器连着取两次，第二次必须拿到资源管理器当次给出的对象——
    缓存下来就会拿到第一次那个。
    """
    mgr = FakeResourceMgr()
    first, second = object(), object()
    mgr.enqueue(first)
    mgr.enqueue(second)
    handler = _handler(FakeRunner(mgr))

    assert await handler._execution_target() is first
    assert await handler._execution_target() is second
    assert len(mgr.asked) == 2


@pytest.mark.asyncio
async def test_execution_target_returns_none_when_resolution_fails():
    """取不到时返回空而不抛（沿用 `resolve_skill_target` 的契约；空值的歧义由安装点处置）。"""
    handler = _handler(FakeRunner())
    assert await handler._execution_target() is None

# ── T88：取不到安装目标的四格 + 目标非空的对照格（详设判据表 T88） ──────


@pytest.mark.asyncio
async def test_t88_missing_resource_mgr_raises():
    """① 资源管理器缺失 → 抛出，本次执行失败，不降级为无护栏。"""
    from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (
        GuardrailAssemblyError,
    )

    handler = _handler(FakeRunner())  # 无 resource_mgr
    handler.set_guardrail(FakeInstaller())
    with pytest.raises(GuardrailAssemblyError):
        await handler._install_guardrail()


@pytest.mark.asyncio
async def test_t88_get_agent_raises_propagates_as_assembly_error():
    """② `get_agent` 抛出 → 同样落成装配失败（`resolve_skill_target` 吞掉后返回空）。"""
    from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (
        GuardrailAssemblyError,
    )

    mgr = FakeResourceMgr()
    mgr.get_agent_raises = RuntimeError("资源管理器取用失败")
    handler = _handler(FakeRunner(mgr))
    handler.set_guardrail(FakeInstaller())
    with pytest.raises(GuardrailAssemblyError):
        await handler._install_guardrail()


@pytest.mark.asyncio
async def test_t88_agent_and_workflow_both_empty_raises():
    """③ `get_agent` 与 `get_workflow` 都答空 → 抛出。"""
    from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (
        GuardrailAssemblyError,
    )

    handler = _handler(FakeRunner(FakeResourceMgr()))
    handler.set_guardrail(FakeInstaller())
    with pytest.raises(GuardrailAssemblyError):
        await handler._install_guardrail()


@pytest.mark.asyncio
async def test_t88_workflow_target_skips_with_warning(caplog):
    """④ 登记的是工作流 → 跳过安装并记警告，请求照常执行。"""
    import logging

    mgr = FakeResourceMgr()
    mgr.workflow_target = object()
    installer = FakeInstaller()
    handler = _handler(FakeRunner(mgr))
    handler.set_guardrail(installer)

    with caplog.at_level(logging.WARNING):
        await handler._install_guardrail()  # 不抛 = 请求照常

    assert installer.installed == [], "工作流格不得安装"
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "登记对象是工作流" in logged, f"警告要点名原因：{logged}"


@pytest.mark.asyncio
async def test_t88_install_does_not_query_workflow_when_target_present():
    """对照格：目标非空时，安装期间 `get_workflow` 查询次数为 0。"""
    mgr = FakeResourceMgr()
    target = object()
    mgr.enqueue(target)
    mgr.workflow_target = object()  # 即便登记表里真有工作流，也不该被问到
    installer = FakeInstaller()
    handler = _handler(FakeRunner(mgr))
    handler.set_guardrail(installer)

    await handler._install_guardrail()

    assert installer.installed == [target]
    assert mgr.workflow_asked == [], "目标非空时不得查工作流（§4.4）"


@pytest.mark.asyncio
async def test_uninjected_installer_is_a_no_op():
    """未注入安装件 → 无操作，且**不触发任何资源查询**（护栏未启用的部署零行为）。"""
    mgr = FakeResourceMgr()
    mgr.enqueue(object())
    handler = _handler(FakeRunner(mgr))

    await handler._install_guardrail()

    assert mgr.asked == []
    assert mgr.workflow_asked == []


# ── T93：安装目标就是单一取法的返回值，且只问一次资源管理器（判据表 T93） ──


@pytest.mark.asyncio
async def test_t93_install_target_is_the_execution_target_and_agent_asked_once():
    """安装目标就是 `_execution_target()` 返回的对象；安装期间 `get_agent` 查询恰 1 次。"""
    mgr = FakeResourceMgr()
    target = object()
    mgr.enqueue(target)
    spy: list[object] = []
    handler = _handler(FakeRunner(mgr))
    installer = FakeInstaller()
    handler.set_guardrail(installer)

    original = handler._execution_target

    async def recording(task_agent=None, point=""):
        value = await original(task_agent, point)
        spy.append(value)
        return value

    handler._execution_target = recording  # type: ignore[method-assign]
    await handler._install_guardrail()

    assert spy == [target], "安装点必须经 `_execution_target()` 取目标"
    assert installer.installed == [target]
    assert len(mgr.asked) == 1, f"安装期间 get_agent 只许问 1 次：{mgr.asked}"
    assert mgr.workflow_asked == []

# ── 安装点在执行入口里的位置（详设 §4.4：永久轨之后、请求级轨之前） ─────


@pytest.mark.asyncio
async def test_install_point_runs_after_permanent_rails_before_request_rails():
    """顺序判据：永久轨（远端工具）→ 护栏安装 → 请求级轨（端侧工具、轨迹）。

    **顺序不可换**：护栏装的是实例级 Rail 链，请求级轨绑的是本次请求的工具面；
    把护栏挪到请求级轨之后（或永久轨之前），详设 §4.4 的两处理由都失效。
    判据只记录调用次序，不驱动真实执行。
    """
    from agent_runtime.domain.context import ServeRequest

    mgr = FakeResourceMgr()
    mgr.enqueue(object())
    handler = _handler(FakeRunner(mgr))
    handler.set_guardrail(FakeInstaller())
    order: list[str] = []

    async def _remote(task_agent=None):
        order.append("permanent_rails")

    async def _bind(_request, task_agent=None):
        order.append("request_rails")
        return _Binding()

    class _Binding:
        async def close(self):
            return None

    class _Trajectory:
        async def close(self):
            return None

    async def _bind_trajectory(_request, task_agent=None):
        order.append("trajectory")
        return _Trajectory()

    original_install_guardrail = handler._install_guardrail

    async def _guardrail(task_agent=None):
        order.append("guardrail")
        await original_install_guardrail(task_agent)

    handler._install_remote_tools = _remote  # type: ignore[method-assign]
    handler._install_guardrail = _guardrail  # type: ignore[method-assign]
    handler._bind_client_tools = _bind  # type: ignore[method-assign]
    handler._bind_trajectory = _bind_trajectory  # type: ignore[method-assign]

    async def _stream_query(_request, task_agent=None, lease=None):
        return
        yield  # pragma: no cover

    handler._stream_query = _stream_query  # type: ignore[method-assign]

    _ = [c async for c in handler.stream_query(ServeRequest.of_text("q", conversation_id="c"))]

    assert order == ["permanent_rails", "guardrail", "request_rails", "trajectory"], order


# ── 注入口的透传（Skill Hub 代理；详设 §11.3 同一集合字面量） ────────────


def test_skillhub_proxy_forwards_the_guardrail_injection_point():
    """装配入口按名字探测注入口，代理层必须原样转给内层，否则护栏在代理部署下静默缺席。"""
    from agent_runtime.adapters.outbound.skillhub.handler import _FORWARDED_INJECTION_POINTS

    assert "set_guardrail" in _FORWARDED_INJECTION_POINTS


# ── T09：非流式聚合遇取消帧（详设 §4.2.4、判据表 T09） ──────────────────
#
# 期望值取自上游：`JAVA:JiuwenCoreAgentHandler.toQueryResponse` 的非流式结果是
# `{"role": "assistant", "content": 终答}`，`JAVA:GuardrailCancelSignal.onQuery` 复制原结果全部键
# 再加 `"_cancel": {"reason": ...}`——取消之前的终答保留在 `content`，不由实现归纳。


@pytest.mark.asyncio
async def test_t09_aggregate_stream_keeps_the_answer_so_far_beside_the_cancel_key():
    """取消帧 → 聚合返回 `{"role": "assistant", "content": 取消之前的终答, "_cancel": {"reason": 原因}}`。

    怎样才会失败：遇取消帧只返回 `{"_cancel": ...}`，把取消之前已经聚合的正文丢掉。
    """
    from agent_runtime.domain.aggregate import aggregate_stream
    from agent_runtime.domain.result import QueryChunk

    async def _chunks():
        yield QueryChunk.of_chunk({"content": "取消前的一半"})
        yield QueryChunk.of_cancel("用户取消")

    result = await aggregate_stream(_chunks())

    assert result == {
        "role": "assistant", "content": "取消前的一半", "_cancel": {"reason": "用户取消"},
    }, result


@pytest.mark.asyncio
async def test_t09_cancel_after_final_answer_still_cancels():
    """取消帧排在终答之后：仍返回取消键，终答保留在 `content`（§4.2.2 第 18 行、§4.2.4）。"""
    from agent_runtime.domain.aggregate import aggregate_stream
    from agent_runtime.domain.result import QueryChunk

    async def _chunks():
        yield QueryChunk.of_final_answer("完整答案")
        yield QueryChunk.of_cancel("护栏确认处取消")

    result = await aggregate_stream(_chunks())

    assert result == {
        "role": "assistant", "content": "完整答案", "_cancel": {"reason": "护栏确认处取消"},
    }, result


@pytest.mark.asyncio
async def test_t09_stream_without_cancel_still_returns_text():
    """对照格：没有取消帧的流照旧返回字符串，形态不变。"""
    from agent_runtime.domain.aggregate import aggregate_stream
    from agent_runtime.domain.result import QueryChunk

    async def _chunks():
        yield QueryChunk.of_chunk({"content": "半"})
        yield QueryChunk.of_chunk({"content": "句"})

    assert await aggregate_stream(_chunks()) == "半句"


@pytest.mark.asyncio
async def test_t09_processor_query_carries_the_cancel_mapping():
    """处理器 `query`（非流式）把取消映射原样放进 `QueryResponse.result`。

    载荷取自 `QueryResponse.result` 的声明类型 `Any`（详设 §4.2.4 明写随之为该映射）。
    """
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.domain.result import QueryChunk

    handler = _handler(FakeRunner(FakeResourceMgr()))

    async def _stream(_request):
        yield QueryChunk.of_chunk({"content": "取消前"})
        yield QueryChunk.of_cancel("用户取消")

    handler.stream_query = _stream  # type: ignore[method-assign]

    response = await handler.query(ServeRequest.of_text("q", conversation_id="c"))

    assert response.result == {
        "role": "assistant", "content": "取消前", "_cancel": {"reason": "用户取消"},
    }, response.result
    assert response.metadata is None, response.metadata


@pytest.mark.asyncio
async def test_t43_proxy_guardrail_injection_reaches_the_inner_handler():
    """T43 行为级：经 `SkillHubProxyHandler` 注入护栏，真到达内层处理器（详设 §11.3）。

    只断言名单里有没有那个名字是不够的——名单在、转发路径断（`__getattr__` 被本类
    自己的成员遮蔽、或内层没有该注入口）时，护栏在代理部署下静默缺席。这里用真代理
    包真处理器，断言内层收到了同一个安装件。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
    from agent_runtime.adapters.outbound.skillhub.handler import SkillHubProxyHandler

    class _Coordinator:
        verified_paths: tuple[str, ...] = ()

        async def verify_materials(self, *_a, **_kw):
            return ()

    inner = AgentCoreHandler(agent_id="agent-1", runner=FakeRunner(FakeResourceMgr()))
    proxy = SkillHubProxyHandler(inner=inner, coordinator=_Coordinator())
    installer = FakeInstaller()

    proxy.set_guardrail(installer)

    assert inner._guardrail_installer is installer, "代理层必须把安装件转给内层"
