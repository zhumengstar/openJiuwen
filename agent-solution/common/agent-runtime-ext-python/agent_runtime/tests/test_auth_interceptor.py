# coding: utf-8
"""认证头拦截器与共享路径（Feat-Func-043b M4b1：§4.3.2 拦截器/重定向行、§4.5、
T29–T31、T34 漂移例、T35/T36 扩展次数、E23 注入扩展后、E24 门控）。

判据：只注入认证扩展的目标（无目标 TLS）经共享工厂建真实客户端、四种调用都带
认证头、不建专属客户端；空材料不装拦截器；扩展每目标每进程成功一次、参数含
Card 选出地址；扩展事后改材料不影响已注入头；协议库实际地址与选定不符即
``client_build/address_mismatch``（丢弃、不关闭、不缓存）；注入扩展后所有端点
被接管（E23 范围）；auth-only 目标 http 调用地址合法（E24 只门控 TLS 目标）；
共享客户端开跨来源重定向且注入扩展 → 登记时 WARNING；Card 地址与发现基址来源
不同 → 启动 WARNING、只记来源（§9.1，M4b2 从首次使用搬家）。
"""

from __future__ import annotations

import asyncio
from typing import Any, Optional
from urllib.parse import urlunsplit

import httpx
import pytest
from a2a.client.client import ClientCallContext
from a2a.client.interceptors import BeforeArgs
from a2a.types.a2a_pb2 import AgentCard

from agent_runtime.adapters.outbound.security.outbound_security import (
    OutboundSecurity,
)
from agent_runtime.adapters.outbound.security.tls_material import (
    TlsConfigError,
    validate_endpoints,
)
from agent_runtime.ports.external_auth import AuthMaterial
from agent_runtime.ports.outbound_security import (
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
)
from agent_runtime.tests.test_outbound_security_adapter import (
    _RecordingAuthenticator,
    _StubRealClient,
    _trusted_ca_tls,
)


@pytest.fixture(name="tls_settings")
def _tls_settings_fixture(tmp_path) -> TlsSettings:
    """需要 TLS 材料的用例按参数 ``tls_settings`` 引用（材料构造与出站安全件装配用例同源）。"""
    return _trusted_ca_tls(tmp_path)


# ────────────────────────── 桩 ──────────────────────────


class _RecFactory:
    """共享/专属工厂桩：记录 create 次数、拦截器列表与最后返回的真实客户端。"""

    def __init__(self, real: Any):
        self.real = real
        self.created = 0
        self.interceptor_lists: list[Any] = []

    def create(self, card, interceptors=None):
        self.created += 1
        self.interceptor_lists.append(interceptors)
        return self.real


class _ClosingReal:
    """带 close 记录的真实客户端桩（断言「丢弃时不调它的关闭」）。"""

    def __init__(self):
        self.closed = False

    async def aclose(self) -> None:
        self.closed = True

    def close(self) -> None:
        self.closed = True

    async def get_task(self, request, *, context=None):
        return ("task", request)


class _MismatchTransportReal:
    """协议库客户端桩：私有传输链的实际地址与 Card 选出不符（T34 漂移例）。"""

    class _Transport:
        def __init__(self, url: str):
            self.url = url

    def __init__(self, actual_url: str):
        self._transport = self._Transport(actual_url)
        self.closed = False

    def close(self) -> None:
        self.closed = True

    async def get_task(self, request, *, context=None):
        return ("task", request)


def _card(url: str, *, protocol: str = "JSONRPC", version: str = "1.0") -> AgentCard:
    c = AgentCard()
    c.name = "x"
    i = c.supported_interfaces.add()
    i.protocol_binding = protocol
    i.protocol_version = version
    i.url = url
    return c


