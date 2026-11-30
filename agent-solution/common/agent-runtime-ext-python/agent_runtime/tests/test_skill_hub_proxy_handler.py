# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,huawei-redefined-outer-name  # 测试替身同名


"""装饰处理器的判据（Feat-Func-005b §3.2、§4.1、§4.2）。

覆盖详设 §12.2 的 T-04（启动失败即阻断就绪）、T-07（移交一次）、T-09（多实例）、
T-10（池为空放行），以及 §12.1 的 V1（请求处理路径上零 Skill Hub 网络调用）、
V7（移交对象是本次执行的框架实例）、V14 的装配一侧（未启用时不套装饰层）。

**期望值来源是独立事实源**：请求期不得访问 Skill Hub 取自上位 `FEAT-005:32` 与
`FEAT-005:135` 的条款原文；「移交给 agent-core 或框架适配入口」取自 `FEAT-005:39`；
装饰而非继承的理由取自详设 §3.2 的模式表。

**这组判据必须能红**：把「协调器先启动、内层后启动」的顺序调换、把请求前的移交
去掉、或让装饰层在协调器为空时仍旧套上，对应判据立刻失败。
"""
from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Optional, Sequence

import pytest

from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.handler import (
    SkillHubProxyHandler,
    wrap_with_skill_hub,
)
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import (
    LocalSkillEntry,
    SkillDownloadReport,
    SkillHubConfig,
    SkillHubError,
    SkillHubErrorCategory,
)
from agent_runtime.tests.doubles import ConformingHandler
from agent_runtime.tests.test_skill_hub_coordinator import (
    FakeInstaller,
    FakeProvider,
    Target,
    _material,
    _pool,
)


class ResolvingHandler(ConformingHandler):
    """内层处理器替身：**同时满足** `AgentHandler` 与可选的目标解析协议。

    这是生产上的真实形态——框架适配件既是执行入口，也是唯一知道「本次执行落在哪个
    实例上」的地方。
    """

    def __init__(self, target: Optional[object] = None) -> None:
        super().__init__()
        self.target = target

    async def resolve_skill_target(self) -> Optional[object]:
        self.calls.append("resolve_skill_target")
        return self.target


def _coordinator(tmp_path: Path, entries: Sequence[LocalSkillEntry], installer) -> SkillHubCoordinator:
    provider = FakeProvider(
        reports=[SkillDownloadReport(entries=tuple(entries), complete=True)]
    )
    return SkillHubCoordinator(
        provider=provider,
        installer=installer,
        config=SkillHubConfig(enabled=True, endpoint="https://hub.invalid", local_dir=str(tmp_path)),
        token=SecretValue(""),
    )


def _request() -> ServeRequest:
    return ServeRequest.of_text("问一句", conversation_id="conv-1")


# ── 生命周期 ────────────────────────────────────────────────────────────


async def test_start_takes_material_before_starting_the_inner_handler(tmp_path):
    """启动顺序：先取材、后启内层。**顺序不可换**——内层一旦可服务，请求就可能到达，
    而那时材料还没就位，首个请求会白跑一次移交。
    """
    a = _material(tmp_path, "alpha")
    inner = ResolvingHandler(Target())
    installer = FakeInstaller()
    coord = _coordinator(tmp_path, [a], installer)
    handler = SkillHubProxyHandler(inner=inner, coordinator=coord)

    await handler.start()

    assert await _pool(coord, installer) == (a.local_path,)
    assert inner.calls == ["start"]
    await handler.stop()


async def test_t04_fatal_fetch_failure_blocks_the_inner_handler_start(tmp_path):
    """取材以致命分类失败时启动中止，**内层处理器一次都不被启动**（V8、`FEAT-005:40`）。

    这是「就绪探测始终不通过」在装饰层的落点：内层没起来，宿主的启动流程就没走完。

    `FEAT-005:150` 把同一件事写成对实现的约束——required 的非取材类失败**必须阻断**
    ready。判据锁的是它最外层的可观察形态：不是「记了一条错误日志」，而是执行 SPI
    的内层一次都没被启动，因而宿主无从对外提供服务。
    """
    inner = ResolvingHandler(Target())
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.AUTH_FAILED, "已脱敏")]
    )
    coord = SkillHubCoordinator(
        provider=provider,
        installer=FakeInstaller(),
        config=SkillHubConfig(enabled=True, endpoint="https://hub.invalid", local_dir=str(tmp_path)),
        token=SecretValue(""),
    )
    handler = SkillHubProxyHandler(inner=inner, coordinator=coord)

    with pytest.raises(SkillHubError):
        await handler.start()

    assert inner.calls == []


