# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access


"""标准订阅路径上的流引用闸门（`FEAT-017:146`／`:82`）。

## 它守的是什么

权威 `FEAT-017:146` 逐字写「`streamRef` 必须与 `taskId` 一起使用；`streamRef` 不替代
`taskId`」。这句话有两半，而**只有前半句需要服务端强制**：调用方拿到一个流引用之后，
去标准入口订阅那个 Task 时必须把引用带上，服务端据它确认「这次订阅确实来自那次
经总线的调用」。不强制则引用退化成一个纯装饰——签发了、投影里带了，
而任何人拿着 `taskId` 都能订上，`FEAT-017:82`「内部可解析引用」也就没有意义。

## 为什么不能只靠签发

本仓有实证：该服务的解析方法此前**全仓零生产调用点**，只被判据与部署级探针调用。
详设声称强制点是「标准入口订阅路径上的一道切面」，而那道切面在产品代码里不存在。
签发端全绿、解析端全绿、投影里的引用形态也全绿——**没有一条判据会因为
「引用从未被验证过」而红**，因为每一条都在验各自那一段。

## 适用边界：只管经总线创建的 Task

非经总线创建的 Task（客户端直连标准入口建的）从来没有流引用可带，
对它们要求引用等于把标准订阅关掉。上游同法：
`openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-bus-consumer/`
`src/main/java/com/openjiuwen/service/bus/consumer/stream/StreamReferenceSubscriptionAspect.java`
的 `validate` 先判 `admissions.findByTaskId(...).isPresent()`，非总线 Task 一律放行。
"""
from __future__ import annotations

import asyncio
from typing import Optional

import pytest

from agent_runtime.adapters.inbound.a2a.stream_reference_gate import (
    STREAM_REFERENCE_HEADER,
    StreamReferenceGate,
    StreamReferenceRequired,
)
from agent_runtime.adapters.inbound.bus.stream_reference import StreamReferenceService
from agent_runtime.domain.bus.admission import (
    AdmissionKey,
    AdmissionRecord,
    AdmissionState,
)
from agent_runtime.domain.bus.event_types import EventFamily

_TENANT = "t-1"
_TASK = "task-1"


class _Admission:
    """准入存储替身：只回答「这个 Task 是不是经总线建的」。"""

    def __init__(self, known: Optional[dict] = None) -> None:
        self.known = known or {}
        self.lookups: list[tuple[str, str]] = []

    async def find_by_task_id(self, tenant_id: str, task_id: str):
        self.lookups.append((tenant_id, task_id))
        return self.known.get((tenant_id, task_id))


def _record(task_id: str = _TASK) -> AdmissionRecord:
    return AdmissionRecord(
        key=AdmissionKey(tenant_id=_TENANT, idempotency_key="idem-1"),
        task_id=task_id, family=EventFamily.INVOCATION, correlation_id="corr-1",
        request_digest="d", created_at=0.0, state=AdmissionState.ADMITTED,
    )


class _Inner:
    """被包装的请求处理器替身。"""

    def __init__(self) -> None:
        self.subscribed: list[str] = []
        self.other_calls: list[str] = []

    async def on_subscribe_to_task(self, params, context=None):
        self.subscribed.append(getattr(params, "id", ""))
        yield {"event": "first"}

    async def on_get_task(self, params, context=None):
        self.other_calls.append("on_get_task")
        return {"id": getattr(params, "id", "")}


class _Params:
    def __init__(self, task_id: str = _TASK, tenant: str = "") -> None:
        self.id = task_id
        self.tenant = tenant


class _Ctx:
    def __init__(self, headers: Optional[dict] = None, tenant: str = "") -> None:
        self.state = {"headers": headers} if headers is not None else {}
        self.tenant = tenant


def _gate(*, known=None, references=None, tenant_id: str = _TENANT):
    inner = _Admission(known)
    refs = references if references is not None else StreamReferenceService(ttl_s=60)
    handler = _Inner()
    gate = StreamReferenceGate(
        handler, references=refs,
        # 替身按结构满足端口协议；静态检查只认名义类型，故就地放行。
        admissions=inner,  # type: ignore[arg-type]
        runtime_tenant_id=tenant_id,
    )
    return gate, handler, inner, refs


def _subscribe(gate, params, ctx) -> list:
    async def _drain():
        return [e async for e in gate.on_subscribe_to_task(params, ctx)]

    return asyncio.run(_drain())