def _auth_only(
    target: str = "t-auth",
    url: str = "https://base/",
    *,
    shared: httpx.AsyncClient | None = None,
    **auth,
) -> tuple:
    """只注入认证扩展（无 TLS）的登记：返回 (security, target, shared, factory, real)。"""
    shared = shared or httpx.AsyncClient(timeout=httpx.Timeout(3.0))
    real = _StubRealClient()
    factory = _RecFactory(real)
    sec = OutboundSecurity(
        global_tls=GlobalTlsSettings(),
        authenticator=_RecordingAuthenticator(**auth) if auth else None,
    )
    t = sec.register_target(
        target_id=target,
        url=url,
        tls=None,
        shared_client=shared,
        shared_factory=factory,
        shared_config=object(),
        make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
    )
    assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    assert t is not None
    return sec, t, shared, factory, real


# ────────────────────────── T29：共享路径四调用带认证头 ──────────────────────────


def test_auth_only_target_uses_shared_factory_and_injects_interceptor(tls_settings) -> None:
    shared0 = httpx.AsyncClient(timeout=httpx.Timeout(3.0), headers={"X-Host-Default": "kept"})
    sec, t, shared, factory, real = _auth_only(
        result=AuthMaterial(headers={"X-Api-Key": "tok"}), shared=shared0
    )
    assert t.dedicated_client is None  # noqa: SLF001  不建专属客户端
    assert t.has_tls is False
    # 没有专属客户端：登记过的目标一律沿用共享客户端
    assert all(x.dedicated_client is None for x in sec.targets.values())

    proxy = t.client(_card("https://card-addr/"))
    asyncio.run(proxy.get_task(object()))

    assert factory.created == 1  # 真实客户端由共享工厂创建
    assert len(factory.interceptor_lists[0]) == 1  # 非空材料装拦截器
    itc = factory.interceptor_lists[0][0]

    # 拦截器行为：并入拷贝、换进 args.context、不改调用方对象
    orig = ClientCallContext(service_parameters={"a": "b"})
    assert t.card is not None, "本用例的 Card 用来建拦截器，必须是同一张卡"
    card = t.card
    args = BeforeArgs(input=object(), method="m", agent_card=card, context=orig)
    asyncio.run(itc.before(args))
    assert args.context is not orig
    assert args.context is not None
    assert args.context.service_parameters == {"a": "b", "X-Api-Key": "tok"}
    assert orig.service_parameters == {"a": "b"}
    # 没传上下文时自建
    args2 = BeforeArgs(input=object(), method="m", agent_card=card, context=None)
    asyncio.run(itc.before(args2))
    assert args2.context is not None
    assert args2.context.service_parameters == {"X-Api-Key": "tok"}

    # 共享客户端的 event_hooks 与宿主默认头不变（T29：宿主默认头照常生效）
    assert shared.event_hooks == {"request": [], "response": []}  # httpx 缺省结构不变
    assert shared.headers.get("X-Host-Default") == "kept"

    # 四种调用同一真实客户端（拦截器随该客户端）
    proxy2 = t.client(_card("https://card-addr/"))

    async def consume_send():
        async for _ in proxy2.send_message(object()):
            pass

    asyncio.run(consume_send())
    assert real.calls == ["get_task", "send_message"]


def test_auth_only_empty_or_none_material_no_interceptor(tls_settings) -> None:
    """T30：空材料与 None 都不装拦截器，真实客户端仍由共享工厂创建。"""
    for result in (None, AuthMaterial()):
        sec, t, shared, factory, real = _auth_only(result=result)
        proxy = t.client(_card("https://card-addr/"))
        got = asyncio.run(proxy.get_task(object()))
        assert got[0] == "task"
        assert factory.created == 1
        assert factory.interceptor_lists[0] == []  # 不装拦截器
        assert t.material is None  # noqa: SLF001  匿名不缓存


def test_auth_only_http_card_address_allowed(tls_settings) -> None:
    """E24 门控：auth-only 目标 http 调用地址合法（E24 只在带目标 TLS 时生效）。"""
    sec, t, shared, factory, real = _auth_only(result=AuthMaterial(headers={"X-Api-Key": "tok"}))
    proxy = t.client(_card(urlunsplit(("http", "card-addr", "/", "", ""))))
    got = asyncio.run(proxy.get_task(object()))
    assert got[0] == "task"


