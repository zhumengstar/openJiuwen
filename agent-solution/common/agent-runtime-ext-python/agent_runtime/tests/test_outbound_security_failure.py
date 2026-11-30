# coding: utf-8
"""出站安全失败文案、分类与 TLS 失败注记（Feat-Func-043b M4b2：§4.6.1、
§9.1、T37、T42、T53/T54、T63、T87、T88）。

判据：

- ``OutboundSecurityError`` 归类读原异常（``__cause__``）的原文（2026-10-21 裁定、详设 §4.6.1，
  照上游）：原异常原文含 ``429``／``rate limit`` 归限流、含协议类字样归协议错误
  （期望值抄上游 ``RemoteInvocationBatchMapperTest``）；目标标识不进匹配（T87 负照：
  标识含 ``429`` 而原异常为 503 原文仍归不可用）；无原异常时取自身原因句（不炸、不误归类）。
- TLS 提示两种位置（已识别：整句之后、右括号外；未识别：括号内类名之后），
  测试逐字钉；重发次数照现行（耗尽 4 次连接、明确拒收 1 次）。
- 注记规则 7 形（T63）：握手期 ``ssl.SSLError`` 挂在被隐藏的 ``__context__`` 上
  也要找到（两方向展开）；瞬时类 ``ssl.SSLError`` 不识别；链上无 ssl 痕迹的
  传输类故障只提示不识别；非目标 TLS 目标不注记；异常结构与原对象不变。
- 真实握手（T53/T54）：不受信 CA 的服务器，4 次连接照现行重发；对照（未受保护
  HTTPS 目标）文案只有 ``（ConnectError）``；主机名不符追加提示且提示不含主机名。
- 启动 WARNING（来源不同／http 明文／verify-hostname 不生效）只记来源、不记
  完整 URL；准备失败 WARNING 带异常对象（``exc_info``）、目标标识在消息里、
  消息不含 ``str(异常)``。
"""

from __future__ import annotations

import asyncio
import ssl
from typing import Callable
from urllib.parse import urlunsplit

import httpx
import pytest
from a2a.client.errors import A2AClientError
from a2a.types import Message, Part, Role, SendMessageRequest

from agent_runtime.adapters.outbound.remote.resilient_stream import (
    stream_with_fallback,
)
from agent_runtime.adapters.outbound.security.outbound_security import (
    OutboundSecurity,
)
from agent_runtime.ports.external_auth import (
    AuthMaterial,
)
from agent_runtime.ports.outbound_security import (
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
    note_tls_failure,
    tls_failure_note,
)
from agent_runtime.ports.secret import SecretValue
from agent_runtime.tests.test_auth_interceptor import (
    _auth_only,
    _card,
)
from agent_runtime.tests.test_outbound_security_adapter import (
    _proto_card,
    _RecordingAuthenticator,
    _registered,
    _shared_client,
    _StubFactory,
    _StubRealClient,
    _trusted_ca_tls,
)

_TLS_HINT_RECOGNIZED = "TLS 握手失败，请核对证书、客户端证书与协议范围"
_TLS_HINT_UNRECOGNIZED = "本目标启用了目标 TLS，若持续出现请核对证书与协议范围"


@pytest.fixture(name="tls_settings")
def _tls_settings_fixture(tmp_path) -> TlsSettings:
    """目标 TLS 设置（自签 CA 信任库；材料构造与出站安全件装配用例同源）。"""
    return _trusted_ca_tls(tmp_path)


async def _nowait(_s: float) -> None:  # pragma: no cover - 测试替身
    pass


def _send_request() -> SendMessageRequest:
    return SendMessageRequest(message=Message(role=Role.ROLE_USER, parts=[Part(text="hi")]))


def _sse(
    reason: str = "certificate verify failed",
) -> ssl.SSLError:
    return ssl.SSLError(ssl.SSL_ERROR_SSL, reason)


def _hidden_ctx_client_error() -> A2AClientError:
    """协议库形态：A2AClientError 包 ConnectError（``__cause__``），
    握手期 ``ssl.SSLError`` 挂在 ConnectError 的隐式 ``__context__`` 上、被
    外层显式 cause 隐藏。"""
    conn = httpx.ConnectError("conn failed", request=httpx.Request("POST", "https://svc/"))
    conn.__context__ = _sse()
    err = A2AClientError("Network communication error: [SSL] certificate verify failed")
    err.__cause__ = conn
    err.__suppress_context__ = True
    return err