async def test_stop_releases_inner_first_then_the_coordinator(tmp_path):
    """关停顺序与启动相反：先停内层（排水），再释放取材侧的连接资源。"""
    inner = ResolvingHandler(Target())
    coord = _coordinator(tmp_path, [], FakeInstaller())
    handler = SkillHubProxyHandler(inner=inner, coordinator=coord)
    await handler.start()

    await handler.stop()

    provider = coord._provider  # type: ignore[attr-defined]
    assert inner.calls[-1] == "stop"
    assert provider.calls[-1] == "stop"


# ── 请求期移交 ──────────────────────────────────────────────────────────


async def test_t07_material_is_handed_over_once_across_requests(tmp_path):
    """同一实例连发三次请求，移交实现只被调一次（V16 在装饰层的落点）。"""
    a = _material(tmp_path, "alpha")
    target = Target()
    inner = ResolvingHandler(target)
    installer = FakeInstaller()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [a], installer))
    await handler.start()

    for _ in range(3):
        await handler.query(_request())

    assert len(installer.calls) == 1
    assert installer.calls[0][0] is target
    await handler.stop()


async def test_stream_query_also_hands_over_and_passes_frames_through(tmp_path):
    """流式入口同样触发移交，且**不改内层处理器产出的任何一帧**。"""
    a = _material(tmp_path, "alpha")
    inner = ResolvingHandler(Target())
    installer = FakeInstaller()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [a], installer))
    await handler.start()

    frames = [chunk async for chunk in handler.stream_query(_request())]
    direct = [chunk async for chunk in ResolvingHandler().stream_query(_request())]

    assert len(installer.calls) == 1
    assert [f.type for f in frames] == [f.type for f in direct]
    assert [f.data for f in frames] == [f.data for f in direct]
    await handler.stop()


async def test_v7_handover_target_is_the_instance_the_inner_handler_resolved(tmp_path):
    """移交对象是内层处理器解析出来的那个实例，不是别的对象（V7）。"""
    a = _material(tmp_path, "alpha")
    target = Target()
    inner = ResolvingHandler(target)
    installer = FakeInstaller()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [a], installer))
    await handler.start()

    await handler.query(_request())

    assert installer.calls[0][0] is target
    await handler.stop()


async def test_t10_empty_pool_lets_the_request_through(tmp_path):
    """材料池为空：不调移交实现，请求照常返回——降级态下的常态（T-10）。"""
    inner = ResolvingHandler(Target())
    installer = FakeInstaller()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [], installer))
    await handler.start()

    response = await handler.query(_request())

    assert installer.calls == []
    assert response.result is not None
    await handler.stop()


async def test_unresolvable_target_lets_the_request_through(tmp_path):
    """内层解析不出实例：记诊断并放行，请求照常处理（§4.2.1 分支条件第二行）。"""
    a = _material(tmp_path, "alpha")
    inner = ResolvingHandler(None)
    installer = FakeInstaller()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [a], installer))
    await handler.start()

    response = await handler.query(_request())

    assert installer.calls == []
    assert response.result is not None
    await handler.stop()


async def test_inner_without_target_resolver_lets_the_request_through(tmp_path):
    """内层根本不实现可选的目标解析协议：同样放行，不抛属性错误。

    **这正是把它做成独立可选协议而不是往执行 SPI 上加方法的理由**：不是每种框架
    适配件都拿得到可接收 skill 的实例，往端口上加方法会让全部实现为一个特性买单。
    """
    a = _material(tmp_path, "alpha")
    inner = ConformingHandler()  # 只满足执行 SPI，没有目标解析
    installer = FakeInstaller()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [a], installer))
    await handler.start()

    response = await handler.query(_request())

    assert installer.calls == []
    assert response.result is not None
    await handler.stop()


async def test_v1_no_hub_access_happens_on_the_request_path(tmp_path):
    """**整个请求处理路径上对 Provider 零调用**（V1，`FEAT-005:32`、`FEAT-005:135`）。

    这条是本特性最硬的一条对外行为承诺：用户 query 请求过程中不发起任何 Skill Hub
    调用。判据的判法是记下启动后的调用痕迹，再跑请求，比对痕迹一字未变。

    **`FEAT-005:147`「不得把当前版本扩展为请求级动态 skill 获取」的落点也在这里**：
    那条下游约束的外部可观察面，就是请求处理路径上有没有 Hub 调用。
    """
    a = _material(tmp_path, "alpha")
    installer = FakeInstaller()
    coord = _coordinator(tmp_path, [a], installer)
    handler = SkillHubProxyHandler(inner=ResolvingHandler(Target()), coordinator=coord)
    await handler.start()
    provider = coord._provider  # type: ignore[attr-defined]
    after_start = list(provider.calls)

    await handler.query(_request())
    async for _ in handler.stream_query(_request()):
        pass

    assert provider.calls == after_start
    await handler.stop()