def test_tls_target_invalid_card_extension_never_called(tls_settings) -> None:
    """T35/T36 的扩展次数半句：启动期地址检查先于首次使用，扩展 0 次调用。"""
    auth = _RecordingAuthenticator(result=AuthMaterial(headers={"X-Api-Key": "tok"}))
    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.0))
    sec = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=auth)
    t = sec.register_target(
        target_id="t43",
        url="https://svc/",
        tls=tls_settings,
        shared_client=shared,
        shared_factory=_RecFactory(_StubRealClient()),
        shared_config=object(),
        make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
    )
    assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    assert t is not None
    with pytest.raises(OutboundSecurityError) as exc:
        t.client(_card("", protocol="JSONRPC"))
    assert exc.value.code == "no_interface/invalid_interface_url"
    assert len(auth.calls) == 0


# ────────────────────────── T31：扩展一次＋参数＋事后改动 ──────────────────────────


def test_extension_called_once_with_card_address_and_frozen_headers(tls_settings) -> None:
    sec, t, shared, factory, real = _auth_only(
        target="balance",
        result=AuthMaterial(headers={"X-Api-Key": "tok"}),
    )
    proxy = t.client(_card("https://card-addr/"))
    assert len(sec.targets["balance"].authenticator.calls) == 0  # noqa: SLF001  启动期 0 次

    asyncio.run(proxy.get_task(object()))
    asyncio.run(proxy.cancel_task(object()))

    auth = sec.targets["balance"].authenticator  # noqa: SLF001
    assert len(auth.calls) == 1  # 每目标每进程一次
    ref = auth.calls[0]
    assert ref.adapter_type == "A2A"
    assert ref.target_id == "balance"
    assert ref.url == "https://card-addr/"  # Card 选出地址
    assert ref.credential_scene == "remote_auth_token"
    itc = factory.interceptor_lists[0][0]
    assert itc.headers == {"X-Api-Key": "tok"}  # noqa: SLF001


def test_material_mutated_after_extension_return_does_not_change_headers(tls_settings) -> None:
    """扩展事后改它返回的映射（同一对象），已注入的头不变（拦截器持有拷贝）。"""

    class _MutatingAuth:
        def __init__(self):
            self.n = 0
            self.headers = {"X-Api-Key": "tok"}

        async def authenticate(self, ref):
            self.n += 1
            return AuthMaterial(headers=self.headers)

    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.0))
    real = _StubRealClient()
    factory = _RecFactory(real)
    mutating = _MutatingAuth()
    sec = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=mutating)
    t = sec.register_target(
        target_id="t-mut",
        url="https://base/",
        tls=None,
        shared_client=shared,
        shared_factory=factory,
        shared_config=object(),
        make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
    )
    assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    proxy = t.client(_card("https://card-addr/"))
    asyncio.run(proxy.get_task(object()))
    itc = factory.interceptor_lists[0][0]
    before = dict(itc.headers)  # noqa: SLF001
    # 扩展**自己**那份映射被改：拦截器持有的是取材料时的拷贝，不受影响
    mutating.headers["X-Api-Key"] = "changed"
    orig = ClientCallContext()
    assert t.card is not None
    args = BeforeArgs(input=object(), method="m", agent_card=t.card, context=orig)
    asyncio.run(itc.before(args))
    assert args.context is not None
    assert args.context.service_parameters == before  # 事后改动不传导


# ────────────────────────── T34 漂移例：address_mismatch ──────────────────────────