# ────────────────────────── 真实客户端桩（流式形态） ──────────────────────────


class _StreamReal:
    """真实客户端桩：send_message 为异步生成器方法（协议库形态），记录 close。"""

    def __init__(self):
        self.closed = False
        self.events = 0

    def send_message(self, request, *, context=None):
        async def gen():
            self.events += 1
            yield ("ev", request)

        return gen()

    async def aclose(self) -> None:
        self.closed = True


class _StreamFactory:
    def __init__(self, real: _StreamReal):
        self.real = real
        self.created = 0
        self.last_interceptors = None

    def create(self, card, interceptors=None):
        self.created += 1
        self.last_interceptors = interceptors
        return self.real


def _run_stream(open_stream) -> tuple[list, dict]:
    """跑一遍 stream_with_fallback（带 open 计数），返回 (chunks, state)。"""
    state = {"opens": 0}

    async def counting():
        state["opens"] += 1
        async for _ in open_stream():
            yield _

    async def run():
        chunks = []
        async for c in stream_with_fallback(counting, remote_task_id_of=lambda: "", sleep=_nowait):
            chunks.append(c)
        return chunks

    return asyncio.run(run()), state


def _raise_open(exc) -> Callable:
    """open_stream：一发起就抛给定异常（明确拒收形，不重发）。"""

    async def open_stream():
        if exc is None:  # pragma: no cover —— 只为让本方法是异步生成器
            yield None
        raise exc

    return open_stream


def _retryable_open(exc_factory) -> Callable:
    """open_stream：每次发起都抛一个**新的**异常（首投重发形）。"""

    async def open_stream():
        failure = exc_factory()
        if failure is None:  # pragma: no cover —— 只为让本方法是异步生成器
            yield None
        raise failure

    return open_stream


# ────────────────────────── T63：注记规则 7 形 ──────────────────────────


def _tls_proxy(fail_exc, settings):
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, settings)
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))
    target.factory = _StubFactory(_StubRealClient(fail=fail_exc))  # noqa: SLF001
    return proxy


def _proxy_get_task(exc, settings):
    proxy = _tls_proxy(exc, settings)

    async def go():
        await proxy.get_task(object())

    with pytest.raises(Exception) as info:
        asyncio.run(go())
    return info.value


def test_t63_hidden_context_ssl_recognized(tls_settings) -> None:
    err = _hidden_ctx_client_error()
    got = _proxy_get_task(err, tls_settings)
    assert tls_failure_note(got) is True  # 两方向展开，被隐藏的 __context__ 也找得到
    assert got is err
    # 异常结构不变：cause 链原样
    assert got.__cause__ is not None
    assert isinstance(got.__cause__, httpx.ConnectError)


def test_t63_bare_ssl_error_recognized(tls_settings) -> None:
    err = _sse("handshake failed")
    got = _proxy_get_task(err, tls_settings)
    assert tls_failure_note(got) is True


def test_t63_transient_ssleof_not_recognized(tls_settings) -> None:
    err = ssl.SSLEOFError("EOF")
    got = _proxy_get_task(err, tls_settings)
    assert tls_failure_note(got) is None  # 瞬时类不作握手失败识别


def test_t63_unrecognized_read_error(tls_settings) -> None:
    err = A2AClientError("Network communication error: [Errno 104] Connection reset by peer")
    err.__cause__ = httpx.ReadError("reset", request=httpx.Request("POST", "https://svc/"))
    got = _proxy_get_task(err, tls_settings)
    assert tls_failure_note(got) is False  # 只提示，不识别


def test_t63_unrecognized_write_error(tls_settings) -> None:
    err = A2AClientError("Network communication error: [Errno 32] Broken pipe")
    err.__cause__ = httpx.WriteError("pipe", request=httpx.Request("POST", "https://svc/"))
    got = _proxy_get_task(err, tls_settings)
    assert tls_failure_note(got) is False