class TestBusCreatedTaskRequiresAReference:
    """经总线创建的 Task：订阅必须带有效引用。"""

    def test_a_valid_reference_lets_the_subscription_through(self) -> None:
        """TC-017-037 引用有效 → 订阅照常建立。

        **闸门不是把订阅关掉**：带对引用的调用方要能订上，否则本特性的
        流准备投影（`FEAT-017:49`）签发的引用没有任何用处。
        """
        refs = StreamReferenceService(ttl_s=60)
        ref = refs.issue(tenant_id=_TENANT, task_id=_TASK)
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        events = _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: ref}))

        assert events == [{"event": "first"}]
        assert handler.subscribed == [_TASK]

    def test_a_missing_reference_is_refused(self) -> None:
        """TC-017-038 不带引用 → 拒绝，且**不触达被包装的处理器**。

        **拒绝要发生在放行之前**：先让它订上再拒，流已经开了，
        而调用方那一侧看到的是「订阅成功随后断开」。
        """
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()})

        with pytest.raises(StreamReferenceRequired) as excinfo:
            _subscribe(gate, _Params(), _Ctx({}))

        assert "TASK_NOT_FOUND" in str(excinfo.value) or "not found" in str(excinfo.value).lower()
        assert handler.subscribed == [], "拒绝前订阅已经建立了"

    def test_the_two_refusal_reasons_are_distinguishable_in_the_log(self, caplog) -> None:
        """**「没带引用」与「引用不对」在日志里必须分得开**。

        对外两者都是同一句拒绝（不告知原因，见 `StreamReferenceRequired` 的文档），
        于是**日志是唯一能区分它们的地方**：没带引用多半是调用方没接上本特性，
        引用不对则可能是签发过期、绑错 Task，或者有人在试探。
        两者的排查方向完全不同，而对外表现一模一样。

        **这条同时守住那个早退分支**：去掉它时缺引用会走到引用解析那一支，
        解析空串同样返回否——**拒绝行为不变，判据不会红**（实测确认过这个假锚点）。
        真正变化的是日志，故考核面必须落在日志上。
        """
        import logging

        refs = StreamReferenceService(ttl_s=60)
        wrong = refs.issue(tenant_id=_TENANT, task_id="task-other")
        gate, _, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        with caplog.at_level(logging.WARNING):
            with pytest.raises(StreamReferenceRequired):
                _subscribe(gate, _Params(), _Ctx({}))
            missing_log = caplog.text
            caplog.clear()
            with pytest.raises(StreamReferenceRequired):
                _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: wrong}))
            invalid_log = caplog.text

        assert missing_log and invalid_log, "拒绝没留下可观察事实"
        assert missing_log != invalid_log, (
            "两种拒绝原因的日志一模一样——排查时分不出是没带引用还是引用不对\n"
            f"{missing_log!r}"
        )
        assert "无引用" in missing_log
        assert "校验未通过" in invalid_log

    def test_a_blank_reference_counts_as_missing(self) -> None:
        """空白引用等于没带——网关补一个空头是常见形态。"""
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()})

        with pytest.raises(StreamReferenceRequired):
            _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: "   "}))
        assert handler.subscribed == []

    def test_a_reference_issued_for_another_task_is_refused(self) -> None:
        """**引用绑定的是那一个 Task**，拿另一个 Task 的引用订不上。

        不校验绑定关系时，任何一个合法引用都成了万能钥匙——
        而引用会随投影发给调用方，等于把整个租户的 Task 流都开放了。
        """
        refs = StreamReferenceService(ttl_s=60)
        other = refs.issue(tenant_id=_TENANT, task_id="task-other")
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        with pytest.raises(StreamReferenceRequired):
            _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: other}))
        assert handler.subscribed == []

    def test_a_reference_issued_for_another_tenant_is_refused(self) -> None:
        """跨租户的引用订不上（`FEAT-017:56`）。"""
        refs = StreamReferenceService(ttl_s=60)
        theirs = refs.issue(tenant_id="t-other", task_id=_TASK)
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        with pytest.raises(StreamReferenceRequired):
            _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: theirs}))
        assert handler.subscribed == []

    def test_an_expired_reference_is_refused(self) -> None:
        """过期引用订不上——引用有生存期，过期即失效。"""
        clock = {"now": 1000.0}
        refs = StreamReferenceService(ttl_s=60, now=lambda: clock["now"])
        ref = refs.issue(tenant_id=_TENANT, task_id=_TASK)
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        clock["now"] += 3600
        with pytest.raises(StreamReferenceRequired):
            _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: ref}))
        assert handler.subscribed == []

    def test_no_call_context_at_all_is_refused(self) -> None:
        """连上下文都没有 → 拒绝。

        **不能因为拿不到请求头就放行**：那样任何一条绕过 HTTP 层的调用路径
        都成了闸门的旁路。上游同法（`currentRequest().isEmpty()` 时 busTask 即拒）。
        """
        gate, handler, _, _ = _gate(known={(_TENANT, _TASK): _record()})

        with pytest.raises(StreamReferenceRequired):
            _subscribe(gate, _Params(), None)
        assert handler.subscribed == []