def test_address_mismatch_discards_client_without_closing(tls_settings) -> None:
    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.0))
    mismatch = _MismatchTransportReal("https://elsewhere/")
    factory = _RecFactory(mismatch)
    sec = OutboundSecurity(
        global_tls=GlobalTlsSettings(),
        authenticator=_RecordingAuthenticator(result=None),
    )
    t = sec.register_target(
        target_id="t-drift",
        url="https://base/",
        tls=None,
        shared_client=shared,
        shared_factory=factory,
        shared_config=object(),
        make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
    )
    assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    proxy = t.client(_card("https://card-addr/"))
    with pytest.raises(OutboundSecurityError) as exc:
        asyncio.run(proxy.get_task(object()))
    assert exc.value.code == "client_build/address_mismatch"
    assert mismatch.closed is False  # 丢弃不调它的关闭
    assert factory.created == 1
    assert proxy.real is None  # noqa: SLF001  不缓存
    # 读不到实际地址时跳过核对（不拒）
    no_url = _StubRealClient()
    factory2 = _RecFactory(no_url)
    sec2 = OutboundSecurity(
        global_tls=GlobalTlsSettings(),
        authenticator=_RecordingAuthenticator(result=None),
    )
    t2 = sec2.register_target(
        target_id="t-plain",
        url="https://base/",
        tls=None,
        shared_client=shared,
        shared_factory=factory2,
        shared_config=object(),
        make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
    )
    assert t2 is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    proxy2 = t2.client(_card("https://card-addr/"))
    got = asyncio.run(proxy2.get_task(object()))
    assert got[0] == "task"


# ────────────────────────── 共享路径材料检查（E09/E26）──────────────────────────


def test_auth_only_query_params_material_rejected_before_create(tls_settings) -> None:
    sec, t, shared, factory, real = _auth_only(result=AuthMaterial(query_params={"token": "abc"}))
    proxy = t.client(_card("https://card-addr/"))
    with pytest.raises(OutboundSecurityError) as exc:
        asyncio.run(proxy.get_task(object()))
    assert exc.value.code == "auth_unsupported/query_params"
    assert factory.created == 0  # 检查在创建之前


@pytest.mark.parametrize(
    "headers, code",
    [
        # T40 五种非法形态（令牌值逐条不同，断言不进任何日志）
        ({"auth-token-newline": "tok-value-newline\n"}, "auth_failed/header_invalid"),
        ({"": "tok-empty-name-2"}, "auth_failed/header_invalid"),
        ({"Host": "tok-host-3"}, "auth_failed/header_invalid"),
        ({"A2A-Version": "tok-a2aversion-4"}, "auth_failed/header_invalid"),
        ({"auth-tok\r-5": "tok-cr-name-5"}, "auth_failed/header_invalid"),
        ({"auth-token-nul": "tok-nul-6\0"}, "auth_failed/header_invalid"),
        # T45 保留链路头（大小写变体）
        ({"traceparent": "tok-traceparent-7"}, "auth_failed/header_invalid"),
        ({"tracestate": "tok-tracestate-8"}, "auth_failed/header_invalid"),
        ({"Traceparent": "tok-traceparent-upper-9"}, "auth_failed/header_invalid"),
        # !881 检视 C6：非 ASCII 头值——httpx 对字符串头按 ASCII 编码，发送期抛 UnicodeEncodeError
        # 并在消息里带出凭据字符与位置；须在创建之前按非法头值拒绝
        ({"Authorization": "Bearer tök-non-ascii-10"}, "auth_failed/header_invalid"),
    ],
)
def test_auth_only_header_invalid_rejected_before_create(
    tls_settings, headers, code, caplog
) -> None:
    """T40/T45 拦截器侧：每种非法头都 auth_failed/header_invalid、业务 POST 0 次
    （共享工厂零创建）、不重连（二次调用同码、仍零创建）、令牌文本不进任何日志
    （含根日志 DEBUG 级别）。
    """
    import logging  # noqa: PLC0415

    caplog.set_level(logging.DEBUG)
    sec, t, shared, factory, real = _auth_only(result=AuthMaterial(headers=headers))
    proxy = t.client(_card("https://card-addr/"))
    for _ in range(2):  # 不重连：二次调用同码、不重建客户端
        with pytest.raises(OutboundSecurityError) as exc:
            asyncio.run(proxy.get_task(object()))
        assert exc.value.code == code
        assert factory.created == 0
    assert len(factory.interceptor_lists) == 0  # 拦截器未随任何客户端装上
    # 令牌文本（头值）不进任何日志
    for value in headers.values():
        assert value not in caplog.text, f"令牌文本进了日志：{value!r}"


