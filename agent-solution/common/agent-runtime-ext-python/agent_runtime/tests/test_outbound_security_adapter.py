# coding: utf-8
"""出站安全件装配（Feat-Func-043b T28/E25/§4.3.3 状态机/§4.4 材料检查/§2.3.1）。

判据：未被接管端点完全沿现有路径（T28）；``client_options`` 禁键（E25）；
专属客户端的固定/继承参数；首次使用准备的状态机（失败不缓存、不关闭、释放锁）；
认证扩展每目标每进程成功调用一次；材料检查（查询参数/保留头/非法字符）；
启动期地址检查（E24/无兼容接口/地址形态）；``aclose`` 后的 ``client_build/closed``。
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from urllib.parse import urlunsplit

import httpx
import pytest

from agent_runtime.adapters.outbound.security.outbound_security import (
    OutboundSecurity,
)
from agent_runtime.ports.external_auth import (
    AuthMaterial,
    ExternalTargetRef,
)
from agent_runtime.ports.outbound_security import (
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
)
from agent_runtime.ports.secret import SecretValue

# ────────────────────────── 桩 ──────────────────────────


class _StubRealClient:
    def __init__(self, *, fail=None):
        self.fail = fail
        self.calls: list[str] = []

    def send_message(self, request, *, context=None):
        """协议库形态：异步生成器方法（调用返回异步迭代器、不可 await）。"""

        async def gen():
            self.calls.append("send_message")
            if self.fail is not None:
                raise self.fail
            yield ("msg", request)

        return gen()

    async def subscribe(self, request, *, context=None):
        self.calls.append("subscribe")
        if self.fail is not None:
            raise self.fail
        yield ("sub", request)

    async def get_task(self, request, *, context=None):
        self.calls.append("get_task")
        if self.fail is not None:
            raise self.fail
        return ("task", request)

    async def cancel_task(self, request, *, context=None):
        self.calls.append("cancel_task")
        if self.fail is not None:
            raise self.fail
        return ("cancel", request)


class _StubFactory:
    """记录 create 次数；返回给定的真实客户端桩。"""

    def __init__(self, real: _StubRealClient):
        self.real = real
        self.created = 0

    def create(self, card, interceptors=None):
        self.created += 1
        return self.real


class _RecordingAuthenticator:
    def __init__(self, *, result=None, fail_first=0):
        self.calls: list[ExternalTargetRef] = []
        self.result = result
        self.fail_first = fail_first

    async def authenticate(self, target: ExternalTargetRef):
        self.calls.append(target)
        if len(self.calls) <= self.fail_first:
            raise RuntimeError("extension boom")
        return self.result


def _secret_of(value: object) -> SecretValue:
    """替身构造里的口令统一取值：已经是 ``SecretValue`` 的原样用，其余按明文包一层。"""
    if isinstance(value, SecretValue):
        return value
    return SecretValue.of(value if isinstance(value, str) else "")


def _protocols_of(value: object) -> tuple[str, ...]:
    """启用协议列表：替身构造里给的是字符串元组。"""
    return tuple(str(item) for item in value) if isinstance(value, (list, tuple)) else ()


def _tls(**kw) -> TlsSettings:
    base: dict = dict(
        enabled=True,
        ref="inline",
        key_store="",
        key_store_password=SecretValue.of(""),
        key_store_type="",
        trust_store="",
        trust_store_password=SecretValue.of(""),
        trust_store_type="PKCS12",
        enabled_protocols=("TLSv1.2", "TLSv1.3"),
        verify_hostname=True,
    )
    base.update(kw)
    return TlsSettings(
        enabled=bool(base["enabled"]),
        ref=str(base["ref"]),
        key_store=str(base["key_store"]),
        key_store_password=_secret_of(base["key_store_password"]),
        key_store_type=str(base["key_store_type"]),
        trust_store=str(base["trust_store"]),
        trust_store_password=_secret_of(base["trust_store_password"]),
        trust_store_type=str(base["trust_store_type"]),
        enabled_protocols=_protocols_of(base["enabled_protocols"]),
        verify_hostname=bool(base["verify_hostname"]),
    )


def _trust_only(tmp_path, ca_pem: Path) -> TlsSettings:
    return _tls(
        trust_store=str(ca_pem),
        trust_store_type="PEM",
        key_store="",
    )


def _shared_client() -> httpx.AsyncClient:
    return httpx.AsyncClient(timeout=httpx.Timeout(5.0))


def _make_factory(client):
    return _StubFactory(_StubRealClient()), object()


# 用一个能过 build_ssl_context 的最小材料（真自签 CA 的 PEM 信任库）
from agent_runtime.tests.test_tls_context import _key, _self_signed  # noqa: E402


def _trusted_ca_tls(tmp_path) -> TlsSettings:
    """在 ``tmp_path`` 下落一份自签 CA 的 PEM，返回只配该信任库的目标 TLS 设置。

    普通函数而非夹具：其他测试模块各自声明同名夹具时调用它，不必把夹具对象
    导入到模块顶层（导入后的模块级同名对象会被每个同名形参覆盖）。
    """
    key = _key()
    cert = _self_signed(key, "TestCA", is_ca=True)
    ca = tmp_path / "ca.pem"
    from cryptography.hazmat.primitives import serialization  # noqa: PLC0415

    ca.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    return _trust_only(tmp_path, ca)


@pytest.fixture(name="tls_settings")
def _tls_settings_fixture(tmp_path) -> TlsSettings:
    return _trusted_ca_tls(tmp_path)


def _register(security, settings, *, shared=None) -> object:
    shared = shared or _shared_client()
    return security.register_target(
        target_id="t43",
        url="https://svc/",
        tls=settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )


# ────────────────────────── T28：未被接管走现有路径 ──────────────────────────


def test_involves_false_returns_none(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    assert (
        security.register_target(
            target_id="plain",
            url=urlunsplit(("http", "svc", "/", "", "")),
            tls=None,
            shared_client=_shared_client(),
            shared_factory=object(),
            shared_config=object(),
            make_factory=_make_factory,
        )
        is None
    )
    disabled = _tls(enabled=False)
    assert security.involves(disabled) is False
    assert security.involves(None) is False


def test_involves_true_registers(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    assert security.involves(tls_settings) is True
    assert (
        security.register_target(
            target_id="t43",
            url="https://svc/",
            tls=tls_settings,
            shared_client=_shared_client(),
            shared_factory=object(),
            shared_config=object(),
            make_factory=_make_factory,
        )
        is not None
    )


# ────────────────────────── E25：client_options 禁键 ──────────────────────────


@pytest.mark.parametrize(
    "key",
    [
        "verify",
        "cert",
        "headers",
        "event_hooks",
        "timeout",
        "auth",
        "follow_redirects",
        "transport",
        "mounts",
    ],
)
def test_forbidden_client_option_keys(key) -> None:
    with pytest.raises(TypeError):
        OutboundSecurity(client_options={key: object()})


def test_allowed_client_options_pass() -> None:
    limits = object()
    s = OutboundSecurity(client_options={"limits": limits})
    assert s.client_options == {"limits": limits}


# ────────────────────────── 专属客户端的固定/继承参数（§4.3.2） ──────────────────────────


def test_dedicated_client_inherits_timeout_and_hooks_and_fixed_redirects(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    seen: dict = {}

    def hook(request):  # noqa: ANN001
        seen["hook_ran"] = True

    # httpx 0.28：event_hooks 是公开构造参数与公开属性
    shared = httpx.AsyncClient(timeout=httpx.Timeout(3.5), event_hooks={"request": [hook]})
    target = security.register_target(
        target_id="t43",
        url="https://svc/",
        tls=tls_settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=_capture_factory,
    )
    assert target is not None
    dedicated = target.dedicated_client  # noqa: SLF001
    assert dedicated is not shared
    assert dedicated.follow_redirects is False  # 固定不跟随
    assert dedicated.timeout == shared.timeout  # 超时继承（同值）
    # 请求钩子随浅拷贝到位：同一个钩子对象
    assert hook in dedicated.event_hooks["request"]


def _capture_factory(client):
    """make_factory(client) → (协议库工厂桩, config)；同时记录收到的客户端。"""
    captured = {"client": client}
    _CAPTURED.append(captured)
    return _StubFactory(_StubRealClient()), object()


_CAPTURED: list = []  # 记录 make_factory 收到的客户端（判据：专属而非共享）


# ────────────────────────── 启动期地址检查（§4.4 步 ①） ──────────────────────────


def _proto_card(*ifaces):
    from a2a.types.a2a_pb2 import AgentCard  # noqa: PLC0415

    card = AgentCard()
    card.name = "t"
    for binding, version, url in ifaces:
        i = card.supported_interfaces.add()
        i.protocol_binding = binding
        i.protocol_version = version
        i.url = url
    return card


def test_client_e24_http_card_on_tls_target(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    with pytest.raises(OutboundSecurityError) as exc:
        target.client(
            _proto_card(("JSONRPC", "1.0", urlunsplit(("http", "svc", "/", "", ""))))
        )
    assert exc.value.code == "tls_config/http_target"


def test_client_no_compatible_interface(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    with pytest.raises(OutboundSecurityError) as exc:
        target.client(_proto_card(("HTTP+JSON", "1.0", "https://svc/")))
    assert exc.value.code == "no_interface/no_compatible"


def test_client_invalid_interface_url(tls_settings) -> None:
    """Card 选出的调用地址不是绝对的 http/https 即拒。

    2026-10-22 独立评审：只判前缀（``startswith("https://")``）时，``https://`` 这类
    **没有主机部分**的地址能穿过这条检查，随后认证请求改投到别的来源，带 TLS 的目标
    也照发。判据与权威同一句话「不是绝对 URI、scheme 不是 http / https 或 host 为空」。
    """
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    for bad in (
        ("JSONRPC", "1.0", ""),
        ("JSONRPC", "1.0", urlunsplit(("ftp", "svc", "/", "", ""))),
        ("JSONRPC", "1.0", "https://"),
        ("JSONRPC", "1.0", urlunsplit(("http", "", "", "", ""))),
        ("JSONRPC", "1.0", "https:///path"),
        ("JSONRPC", "1.0", "//svc/"),
        # 畸形地址：`urlsplit` 自己会抛 ValueError（IPv6 字面量不闭合），
        # 放出去就给调用方一个裸 ValueError，不再是统一的 no_interface 错误
        ("JSONRPC", "1.0", "//["),
        ("JSONRPC", "1.0", urlunsplit(("ftp", "[", "", "", ""))),
        # 首尾空白与内嵌控制字符：`urlsplit` 会自行 lstrip，判成绝对地址后下游拿到的是
        # 未处理原串，httpx 当相对地址拼到 base_url 上、认证头发往别处
        ("JSONRPC", "1.0", " https://svc/"),
        ("JSONRPC", "1.0", "https://svc/ "),
        ("JSONRPC", "1.0", "https://svc\t/rpc"),
    ):
        with pytest.raises(OutboundSecurityError) as exc:
            target.client(_proto_card(bad))
        assert exc.value.code == "no_interface/invalid_interface_url"


def test_client_https_card_ok(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))
    assert proxy is not None
    assert proxy.config is target.config  # noqa: SLF001  构造时持有
    assert proxy.card is not None  # noqa: SLF001


def _registered(security, settings):
    shared = _shared_client()
    return security.register_target(
        target_id="t43",
        url="https://svc/",
        tls=settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )


# ────────────────────────── 首次使用准备的状态机（§4.3.3） ──────────────────────────


def test_material_check_query_params(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))

    class _Auth:
        def __init__(self):
            self.n = 0

        def authenticate(self, ref):
            self.n += 1
            return AuthMaterial(query_params={"token": "abc"})

    target.authenticator = _Auth()  # noqa: SLF001
    target.factory = _StubFactory(_StubRealClient())  # noqa: SLF001

    async def run():
        with pytest.raises(OutboundSecurityError) as exc:
            await proxy.get_task(object())
        assert exc.value.code == "auth_unsupported/query_params"

    asyncio.run(run())
    # 材料检查在扩展之后、建客户端之前：真实客户端没建
    assert target.factory.created == 0  # noqa: SLF001


@pytest.mark.parametrize(
    "headers, code",
    [
        ({"Authorization": "Bearer x"}, None),  # 正常头
        ({"host": "x"}, "auth_failed/header_invalid"),
        ({"A2A-Version": "1.0"}, "auth_failed/header_invalid"),
        ({"traceparent": "x"}, "auth_failed/header_invalid"),
        ({"bad\rname": "v"}, "auth_failed/header_invalid"),
        ({"name": "v\n"}, "auth_failed/header_invalid"),
        ({"name": "v\x00"}, "auth_failed/header_invalid"),
        ({"  ": "v"}, "auth_failed/header_invalid"),
    ],
)
def test_material_check_headers(tls_settings, headers, code) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))

    class _Auth:
        @staticmethod
        def authenticate(ref):
            return AuthMaterial(headers=dict(headers))

    target.authenticator = _Auth()  # noqa: SLF001
    target.factory = _StubFactory(_StubRealClient())  # noqa: SLF001

    async def run():
        if code is None:
            got = await proxy.get_task(object())
            assert got[0] == "task"
            return
        with pytest.raises(OutboundSecurityError) as exc:
            await proxy.get_task(object())
        assert exc.value.code == code

    asyncio.run(run())


def test_extension_failure_not_cached_next_call_retries(tls_settings) -> None:
    """扩展失败不缓存：下次调用重新调扩展（失败不计入「成功一次」）。"""
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))
    auth = _RecordingAuthenticator(
        result=AuthMaterial(headers={"Authorization": "Bearer x"}), fail_first=1
    )
    target.authenticator = auth  # noqa: SLF001
    factory = _StubFactory(_StubRealClient())
    target.factory = factory  # noqa: SLF001

    async def run():
        with pytest.raises(OutboundSecurityError, match="认证扩展失败") as exc_info:
            await proxy.get_task(object())
        exc = exc_info.value
        assert exc.code == "auth_failed/extension_error"
        assert isinstance(exc.__cause__, RuntimeError)
        assert "extension boom" in str(exc)  # 原异常原文进展示尾句（T42）
        # 失败后没缓存：再次调用重新调扩展并成功
        got = await proxy.get_task(object())
        assert got[0] == "task"

    asyncio.run(run())
    assert len(auth.calls) == 2
    assert factory.created == 1  # 第一次失败后客户端丢弃，第二次建了一个并缓存


def test_extension_called_once_per_target_on_success(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))
    auth = _RecordingAuthenticator(result=AuthMaterial(headers={"Authorization": "Bearer x"}))
    target.authenticator = auth  # noqa: SLF001
    factory = _StubFactory(_StubRealClient())
    target.factory = factory  # noqa: SLF001

    async def run():
        await proxy.get_task(object())
        async for _ in proxy.send_message(object()):
            pass
        await proxy.cancel_task(object())

    asyncio.run(run())
    assert len(auth.calls) == 1  # 成功一次后缓存，不再调
    assert factory.created == 1


def test_second_proxy_same_target_reuses_material(tls_settings) -> None:
    """同一目标的第二个代理复用已取材料——扩展每目标每进程成功一次（§4.4）。"""
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    card = _proto_card(("JSONRPC", "1.0", "https://svc/"))
    proxy1 = target.client(card)
    proxy2 = target.client(card)
    auth = _RecordingAuthenticator(result=AuthMaterial(headers={"Authorization": "Bearer x"}))
    target.authenticator = auth
    target.factory = _StubFactory(_StubRealClient())

    async def run():
        await proxy1.get_task(object())
        await proxy2.get_task(object())

    asyncio.run(run())
    assert len(auth.calls) == 1  # 第二个代理走材料缓存，不再调扩展


def test_extension_none_and_empty_material_are_anonymous(tls_settings) -> None:
    for material in (None, AuthMaterial()):
        _run_anonymous_case(material, tls_settings)


def _run_anonymous_case(material, tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))

    class _Auth:
        @staticmethod
        def authenticate(ref):
            return material

    target.authenticator = _Auth()  # noqa: SLF001
    factory = _StubFactory(_StubRealClient())
    target.factory = factory  # noqa: SLF001

    async def run():
        await proxy.get_task(object())

    asyncio.run(run())
    assert target.material is None  # noqa: SLF001  匿名：不缓存也不带凭据
    assert factory.created == 1


def test_closed_target_rejects_calls(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))
    factory = _StubFactory(_StubRealClient())
    target.factory = factory  # noqa: SLF001

    async def run():
        await security.aclose()
        with pytest.raises(OutboundSecurityError) as exc:
            await proxy.get_task(object())
        assert exc.value.code == "client_build/closed"
        # 注册也拒绝
        with pytest.raises(OutboundSecurityError):
            security.register_target(
                target_id="t44",
                url="https://x/",
                tls=tls_settings,
                shared_client=_shared_client(),
                shared_factory=object(),
                shared_config=object(),
                make_factory=_make_factory,
            )

    asyncio.run(run())


def test_extension_ref_carries_card_address(tls_settings) -> None:
    """扩展参数：url 是 Card 选出的实际调用地址，场景名固定。"""
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://chosen/")))
    auth = _RecordingAuthenticator(result=AuthMaterial(headers={"Authorization": "Bearer x"}))
    target.authenticator = auth  # noqa: SLF001
    target.factory = _StubFactory(_StubRealClient())  # noqa: SLF001

    async def run():
        await proxy.get_task(object())

    asyncio.run(run())
    ref = auth.calls[0]
    assert ref.adapter_type == "A2A"
    assert ref.target_id == "t43"
    assert ref.url == "https://chosen/"  # Card 选出的地址，不是端点配置 URL
    assert ref.credential_scene == "remote_auth_token"


# ────────────────────────── fetch_card ──────────────────────────


def test_fetch_card_returns_none_on_discovery_failure(tls_settings, monkeypatch) -> None:
    import a2a.client as a2a_client  # noqa: PLC0415

    class _BoomResolver:
        def __init__(self, client, url):
            self.url = url

        async def get_agent_card(self):
            raise RuntimeError("down")

    monkeypatch.setattr(a2a_client, "A2ACardResolver", _BoomResolver)
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    assert asyncio.run(target.fetch_card()) is None


def test_fetch_card_uses_discovery_url(tls_settings, monkeypatch) -> None:
    import a2a.client as a2a_client  # noqa: PLC0415

    seen: dict = {}

    class _Resolver:
        """Card 解析器替身：构造参数记到 seen，取卡返回一个空对象。"""

        @staticmethod
        def build(client, url):
            seen["url"] = url
            seen["client"] = client
            return _Resolver()

        async def get_agent_card(self):
            return object()

    monkeypatch.setattr(a2a_client, "A2ACardResolver", _Resolver.build)
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    shared = _shared_client()
    target = security.register_target(
        target_id="t43",
        url="https://svc/",
        tls=tls_settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )
    assert target is not None
    card = asyncio.run(target.fetch_card())
    assert card is not None
    assert seen["url"] == "https://svc/"
    assert seen["client"] is shared  # 发现沿共享客户端（判断 12）


# ────────────────────── lead-0288 批次 E2：T80/T82/T85/T86 ──────────────────────


def test_t80_aclose_twice_noop_then_all_dedicated_closed_and_calls_rejected(
    tls_settings,
) -> None:
    """T80：已创建若干专属客户端——aclose 两次（第二次空操作）；之后调用
    client_build/closed；全部专属客户端已关闭。
    """
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    t1 = _registered(security, tls_settings)
    assert t1 is not None
    t2 = security.register_target(
        target_id="t80b",
        url="https://svc2/",
        tls=tls_settings,
        shared_client=_shared_client(),
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )
    assert t2 is not None
    p1 = t1.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))  # noqa: SLF001
    p2 = t2.client(_proto_card(("JSONRPC", "1.0", "https://svc2/")))  # noqa: SLF001

    async def run() -> None:
        await security.aclose()
        await security.aclose()  # 第二次：空操作
        for proxy in (p1, p2):
            with pytest.raises(OutboundSecurityError) as exc:
                await proxy.get_task(object())
            assert exc.value.code == "client_build/closed"

    asyncio.run(run())
    assert t1.dedicated_client.is_closed
    assert t2.dedicated_client.is_closed


async def _drain(stream) -> list:
    return [item async for item in stream]


#: 代理的四个转发方法，各以同一请求调一次（流式两个要迭代才触发首次使用准备）。
_PROXY_CALLS = {
    "get_task": lambda proxy: proxy.get_task("after-close"),
    "cancel_task": lambda proxy: proxy.cancel_task("after-close"),
    "send_message": lambda proxy: _drain(proxy.send_message("after-close")),
    "subscribe": lambda proxy: _drain(proxy.subscribe("after-close")),
}


def test_t80_ready_tls_and_shared_targets_reject_every_call_after_aclose(
    tls_settings,
) -> None:
    """T80 补腿：先就绪、再 aclose、再调用（§4.3.3 表末行「任意 | aclose | 已关闭」、E16）。

    两种被接管目标各一个：带目标 TLS 的（专属 httpx 客户端），与只注入认证扩展、
    ``tls=None`` 的（沿用共享客户端与它的协议库工厂）。各先调一次让代理缓存真实客户端，
    再 ``aclose``，之后四个转发方法都抛 ``client_build/closed``，真实客户端不再被调用。

    修复前已就绪的代理先走「已缓存即返回」，关闭检查在它之后：带目标 TLS 的目标落到已关闭的
    专属客户端上，只走共享客户端的目标照常发出——上面两条断言各自转红。
    """
    shared = _shared_client()
    security = OutboundSecurity(
        global_tls=GlobalTlsSettings(), authenticator=_RecordingAuthenticator(result=None)
    )
    tls_target = security.register_target(
        target_id="t80-tls",
        url="https://svc/",
        tls=tls_settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )
    shared_target = security.register_target(
        target_id="t80-shared",
        url="https://svc2/",
        tls=None,
        shared_client=shared,
        shared_factory=_StubFactory(_StubRealClient()),
        shared_config=object(),
        make_factory=_make_factory,
    )
    assert tls_target is not None and tls_target.dedicated_client is not None
    assert shared_target is not None and shared_target.dedicated_client is None
    proxies = [
        (tls_target, tls_target.client(_proto_card(("JSONRPC", "1.0", "https://svc/rpc")))),
        (shared_target, shared_target.client(_proto_card(("JSONRPC", "1.0", "https://svc2/rpc")))),
    ]

    async def run() -> None:
        for target, proxy in proxies:
            assert await proxy.get_task("ready") == ("task", "ready")
            assert proxy.real is target.factory.real, f"前提：{target.target_id} 已就绪"
        await security.aclose()
        for target, proxy in proxies:
            for name, call in _PROXY_CALLS.items():
                with pytest.raises(OutboundSecurityError) as exc:
                    await call(proxy)
                assert exc.value.code == "client_build/closed", (target.target_id, name)
            assert target.factory.real.calls == ["get_task"], (
                f"{target.target_id}：aclose 之后不得再到达真实客户端"
            )

    asyncio.run(run())
    assert tls_target.dedicated_client.is_closed
    assert not shared.is_closed  # 共享客户端归宿主关闭，aclose 不碰它（§4.3.2 生命周期行）
    asyncio.run(shared.aclose())


class _BlockingAuthenticator:
    """认证扩展替身：进入即置位 ``entered``，等 ``release`` 置位后返回空材料（匿名）。"""

    def __init__(self) -> None:
        self.calls = 0
        self.entered = asyncio.Event()
        self.release = asyncio.Event()

    async def authenticate(self, target: ExternalTargetRef) -> AuthMaterial | None:
        self.calls += 1
        self.entered.set()
        await self.release.wait()
        return None


def test_t80_call_queued_on_prepare_lock_is_rejected_after_aclose() -> None:
    """T80 补腿（锁内那一处检查）：调用 A 持准备锁、停在认证扩展里，调用 B 排在锁上；
    此时 ``aclose``，A 随后完成准备并缓存真实客户端——B 拿到锁时必须抛
    ``client_build/closed``，不得拿 A 缓存的客户端去调。

    A 在关闭之前已过检查，它的结果属 §4.3.4「关闭与调用并发时……不额外保证」，这里不断言。
    修复前锁内先判「已缓存即返回」，B 直接拿到 A 的客户端，调用照常到达真实客户端。
    """

    async def run() -> None:
        auth = _BlockingAuthenticator()
        security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=auth)
        real = _StubRealClient()
        shared = _shared_client()
        target = security.register_target(
            target_id="t80-race",
            url="https://svc/",
            tls=None,
            shared_client=shared,
            shared_factory=_StubFactory(real),
            shared_config=object(),
            make_factory=_make_factory,
        )
        assert target is not None
        proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/rpc")))
        first = asyncio.create_task(proxy.get_task("a"))
        await auth.entered.wait()
        second = asyncio.create_task(proxy.get_task("b"))
        for _ in range(3):
            await asyncio.sleep(0)
        assert target.lock.locked() and not second.done(), "前提：B 已过锁外检查、排在准备锁上"
        await security.aclose()
        auth.release.set()
        await first
        with pytest.raises(OutboundSecurityError) as exc:
            await second
        assert exc.value.code == "client_build/closed"
        assert real.calls == ["get_task"], "只有 A 那一次到达真实客户端"
        assert auth.calls == 1
        await shared.aclose()

    asyncio.run(run())


def test_t82_forbidden_client_options_type_error_limits_passthrough_redirects_false(
    tls_settings, monkeypatch,
) -> None:
    """T82：client_options 含 verify／follow_redirects／transport／mounts 之一
    → 构造 OutboundSecurity 即 TypeError；含 limits → 透传到专属客户端；
    专属客户端的 follow_redirects 为假（固定值、不可透传）。
    """
    for key in ("verify", "follow_redirects", "transport", "mounts"):
        with pytest.raises(TypeError):
            OutboundSecurity(global_tls=GlobalTlsSettings(), client_options={key: object()})

    limits = httpx.Limits(max_connections=7, max_keepalive_connections=3)
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), client_options={"limits": limits})
    # httpx 0.28 不公开 .limits：改在**构造边界**上观察——把 httpx.AsyncClient 换成
    # 记录参数再转交真实类的包装，断言专属客户端建出来时拿到的就是这份 limits。
    seen: list[dict] = []
    real_cls = httpx.AsyncClient

    def _recording(*args, **kwargs):
        seen.append(dict(kwargs))
        return real_cls(*args, **kwargs)

    monkeypatch.setattr(httpx, "AsyncClient", _recording)
    target = _registered(security, tls_settings)
    assert target is not None
    dedicated = target.dedicated_client
    # 共享客户端先建（不带 limits），专属客户端那次一定带着这份 limits
    assert [kw["limits"] for kw in seen if kw.get("limits") is limits] == [limits]
    assert dedicated.follow_redirects is False


@pytest.mark.parametrize("endpoint_timeout_s", [1800, 300, 10], ids=["1800", "300", "10"])
def test_t85_dedicated_timeout_fieldwise_equals_shared_not_endpoint_not_capped(
    endpoint_timeout_s: float,
    tls_settings,
) -> None:
    """T85：共享客户端 timeout 取不同值、端点超时 1800／300／10——专属客户端
    的 timeout 逐字段等于共享客户端的；端点 timeout-s 不影响它（装配层不接收
    端点超时，register_target 接口无此参数）；没有 30 秒一类的新上限（共享
    read=45.9 原样透传）。
    """
    shared = httpx.AsyncClient(timeout=httpx.Timeout(connect=3.5, read=45.9, write=7.2, pool=11.4))
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = security.register_target(
        target_id="t85",
        url="https://svc/",
        tls=tls_settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )
    assert target is not None
    assert target is not None
    dedicated = target.dedicated_client  # noqa: SLF001
    st, dt = shared.timeout, dedicated.timeout
    assert (st.connect, st.read, st.write, st.pool) == (
        dt.connect,
        dt.read,
        dt.write,
        dt.pool,
    ), f"专属客户端 timeout 逐字段不等于共享客户端（端点超时 {endpoint_timeout_s}s）"
    assert dt.read == 45.9  # 无 30 秒一类的新上限


def test_t86_proxy_signature_async_semantics_lazy_create_and_pre_read_config_card(
    tls_settings,
) -> None:
    """T86：代理 SecuredA2AClient 对照协议库客户端——四个方法签名与异步语义
    一致（send_message／subscribe 异步生成器、get_task／cancel_task 协程）；
    首次使用才创建真实客户端；_config（登记时给的配置对象）与 _card 在创建前
    就可读且同一；声明非流式的 Card 使 is_streaming() 为假。
    """
    import inspect  # noqa: PLC0415

    from a2a.client import (  # noqa: PLC0415
        BaseClient,  # noqa: PLC0415
        ClientConfig,
        ClientFactory,
    )

    cfg = ClientConfig(httpx_client=_shared_client(), streaming=True)

    def _t86_make_factory(client):
        return _StubFactory(_StubRealClient()), cfg

    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = security.register_target(
        target_id="t86",
        url="https://svc/",
        tls=tls_settings,
        shared_client=_shared_client(),
        shared_factory=object(),
        shared_config=cfg,
        make_factory=_t86_make_factory,
    )
    assert target is not None
    card = _proto_card(("JSONRPC", "1.0", "https://svc/"))
    card.capabilities.streaming = False
    proxy = target.client(card)

    # 调用形态一致：参数名、位置/关键字形态与默认值对齐（代理的标注是 Any——
    # 不重复声明协议库的类型；参数面才是调用契约）
    for name in ("send_message", "subscribe", "get_task", "cancel_task"):
        proxy_sig = inspect.signature(getattr(proxy, name))
        base_sig = inspect.signature(getattr(BaseClient, name))
        # 代理是绑定方法（无 self），协议库取未绑定——各自去掉 self 再比
        proxy_params = [
            (p.name, p.kind.value, p.default)
            for p in proxy_sig.parameters.values()
            if p.name != "self"
        ]
        base_params = [
            (p.name, p.kind.value, p.default)
            for p in base_sig.parameters.values()
            if p.name != "self"
        ]
        assert proxy_params == base_params, f"{name} 参数面与协议库客户端不一致"

    # 创建前：配置与 Card 可读且与登记时给的同一对象
    assert proxy.config is target.config
    assert proxy.card is card

    # 流式与否由协议库按「配置的 streaming 且 Card 声明能力」判定，没有公开的判定
    # 方法；代理与真实客户端拿到的是**同一对对象**（上面两条恒等断言），判定读的
    # 就是这两项，所以两者结论必然一致。这里断言同一性，不再去摸协议库的私有属性。
    assert card is not None
    real = ClientFactory(cfg).create(card)
    assert proxy.config is cfg and proxy.card is card
    assert real is not None

    # 首次使用才创建真实客户端
    factory = target.factory
    assert factory.created == 0  # noqa: SLF001

    async def run() -> None:
        # 异步语义一致：send_message／subscribe 是异步生成器（不可 await）
        sm = proxy.send_message(object())
        assert hasattr(sm, "__aiter__") and hasattr(sm, "__anext__")
        assert not inspect.isawaitable(sm)
        sub = proxy.subscribe(object())
        assert hasattr(sub, "__aiter__") and hasattr(sub, "__anext__")
        assert not inspect.isawaitable(sub)
        # get_task／cancel_task 是协程
        assert inspect.iscoroutine(proxy.get_task(object()))
        assert inspect.iscoroutine(proxy.cancel_task(object()))
        # 真实客户端此刻才创建（get_task 走 _ensure）
        await proxy.get_task(object())

    asyncio.run(run())
    assert factory.created == 1  # noqa: SLF001


def test_secured_proxy_reports_streaming_flag_to_its_consumer(tls_settings) -> None:
    """代理接管后，`RemoteAgentClient` 仍能判出本次调用是不是流式。

    2026-10-22 独立评审发现：`SecuredA2AClient` 的配置与卡片公开化为 ``config``／``card``
    （只在私有名下存在的两个属性不再有），而消费方 `is_streaming` 仍只读 ``_config``／
    ``_card``——于是**受保护目标的非流式调用一律被判成流式**（应答错误细节被丢掉）。
    这里从消费方一侧断言判定结果，卡片与配置的两种组合各验一次。
    """
    from a2a.client import ClientConfig  # noqa: PLC0415

    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: PLC0415

    cfg = ClientConfig(httpx_client=_shared_client(), streaming=True)

    def _make_factory(client):
        return _StubFactory(_StubRealClient()), cfg

    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = security.register_target(
        target_id="streaming-flag",
        url="https://svc/",
        tls=tls_settings,
        shared_client=_shared_client(),
        shared_factory=object(),
        shared_config=cfg,
        make_factory=_make_factory,
    )
    assert target is not None

    card = _proto_card(("JSONRPC", "1.0", "https://svc/"))
    card.capabilities.streaming = False
    assert RemoteAgentClient(target.client(card)).is_streaming() is False

    card_streaming = _proto_card(("JSONRPC", "1.0", "https://svc/"))
    card_streaming.capabilities.streaming = True
    assert RemoteAgentClient(target.client(card_streaming)).is_streaming() is True


def test_aclose_keeps_closing_the_rest_when_one_dedicated_client_fails(
    tls_settings, monkeypatch, caplog,
) -> None:
    """!881 检视 C5：某个专属客户端关闭抛错时，其余照样关闭、`closed` 照样置真、只记警告。

    照上游 `A2ARemoteAgentClient.shutdown`：先摘下缓存登记，再逐个关闭，每个各自捕获、记警告。
    任一个抛错就中断的话，其余专属客户端不关，`closed` 停在假，后续调用不走 `client_build/closed`
    拒绝而落到半关的客户端上。
    """
    import logging

    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    t1 = _registered(security, tls_settings)
    assert t1 is not None
    t2 = security.register_target(
        target_id="t-c5",
        url="https://svc2/",
        tls=tls_settings,
        shared_client=_shared_client(),
        shared_factory=object(),
        shared_config=object(),
        make_factory=_make_factory,
    )
    assert t2 is not None

    async def boom() -> None:
        raise RuntimeError("close failed")

    monkeypatch.setattr(t1.dedicated_client, "aclose", boom)
    with caplog.at_level(logging.WARNING):
        asyncio.run(security.aclose())  # 不抛
    assert t2.dedicated_client.is_closed, "第一个关闭失败后，其余专属客户端没有关"
    assert security.closed, "关闭途中有失败，closed 没有置真"
    assert any("关闭专属出站客户端失败" in r.getMessage() for r in caplog.records), "关闭失败没有记警告"