async def test_install_failure_fails_this_request_then_lets_the_next_through(tmp_path):
    """移交未生效：本次请求失败；同一实例的后续请求照常处理（T-08）。

    **`installer.calls` 的期望 2026-09-10 由 1 改为 2**：原来断言移交实现只被调过
    一次，等于把「失败即永久放弃」锁成了期望，而权威第 128 行要的是
    「Agent 已降级 ready 时保持该 skill 不可用并**继续诊断和重试**」。
    这一条不变的是「后续请求照常处理、不重复抛」——那由「只在第一次失败时抛」守着。
    """
    a = _material(tmp_path, "alpha")
    inner = ResolvingHandler(Target())
    installer = FakeInstaller(fail_times=1)
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [a], installer))
    await handler.start()

    with pytest.raises(SkillHubError):
        await handler.query(_request())
    response = await handler.query(_request())

    assert response.result is not None
    assert len(installer.calls) == 2, "第二次请求要再试一次移交，不是永久放弃"
    await handler.stop()


# ── 透传与装配 ──────────────────────────────────────────────────────────


async def test_decorator_passes_through_the_rest_of_the_execution_spi(tmp_path):
    """执行 SPI 的其余方法原样透传，装饰层**不改内层处理器的任何语义**。"""
    inner = ResolvingHandler(Target())
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [], FakeInstaller()))

    assert handler.agent_id == inner.agent_id
    assert handler.priority == inner.priority
    assert handler.is_healthy() is True
    await handler.clear_session("conv-9")
    assert "clear_session:conv-9" in inner.calls
    assert isinstance(handler, AgentHandler)


def test_v14_wrap_returns_the_inner_handler_untouched_without_a_coordinator():
    """协调器为空即**不套装饰层**：对象图与没有本特性时逐字相同（V14、T-19）。

    这是「未配置本特性时，runtime 的启动、请求处理与关停行为与没有本特性时逐字相同」
    这条承诺的落点。回落到「套一层什么都不做的装饰」不等价——那仍多一层对象、
    多一次方法调用，且日后有人往里加一行就变成了对所有部署生效。
    """
    inner = ConformingHandler()

    assert wrap_with_skill_hub(inner, None) is inner


def test_wrap_returns_a_decorator_when_a_coordinator_is_given(tmp_path):
    """给了协调器才套装饰层。"""
    inner = ConformingHandler()
    wrapped = wrap_with_skill_hub(inner, _coordinator(tmp_path, [], FakeInstaller()))

    assert wrapped is not inner
    assert isinstance(wrapped, SkillHubProxyHandler)


def test_case13_proxy_forwards_set_response_metadata_provider(tmp_path):
    # 用例 13：skillhub 转发集合含新注入口——代理层把 set_response_metadata_provider 原样转给内层
    class _Inner:

        def __init__(self) -> None:
            self._provider = None

        def set_response_metadata_provider(self, provider) -> None:
            self._provider = provider

    inner = _Inner()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [], FakeInstaller()))
    provider = object()
    handler.set_response_metadata_provider(provider)  # 经 __getattr__ 转发给内层
    assert inner._provider is provider, "代理层应把注入口原样转发给内层处理器"


def test_case13_proxy_does_not_forward_unlisted_attr(tmp_path):
    # 不在名单里的注入口不转发（内层没有、名单里没有，照常报属性不存在）
    inner = ConformingHandler()
    handler = SkillHubProxyHandler(inner=inner, coordinator=_coordinator(tmp_path, [], FakeInstaller()))
    with pytest.raises(AttributeError):
        handler.set_nonexistent_injection_point  # noqa: B018  故意访问


@pytest.mark.anyio


async def test_skillhub_wrapper_aclose_propagates():
    """A4：SkillHub 包装器 stream_query 的 aclose 传播到内部流。

    经 handler.stream_query 取帧，aclose 返回前标记已追加。
    变异（去掉 await aclose()）必须红。
    """

    closed = []

    class _InnerStream:

        def __init__(self, chunks):
            self._chunks = list(chunks)
            self._idx = 0

        def __aiter__(self):
            return self

        async def __anext__(self):
            if self._idx >= len(self._chunks):
                raise StopAsyncIteration
            c = self._chunks[self._idx]
            self._idx += 1
            return c

        async def aclose(self):
            closed.append(True)

    class _FakeInner:
        @staticmethod

        def stream_query(request):
            return _InnerStream([QueryChunk.of_chunk({"text": "skill"})])

    handler = SkillHubProxyHandler.__new__(SkillHubProxyHandler)
    handler._inner = _FakeInner()

    async def _noop_hand_over():
        pass
    handler._hand_over = _noop_hand_over

    results = []
    gen = handler.stream_query(ServeRequest(conversation_id="c-a4"))
    try:
        async for chunk in gen:
            results.append(chunk)
    finally:
        aclose = getattr(gen, "aclose", None)
        if callable(aclose):
            await aclose()

    assert len(results) == 1, f"应产出 1 帧: {len(results)}"
    assert closed == [True], f"aclose 应已追加标记: {closed}"