def test_auth_only_legal_header_sent_on_shared_path(tls_settings) -> None:
    """T45 合法头半：扩展返回合法 X-Api-Key——正常发出（共享路径客户端装上
    拦截器、材料检查通过）。线上共存半（与钩子链路头同请求）在
    test_remote_wiring_security 的 T45 线上半覆盖。
    """
    sec, t, shared, factory, real = _auth_only(
        result=AuthMaterial(headers={"X-Api-Key": "api-key-ok"})
    )
    proxy = t.client(_card("https://card-addr/"))
    got = asyncio.run(proxy.get_task(object()))
    assert factory.created == 1
    assert len(factory.interceptor_lists) == 1
    assert factory.interceptor_lists[0]  # 非空拦截器列表
    assert got[0] == "task"


# ────────────────────────── E23：注入扩展后全部端点被接管 ──────────────────────────


class _Ep:
    def __init__(self, agent_id: str, url: str, tls: Optional[Any] = None) -> None:
        self.agent_id = agent_id
        self.url = url
        self.tls = tls


def test_duplicate_url_with_authenticator_fails_start() -> None:
    sec = OutboundSecurity(
        global_tls=GlobalTlsSettings(),
        authenticator=_RecordingAuthenticator(result=None),
    )
    with pytest.raises(TlsConfigError) as exc:
        validate_endpoints(sec, [_Ep("a", "https://same/"), _Ep("b", "https://same/")])
    assert "duplicate_url" in exc.value.code


def test_duplicate_url_without_authenticator_and_tls_passes() -> None:
    sec = OutboundSecurity(global_tls=GlobalTlsSettings())
    validate_endpoints(sec, [_Ep("a", "https://same/"), _Ep("b", "https://same/")])  # 不抛


# ────────────────────────── 重定向 WARNING（§4.3.2 重定向行）────────────────────────


def test_follow_redirects_with_authenticator_warns_at_register(tls_settings, caplog) -> None:
    import logging  # noqa: PLC0415

    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.0), follow_redirects=True)
    real = _StubRealClient()
    factory = _RecFactory(real)
    sec = OutboundSecurity(
        global_tls=GlobalTlsSettings(),
        authenticator=_RecordingAuthenticator(result=None),
    )
    with caplog.at_level(
        logging.WARNING, logger="agent_runtime.adapters.outbound.security.outbound_security"
    ):
        t = sec.register_target(
            target_id="t-redir",
            url="https://base/",
            tls=None,
            shared_client=shared,
            shared_factory=factory,
            shared_config=object(),
            make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
        )
        assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    assert t is not None
    assert any("t-redir" in m and "follow_redirects" in m for m in caplog.messages)


def test_follow_redirects_without_authenticator_no_warning(tls_settings, caplog) -> None:
    import logging  # noqa: PLC0415

    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.0), follow_redirects=True)
    sec = OutboundSecurity(global_tls=GlobalTlsSettings())
    with caplog.at_level(
        logging.WARNING, logger="agent_runtime.adapters.outbound.security.outbound_security"
    ):
        t = sec.register_target(
            target_id="t-noauth",
            url="https://svc/",
            tls=tls_settings,
            shared_client=shared,
            shared_factory=_RecFactory(_StubRealClient()),
            shared_config=object(),
            make_factory=lambda c: (_RecFactory(_StubRealClient()), object()),
        )
        assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    assert t is not None
    assert not any("follow_redirects" in m for m in caplog.messages)


# ────────────────────────── §4.5/§9.1：Card 地址与发现基址来源不同（启动、只记来源） ──