def test_t63_connect_error_without_ssl_no_note(tls_settings) -> None:
    err = A2AClientError("Network communication error: [Errno 111] Connection refused")
    err.__cause__ = httpx.ConnectError("refused", request=httpx.Request("POST", "https://svc/"))
    got = _proxy_get_task(err, tls_settings)
    assert tls_failure_note(got) is None  # 普通连接拒绝不注记


def test_t63_non_tls_target_no_note(tls_settings) -> None:  # noqa: ARG001
    """非目标 TLS 目标（仅认证扩展）：同样的异常不注记。"""
    err = _hidden_ctx_client_error()
    sec, t, shared, factory, _ = _auth_only(result=AuthMaterial(headers={"X-Api-Key": "tok"}))
    proxy = t.client(_card("https://card-addr/"))
    t.factory = _StubFactory(_StubRealClient(fail=err))  # noqa: SLF001
    assert t.has_tls is False

    async def go():
        await proxy.get_task(object())

    with pytest.raises(Exception) as info:
        asyncio.run(go())
    assert tls_failure_note(info.value) is None


def test_t63_note_idempotent_and_structure_unchanged(tls_settings) -> None:
    """注记幂等：同一异常对象二次经过代理（客户端已缓存）结构仍不变。"""
    err = _hidden_ctx_client_error()
    proxy = _tls_proxy(err, tls_settings)

    async def go():
        # 两次调用都必须原样抛出同一异常对象（第二次走已缓存的客户端）
        for _ in range(2):
            with pytest.raises(A2AClientError) as info:
                await proxy.get_task(object())
            assert info.value is err

    asyncio.run(go())
    assert tls_failure_note(err) is True
    assert isinstance(err.__cause__, httpx.ConnectError)
    assert err.__suppress_context__ is True
    # 客户端仍缓存（准备成功、业务失败不影响缓存）
    assert proxy.real is not None  # noqa: SLF001


# ────────────────────────── T87：OSE 分类与文案（3 例，不重发） ──────────────────────────


def _make_ose(target_id: str, http_status: int) -> OutboundSecurityError:
    ose = OutboundSecurityError(
        "auth_failed", "auth_failed/extension_error", target_id, "认证扩展抛出异常"
    )
    req = httpx.Request("GET", urlunsplit(("http", "token-svc", "/t", "", "")))
    ose.__cause__ = httpx.HTTPStatusError(
        f"{'Client' if http_status < 500 else 'Server'} error "
        f"'{http_status} {'Too Many Requests' if http_status == 429 else 'Service Unavailable'}' "
        f"for url 'http://token-svc/t'",
        request=req,
        response=httpx.Response(http_status, request=req),
    )
    return ose


@pytest.mark.parametrize(
    "exc_factory, expected_code, expected_message",
    [
        # 归类读原异常原文（照上游）：令牌服务 429 原文含 "429"／"too many requests"
        # → 限流（上游判据 "HTTP 429 rate limit" → REMOTE_RATE_LIMITED）；展示文案
        # 冲刷地址（原异常原文里的 for url '...' 被抹掉，逐字句按冲刷后形态钉）。
        (
            lambda: _make_ose("protocol-agent", 429),
            "REMOTE_RATE_LIMITED",
            "远端限流，拒收本次投递（出站安全准备失败：认证扩展失败，目标 protocol-agent："
            "Client error '429 Too Many Requests' ）",
        ),
        # 负照：目标标识 agent-429 含 429、但原异常（503 原文）无限流字样且标识不进匹配
        # → 不可用（照上游：匹配只读原异常）。
        (
            lambda: _make_ose("agent-429", 503),
            "REMOTE_UNAVAILABLE",
            "远端拒收本次投递（出站安全准备失败：认证扩展失败，目标 agent-429："
            "Server error '503 Service Unavailable' ）",
        ),
        # 已识别注记：TLS 提示在括号内、类名说明之后（非 OSE 路径，逐字不变）。
        (
            lambda: _make_bare_ssl(),
            "REMOTE_UNAVAILABLE",
            "远端拒收本次投递（certificate verify failed: unable to get local issuer certificate，"
            "TLS 握手失败，请核对证书、客户端证书与协议范围）",
        ),
    ],
    ids=["ose-429-protocol-agent", "ose-503-agent-429", "bare-ssl-noted"],
)
def test_t87_three_scenarios_classify_by_cause_text_no_resend(
    exc_factory, expected_code, expected_message
) -> None:
    exc = exc_factory()
    chunks, state = _run_stream(_raise_open(exc))
    assert state["opens"] == 1  # 不重发（OSE 不是协议库客户端错误）
    last = chunks[-1]
    assert last.code == expected_code
    assert last.message == expected_message  # 逐字（冲刷后形态，2026-10-21 实测）
    if isinstance(exc, OutboundSecurityError):
        assert "for url" not in last.message  # 冲刷契约：令牌服务地址不进文案
        assert "HTTP 429" not in last.message  # 展示仍走 str(OSE)，不写成 HTTP 429