@pytest.mark.anyio


async def test_skillhub_wrapper_no_aclose_inner_completes():
    """A4 补充：内层流无 aclose 时包装器正常耗尽、不抛异常。"""

    class _NoAcloseInner:

        def __init__(self, chunks):
            self._chunks = list(chunks)
            self._idx = 0

        def __aiter__(self):
            return self

        async def __anext__(self):
            if self._idx >= len(self._chunks):
                raise StopAsyncIteration
            c = self._chunks[self._idx]
            self._idx += 1
            return c

    class _FakeInner:
        @staticmethod

        def stream_query(request):
            return _NoAcloseInner([QueryChunk.of_chunk({"text": "skill"})])

    handler = SkillHubProxyHandler.__new__(SkillHubProxyHandler)
    handler._inner = _FakeInner()

    async def _noop_hand_over():
        pass
    handler._hand_over = _noop_hand_over

    results = []
    gen = handler.stream_query(ServeRequest(conversation_id="c-a4b"))
    try:
        async for chunk in gen:
            results.append(chunk)
    finally:
        aclose = getattr(gen, "aclose", None)
        if callable(aclose):
            await aclose()

    assert len(results) == 1, "无 aclose 内层流应正常耗尽"


class _CloseFailingInner:

    def __init__(self, frames, raise_in_iter=None):
        self._it = iter(frames)
        self._raise = raise_in_iter

    def __aiter__(self):
        return self

    async def __anext__(self):
        try:
            return next(self._it)
        except StopIteration:
            if self._raise is not None:
                raise self._raise from None
            raise StopAsyncIteration from None

    async def aclose(self):
        raise RuntimeError("关闭失败")


def test_k2sh_success_path_close_failure_is_warning_only():
    """K2: SkillHub 包装器成功路径，关闭异常只记警告（不改变请求结果）。

    源流已正常走完、关闭时抛异常只记警告，不把成功请求改成失败（§2.3.1 / §1.2，
    主控 ee756ba1）。帧照常交付、不抛异常。

    变异：skillhub/handler.py 的 finally 成功路径分支还原成
    抛关闭失败异常（候选变异 `raise RuntimeError(...) from close_exc`）即红。
    """

    def _wrapper(inner_stream):
        class _FakeInner:
            @staticmethod

            def stream_query(request):
                return inner_stream
        h = SkillHubProxyHandler.__new__(SkillHubProxyHandler)
        h._inner = _FakeInner()

        async def _noop():
            pass
        h._hand_over = _noop
        return h

    h = _wrapper(_CloseFailingInner([QueryChunk.of_chunk({"text": "skill"})]))

    async def go():
        results = []
        async for _ in h.stream_query(ServeRequest.of_text("q", conversation_id="c")):
            results.append(1)
        return results
    # 成功路径：关闭失败只记警告（不抛异常），帧照常交付、不把成功改成失败
    results = asyncio.run(go())
    assert len(results) == 1, f"成功请求应照常交付 1 帧：{results!r}"


def test_k2sh_error_path_main_exception_kept_with_note():
    """K2: SkillHub 包装器错误路径，主异常保留且关闭失败记 add_note。

    变异：skillhub/handler.py 里 handle_stream_close_failure 换成 pass 即红。
    """

    def _wrapper(inner_stream):
        class _FakeInner:
            @staticmethod

            def stream_query(request):
                return inner_stream
        h = SkillHubProxyHandler.__new__(SkillHubProxyHandler)
        h._inner = _FakeInner()

        async def _noop():
            pass
        h._hand_over = _noop
        return h

    h = _wrapper(_CloseFailingInner(
        [QueryChunk.of_chunk({"text": "skill"})],
        raise_in_iter=ValueError("主路径失败"),
    ))

    async def go():
        async for _ in h.stream_query(ServeRequest.of_text("q", conversation_id="c")):
            pass
    with pytest.raises(ValueError, match="主路径失败") as ei:
        asyncio.run(go())
    notes = getattr(ei.value, "__notes__", [])
    assert any("关闭源流时又抛出 RuntimeError" in n for n in notes), notes