def test_url_mismatch_warns_at_registration(tls_settings, caplog) -> None:
    import logging  # noqa: PLC0415

    sec, t, shared, factory, real = _auth_only(
        url="https://base:8443/discover/", result=AuthMaterial(headers={"X-Api-Key": "tok"})
    )
    with caplog.at_level(
        logging.WARNING, logger="agent_runtime.adapters.outbound.security.outbound_security"
    ):
        proxy = t.client(_card("https://card-addr:9000/rpc/"))
    assert sum("来源不同" in m for m in caplog.messages) == 1  # 启动记一条
    assert any(
        "t-auth" in m
        and "https://base:8443" in m
        and "https://card-addr:9000" in m
        and "/discover" not in m
        and "/rpc" not in m
        for m in caplog.messages
    )
    # 首次使用（扩展调用）不新增（M4b1 的首用 WARNING 已搬到启动）
    with caplog.at_level(
        logging.WARNING, logger="agent_runtime.adapters.outbound.security.secured_client"
    ):
        asyncio.run(proxy.get_task(object()))
    assert sum("来源不同" in m for m in caplog.messages) == 1


def test_url_equal_no_warning(tls_settings, caplog) -> None:
    import logging  # noqa: PLC0415

    sec, t, shared, factory, real = _auth_only(
        url="https://same/", result=AuthMaterial(headers={"X-Api-Key": "tok"})
    )
    with caplog.at_level(
        logging.WARNING, logger="agent_runtime.adapters.outbound.security.outbound_security"
    ):
        t.client(_card("https://same/"))
    assert not any("来源不同" in m for m in caplog.messages)


# ────────────────────────── lead-0288 批次 C2：T48/T49 ──────────────────────────


def test_t48_concurrent_first_calls_extension_once_and_retry_after_first_failure(
    tls_settings,
) -> None:
    """T48：并发 N 个首次调用——扩展只被调用一次（锁串行化、材料缓存）；
    第一次失败（扩展抛异常、未缓存）时后到者重新尝试——第二次扩展调用成功，
    其后复用缓存。
    """
    mat = AuthMaterial(headers={"X-Stub-Token": "s"})
    # (a) 正常：5 并发首调 → 扩展恰 1 次
    sec, t, shared, factory, real = _auth_only(result=mat)
    proxy = t.client(_card("https://card-addr/"))

    async def go_all() -> list:
        return list(await asyncio.gather(*(proxy.get_task(object()) for _ in range(5))))

    results = asyncio.run(go_all())
    assert all(r[0] == "task" for r in results)
    ext_a = sec.authenticator  # noqa: SLF001
    assert ext_a is not None
    assert len(ext_a.calls) == 1
    assert factory.created == 1

    # (b) 第一次失败：3 并发、扩展首次调用抛异常 → 后到者重新尝试
    sec2, t2, shared2, factory2, real2 = _auth_only(result=mat, fail_first=1)
    proxy2 = t2.client(_card("https://card-addr/"))

    async def go_retry() -> list:
        tasks = [asyncio.ensure_future(proxy2.get_task(object())) for _ in range(3)]
        return list(await asyncio.gather(*tasks, return_exceptions=True))

    outcomes = asyncio.run(go_retry())
    failures = [outcome for outcome in outcomes if isinstance(outcome, Exception)]
    successes = [outcome for outcome in outcomes if not isinstance(outcome, Exception)]
    assert len(failures) == 1 and len(successes) == 2
    assert isinstance(failures[0], OutboundSecurityError)
    assert failures[0].code == "auth_failed/extension_error"
    ext_b = sec2.authenticator  # noqa: SLF001
    assert ext_b is not None
    assert len(ext_b.calls) == 2  # 失败后重新尝试、再缓存
    assert factory2.created == 1  # 失败的 prepare 未建客户端