def test_t87_protocol_cause_text_classified_protocol() -> None:
    """原异常原文含协议类字样 → 照上游归协议错误（判据抄上游测试 "malformed

    JSON-RPC response" → REMOTE_PROTOCOL_ERROR）；明确拒收不重发。
    """
    ose = OutboundSecurityError(
        "auth_failed", "auth_failed/extension_error", "balance", "认证扩展抛出异常"
    )
    ose.__cause__ = ValueError("malformed JSON-RPC response")
    chunks, state = _run_stream(_raise_open(ose))
    assert state["opens"] == 1
    last = chunks[-1]
    assert last.code == "REMOTE_PROTOCOL_ERROR"
    assert last.message == (
        "远端响应不合协议（出站安全准备失败：认证扩展失败，目标 balance"
        "：malformed JSON-RPC response）"
    )


def test_t87_no_cause_falls_back_to_reason_text() -> None:
    """无原异常的 OSE：归类回退自身原因句——不炸、原因句无协议类／限流字样→不可用；

    展示无尾句（无原异常原文）。
    """
    ose = OutboundSecurityError(
        "client_build", "client_build/address_mismatch", "target-x", "占位消息"
    )
    chunks, state = _run_stream(_raise_open(ose))
    assert state["opens"] == 1
    last = chunks[-1]
    assert last.code == "REMOTE_UNAVAILABLE"
    assert last.message == "远端拒收本次投递（出站安全准备失败：客户端创建失败，目标 target-x）"


def _make_bare_ssl() -> ssl.SSLError:
    err = _sse("certificate verify failed: unable to get local issuer certificate")
    note_tls_failure(err, recognized=True)
    return err


# ────────────────────────── T88：耗尽/拒收 4 形（连接次数照现行） ──────────────────────────


def _exc_recognized() -> A2AClientError:
    err = A2AClientError(
        "Network communication error: [SSL: CERTIFICATE_VERIFY_FAILED] certificate verify failed"
    )
    err.__cause__ = httpx.ConnectError(
        "verify failed", request=httpx.Request("POST", "https://svc/")
    )
    note_tls_failure(err, recognized=True)
    return err


def _exc_unrecognized() -> A2AClientError:
    err = A2AClientError("Network communication error: [Errno 104] Connection reset by peer")
    err.__cause__ = httpx.ReadError("reset", request=httpx.Request("POST", "https://svc/"))
    note_tls_failure(err, recognized=False)
    return err


def _exc_plain() -> A2AClientError:
    err = A2AClientError("Network communication error: [Errno 111] Connection refused")
    err.__cause__ = httpx.ConnectError("refused", request=httpx.Request("POST", "https://svc/"))
    return err


def test_t88_exhausted_recognized() -> None:
    """已识别注记 + 可重发：耗尽 4 次连接，提示在整句之后（右括号外）。"""
    chunks, state = _run_stream(_retryable_open(_exc_recognized))
    assert state["opens"] == 4  # 现行重发：首投 + 3 次
    last = chunks[-1]
    assert last.code == "REMOTE_UNAVAILABLE"
    assert (
        last.message == f"远端首投失败，已重发 3 次仍不可达（ConnectError）{_TLS_HINT_RECOGNIZED}"
    )


def test_t88_exhausted_unrecognized() -> None:
    """未识别注记 + 可重发：耗尽 4 次连接，提示在括号内类名之后。"""
    chunks, state = _run_stream(_retryable_open(_exc_unrecognized))
    assert state["opens"] == 4
    last = chunks[-1]
    assert last.message == (
        f"远端首投失败，已重发 3 次仍不可达（ReadError，{_TLS_HINT_UNRECOGNIZED}）"
    )