class TestNonBusTaskIsUnaffected:
    """非经总线创建的 Task 不受闸门影响。"""

    def test_a_task_with_no_admission_record_subscribes_without_a_reference(self) -> None:
        """TC-017-039 没有准入记录 → 不要求引用，照常订阅。

        **一律要求引用会把标准订阅关掉**：客户端直连标准入口建的 Task
        从来没有流引用可带，而那是本 runtime 的主路径。
        """
        gate, handler, admissions, _ = _gate(known={})

        events = _subscribe(gate, _Params(), _Ctx({}))

        assert events == [{"event": "first"}]
        assert handler.subscribed == [_TASK]
        assert admissions.lookups == [(_TENANT, _TASK)], "没查准入记录就放行了"

    def test_a_lookup_failure_does_not_close_the_standard_path(self) -> None:
        """准入存储读不通时**放行**，不是拒绝。

        存储故障是运行期常态；把它翻成「订阅一律失败」会让一个旁路组件的
        故障变成主路径的故障。代价是那段时间闸门不生效，**必须留下可观察事实**。
        """
        class _Broken(_Admission):
            async def find_by_task_id(self, tenant_id, task_id):
                raise RuntimeError("存储不可用")

        gate, _, _, _ = _gate()
        gate._admissions = _Broken()  # noqa: SLF001  就地替换，验的是这一条降级路径

        events = _subscribe(gate, _Params(), _Ctx({}))
        assert events == [{"event": "first"}]


class TestTheGateOnlyTouchesSubscription:
    """闸门只拦订阅这一个方法。"""

    def test_other_methods_pass_through_untouched(self) -> None:
        """查询等方法原样转发——闸门管的是订阅路径。"""
        gate, handler, admissions, _ = _gate(known={(_TENANT, _TASK): _record()})

        result = asyncio.run(gate.on_get_task(_Params(), _Ctx({})))

        assert result == {"id": _TASK}
        assert handler.other_calls == ["on_get_task"]
        assert admissions.lookups == [], "非订阅方法也去查了准入记录"

    def test_the_wrapped_handler_is_reachable_for_unknown_attributes(self) -> None:
        """未覆写的属性经转发直达被包装件——不逐个列举方法名。

        协议库的处理器方法面随版本演进，漏一个就让那条路径在包装之后消失。
        """
        gate, handler, _, _ = _gate()
        assert gate.subscribed is handler.subscribed


class TestTenantResolution:
    """租户取值：请求参数优先，回落到 runtime 自身的租户。"""

    def test_the_params_tenant_wins_when_present(self) -> None:
        """请求参数带租户时按它校验——上游同法（`params.tenant()` 非空即用它）。"""
        refs = StreamReferenceService(ttl_s=60)
        ref = refs.issue(tenant_id="t-explicit", task_id=_TASK)
        gate, _, _, _ = _gate(
            known={(_TENANT, _TASK): _record()}, references=refs
        )

        events = _subscribe(
            gate, _Params(tenant="t-explicit"), _Ctx({STREAM_REFERENCE_HEADER: ref})
        )
        assert events == [{"event": "first"}]

    def test_it_falls_back_to_the_runtime_tenant(self) -> None:
        """请求参数不带租户时回落到 runtime 自身的租户。"""
        refs = StreamReferenceService(ttl_s=60)
        ref = refs.issue(tenant_id=_TENANT, task_id=_TASK)
        gate, _, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        events = _subscribe(gate, _Params(), _Ctx({STREAM_REFERENCE_HEADER: ref}))
        assert events == [{"event": "first"}]


class TestHeaderLookupIsCaseInsensitive:
    """请求头按大小写不敏感取——HTTP 头名不区分大小写而字典键区分。"""

    @pytest.mark.parametrize(
        "header_name",
        ["X-A2A-Stream-Ref", "x-a2a-stream-ref", "X-A2A-STREAM-REF"],
    )
    def test_every_casing_of_the_header_is_found(self, header_name) -> None:
        """三种大小写写法**逐个**验。

        **不加这条会有静默拒绝**：客户端按 HTTP 规范用小写头名发过来，
        而字典按原样存——精确匹配下取不到，于是每一次合法订阅都被拒，
        对外表现是「带了引用也订不上」。
        """
        refs = StreamReferenceService(ttl_s=60)
        ref = refs.issue(tenant_id=_TENANT, task_id=_TASK)
        gate, _, _, _ = _gate(known={(_TENANT, _TASK): _record()}, references=refs)

        events = _subscribe(gate, _Params(), _Ctx({header_name: ref}))
        assert events == [{"event": "first"}], f"{header_name} 这种写法没被认出来"