def test_t49_cancel_during_prepare_releases_lock_and_retries_clean(tls_settings) -> None:
    """T49：扩展阻塞在等待中时取消正在准备的调用——取消继续上抛、锁已释放、
    无缓存（再调用重新尝试扩展）、被取消的 prepare 未建协议库客户端（其「丢弃
    不关闭」在此桩形态表现为零创建）、之后创建的客户端从未被调关闭、共享客户端
    仍可用。
    """
    import asyncio as aio  # noqa: PLC0415

    mat = AuthMaterial(headers={"X-Stub-Token": "s"})
    gate = aio.Event()

    class _GatedAuth:
        def __init__(self) -> None:
            self.calls = 0

        async def authenticate(self, target):  # noqa: ANN001
            self.calls += 1
            if self.calls == 1:
                await gate.wait()  # 阻塞在准备期
            return mat

    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.0))
    real = _ClosingReal()
    factory = _RecFactory(real)
    _gated = _GatedAuth()
    sec = OutboundSecurity(
        global_tls=GlobalTlsSettings(),
        authenticator=_gated,
    )
    t = sec.register_target(
        target_id="t49",
        url="https://base/",
        tls=None,
        shared_client=shared,
        shared_factory=factory,
        shared_config=object(),
        make_factory=lambda c: (_RecFactory(_ClosingReal()), object()),
    )
    assert t is not None, "本用例的目标必须被接管（register_target 只在未接管时给 None）"
    assert t is not None
    proxy = t.client(_card("https://card-addr/"))

    async def go() -> None:
        task = aio.ensure_future(proxy.get_task(object()))
        await aio.sleep(0.05)  # 让 prepare 进入 gate.wait
        task.cancel()
        with pytest.raises(aio.CancelledError):
            await task
        # 锁已释放、无缓存：再调用重新准备（扩展第二次不进 gate）并成功
        got = await proxy.get_task(object())
        assert got[0] == "task"
        # 共享客户端仍可用（未被 prepare 的失败/取消影响）
        assert shared.is_closed is False
        await shared.aclose()

    asyncio.run(go())

    assert _gated.calls == 2  # 取消不缓存、重跑重新尝试
    assert factory.created == 1  # 被取消的 prepare 零创建（无客户端可丢弃）
    assert real.closed is False  # 之后创建的客户端从未被调关闭


# ────────────────────────── lead-0288 批次 D2：T50 ──────────────────────────


def test_t50_first_use_failure_same_class_across_all_four_methods(tls_settings) -> None:
    """T50：进程刚启动、第一个动作是任一方法（单元级义务；生产路径上协作式
    取消在续轮预置远端任务标识时 ``cancel_task`` 可能先于发送触达代理）；
    扩展持续失败——四个转发方法（send_message / subscribe / get_task /
    cancel_task）都触发同一套首次使用准备，失败结果与 send_message 同类
    （同为 OutboundSecurityError、同码 auth_failed/extension_error）；失败不
    缓存（每方法调用各触发一次扩展，次数以调用方自身的重订阅与终态查询重试
    上限为界）。
    """
    mat = AuthMaterial(headers={"X-Stub-Token": "s"})
    sec, t, shared, factory, real = _auth_only(result=mat, fail_first=10**9)
    proxy = t.client(_card("https://card-addr/"))

    async def one(coro):
        with pytest.raises(OutboundSecurityError) as exc:
            await coro
        return exc.value

    async def go() -> list:
        outcomes: list = []
        gen = proxy.send_message(object())
        outcomes.append(await one(gen.__anext__()))
        gen2 = proxy.subscribe(object())
        outcomes.append(await one(gen2.__anext__()))
        outcomes.append(await one(proxy.get_task(object())))
        outcomes.append(await one(proxy.cancel_task(object())))
        await shared.aclose()
        return outcomes

    outcomes = asyncio.run(go())

    # 与 send_message 同类：同异常类、同码
    for exc in outcomes:
        assert exc.code == "auth_failed/extension_error"
    # 失败不缓存：四个方法各触发一次扩展
    assert len(sec.authenticator.calls) == 4  # noqa: SLF001
    assert factory.created == 0