def test_t88_bare_ssl_rejected() -> None:
    """裸 ssl.SSLError（已识别）：不可重发，明确拒收 1 次连接，提示括号内追加。"""
    chunks, state = _run_stream(_retryable_open(_make_bare_ssl))
    assert state["opens"] == 1
    last = chunks[-1]
    assert last.code == "REMOTE_UNAVAILABLE"
    assert last.message.startswith("远端拒收本次投递（")
    assert last.message.endswith(f"，{_TLS_HINT_RECOGNIZED}）")


def test_t88_exhausted_unannotated_control() -> None:
    """无注记对照：耗尽 4 次连接，文案为现行原文、不含 TLS 提示。"""
    chunks, state = _run_stream(_retryable_open(_exc_plain))
    assert state["opens"] == 4
    last = chunks[-1]
    assert last.message == "远端首投失败，已重发 3 次仍不可达（ConnectError）"


# ────────────────────────── T37：扩展失败两次调用、protocol 目标 ──────────────────────────


def test_t37_two_calls_protocol_agent(tls_settings) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    shared = _shared_client()
    target = security.register_target(
        target_id="protocol-agent",
        url="https://svc/",
        tls=tls_settings,
        shared_client=shared,
        shared_factory=object(),
        shared_config=object(),
        make_factory=lambda c: (_StubFactory(_StubRealClient()), object()),
    )
    assert target is not None, "本用例的目标必须被接管"
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))
    auth = _RecordingAuthenticator(
        result=AuthMaterial(headers={"Authorization": "Bearer x"}), fail_first=1
    )
    target.authenticator = auth  # noqa: SLF001
    real = _StreamReal()
    factory = _StreamFactory(real)
    target.factory = factory  # noqa: SLF001

    request = _send_request()

    # 第一次调用：扩展失败 → OSE → REMOTE_UNAVAILABLE、不重发、文案固定句式
    async def open_stream_1():
        it = proxy.send_message(request)
        async for _ in it:
            yield _

    chunks, _ = _run_stream(open_stream_1)
    last = chunks[-1]
    assert last.code == "REMOTE_UNAVAILABLE"
    assert last.message.startswith(
        "远端拒收本次投递（出站安全准备失败：认证扩展失败，目标 protocol-agent"
    )
    # 目标标识含 protocol：仍不归协议错误（分类只看固定原因句）
    assert "protocol" in last.message.lower()  # 仅出现在目标标识里
    assert "RemoteProtocolError" not in last.message
    assert factory.created == 0  # 扩展在创建客户端之前失败
    assert real.closed is False

    # 第二次调用：扩展成功 → 建客户端并缓存 → 正常出事件
    async def second():
        events = []
        async for ev in proxy.send_message(request):
            events.append(ev)
        return events

    events = asyncio.run(second())
    assert events == [("ev", request)]
    assert factory.created == 1
    assert len(auth.calls) == 2
    # 参数按字面：adapter 类型、目标标识、Card 地址、场景名
    ref = auth.calls[0]
    assert ref.adapter_type == "A2A"
    assert ref.target_id == "protocol-agent"
    assert ref.url == "https://svc/"
    assert ref.credential_scene == "remote_auth_token"
    # 共享客户端仍可用
    assert not shared.is_closed


# ────────────────────────── T42：哨兵原文进展示与日志、不进分类 ──────────────────────────


def test_t42_sentinel_in_display_and_log(tls_settings, caplog) -> None:
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    target = _registered(security, tls_settings)
    assert target is not None, "本用例的目标必须被接管"
    proxy = target.client(_proto_card(("JSONRPC", "1.0", "https://svc/")))

    class _Boom:
        async def authenticate(self, _t):
            raise RuntimeError("token fetch failed SENTINEL-ERR-42")

    target.authenticator = _Boom()  # noqa: SLF001
    real = _StreamReal()
    target.factory = _StreamFactory(real)  # noqa: SLF001

    request = _send_request()

    async def open_stream():
        it = proxy.send_message(request)
        async for _ in it:
            yield _

    import logging  # noqa: PLC0415

    with caplog.at_level(
        logging.WARNING,
        logger="agent_runtime.adapters.outbound.security.secured_client",
    ):
        chunks, _ = _run_stream(open_stream)
    last = chunks[-1]
    # 哨兵原文进失败描述尾句（展示）
    assert "SENTINEL-ERR-42" in last.message
    assert last.message.startswith("远端拒收本次投递（出站安全准备失败：认证扩展失败，目标 t43")
    # 日志：目标标识在消息里、消息不含 str(异常)、异常对象经 exc_info 记录
    prep = [r for r in caplog.records if "安全准备失败" in r.getMessage()]
    assert prep, "准备失败 WARNING 未记录"
    rec = prep[0]
    assert "t43" in rec.getMessage()
    assert "SENTINEL-ERR-42" not in rec.getMessage()  # 消息不含 str(异常)
    assert rec.exc_info is not None
    assert rec.exc_info[0] is OutboundSecurityError


# ────────────────────────── §9.1 启动 WARNING（来源不同／http 明文） ──────────────────────────


def test_startup_http_plaintext_warning(tls_settings, caplog) -> None:
    """注入认证扩展 + 选出地址 http：启动 WARNING 提示认证头明文。"""
    import logging  # noqa: PLC0415

    sec, t, shared, factory, real = _auth_only(
        url="https://base/", result=AuthMaterial(headers={"X-Api-Key": "tok"})
    )
    with caplog.at_level(
        logging.WARNING,
        logger="agent_runtime.adapters.outbound.security.outbound_security",
    ):
        t.client(_card(urlunsplit(("http", "card-addr", "/", "", ""))))
    assert any("认证头将明文发出" in m and "t-auth" in m for m in caplog.messages)


def test_startup_no_plaintext_warning_for_https(tls_settings, caplog) -> None:
    import logging  # noqa: PLC0415

    sec, t, shared, factory, real = _auth_only(
        url="https://base/", result=AuthMaterial(headers={"X-Api-Key": "tok"})
    )
    with caplog.at_level(
        logging.WARNING,
        logger="agent_runtime.adapters.outbound.security.outbound_security",
    ):
        t.client(_card("https://card-addr/"))
    assert not any("明文" in m for m in caplog.messages)


def test_startup_verify_hostname_false_warning(tls_settings, caplog) -> None:
    """verify-hostname=false 的启用目标：启动 WARNING 提示不生效。"""
    import logging  # noqa: PLC0415


    settings = TlsSettings(
        enabled=True,
        ref="inline",
        key_store="",
        key_store_password=SecretValue.of(""),
        key_store_type="",
        trust_store=str(tls_settings.trust_store),
        trust_store_password=SecretValue.of(""),
        trust_store_type="PEM",
        enabled_protocols=("TLSv1.2", "TLSv1.3"),
        verify_hostname=False,
    )
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    with caplog.at_level(
        logging.WARNING,
        logger="agent_runtime.adapters.outbound.security.outbound_security",
    ):
        target = security.register_target(
            target_id="t54",
            url="https://svc/",
            tls=settings,
            shared_client=_shared_client(),
            shared_factory=object(),
            shared_config=object(),
            make_factory=lambda c: (_StubFactory(_StubRealClient()), object()),
        )
        assert target is not None, "本用例的目标必须被接管"
    assert target is not None
    assert any("verify-hostname=false，主机名校验已关闭" in m for m in caplog.messages)


def test_startup_takeover_info_log(tls_settings, caplog) -> None:
    """被接管目标：启动 INFO（目标标识、TLS 开关、协议范围、信任库类型）。"""
    import logging  # noqa: PLC0415

    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    with caplog.at_level(
        logging.INFO,
        logger="agent_runtime.adapters.outbound.security.outbound_security",
    ):
        security.register_target(
            target_id="t-info",
            url="https://svc/",
            tls=tls_settings,
            shared_client=_shared_client(),
            shared_factory=object(),
            shared_config=object(),
            make_factory=lambda c: (_StubFactory(_StubRealClient()), object()),
        )
    assert any("t-info 被接管" in m and "TLS 启用" in m and "PEM" in m for m in caplog.messages)
