# coding: utf-8
# pylint: disable=protected-access
"""A2A 安全通信层检视修复的确定性判据（Feat-Func-043b；修复提交 e0cfe5268，检视 R043-1 至 R043-5）。

## 每条判据钉的是什么

- R043-1：配置文件没有 `security` 段时，`RuntimeConfig.security` 取缺省段（详设 §6.3
  `field(default_factory=SecurityConfig)`），参考宿主仍为只用 `ref: inline` 的 TLS 端点构造
  出站安全件、装配检查不报 E22（§4.10 接线表第 2 步不以该段存在为条件）。修复有两层
  （配置缺省段、宿主去掉早退），只回退一层另一层会兜住，所以一条判据里三件事都断。
- R043-2：空白口令不进解密器、解出 `None` 归空口令（照 Java `TlsMaterialLoader.decryptPassword`；
  详设 §4.2.1「空白口令表示库无口令」）。`None` 那一腿必须用 PKCS12 库：PEM 未加密私钥对
  `None` 口令照样能加载，分辨不出。
- R043-3：受保护目标 Card 拉取失败记 WARNING，含目标标识与异常原文（§2.3.1、§4.3.1 分支②）；
  另一条判消息文本不含完整 Card 地址（§9.1「异常的 `str()` 不拼进日志消息文本」）。
- R043-4：认证扩展返回含控制字符的头值或不合 token 规则的头名，在准备期以
  `auth_failed/header_invalid` 拒绝，不发业务请求、不重发，令牌原文不进任何日志（§2.3.1、§9.1、C10）。
  修复前的泄漏点是 `stream_with_fallback` 用 `%s` 打印整个异常，所以必须经它驱动。
- R043-5：回调配置的 `token` 或 `credentials` 含换行时不发认证头、日志无凭据原文（C13）。

## 替身只替换不可控外部

真 `ConfigLoader`、真 `build_ssl_context`、真 `OutboundSecurity`／`SecuredA2AClient`、真协议库客户端、
真 `stream_with_fallback`、真 `TrustedWebhookSender`。远端用回环真 TCP 服务（R043-4、R043-5）或
`httpx.MockTransport`（R043-3，只替换远端 Card 服务）。证书在进程内用 `cryptography` 现场生成。
"""
from __future__ import annotations

import asyncio
import datetime
import importlib
import logging
import sys
from pathlib import Path
from typing import Any

import httpx
import pytest

from agent_runtime.adapters.outbound.security.ssl_context import build_ssl_context
from agent_runtime.adapters.outbound.security.tls_material import resolve_tls_material
from agent_runtime.ports.outbound_security import (
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
)
from agent_runtime.ports.secret import SecretValue

_SUBTREE = Path(__file__).resolve().parents[2]


# ── 证书材料（进程内生成，不落固定路径）──────────────────────────


def _self_signed_ca() -> Any:
    from cryptography import x509  # noqa: PLC0415
    from cryptography.hazmat.primitives import hashes  # noqa: PLC0415
    from cryptography.hazmat.primitives.asymmetric import ec  # noqa: PLC0415
    from cryptography.x509.oid import NameOID  # noqa: PLC0415

    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "r043-test-ca")])
    now = datetime.datetime.now(datetime.timezone.utc)
    return (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=1))
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(digital_signature=True, content_commitment=False, key_encipherment=False,
                          data_encipherment=False, key_agreement=False, key_cert_sign=True,
                          crl_sign=True, encipher_only=False, decipher_only=False),
            critical=True,
        )
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(key.public_key()), critical=False
        )
        .sign(key, hashes.SHA256())
    )


@pytest.fixture
def pem_ca(tmp_path: Path) -> str:
    from cryptography.hazmat.primitives import serialization  # noqa: PLC0415

    path = tmp_path / "ca.pem"
    path.write_bytes(_self_signed_ca().public_bytes(serialization.Encoding.PEM))
    return str(path)


@pytest.fixture
def p12_trust_store_without_password(tmp_path: Path) -> str:
    """只含受信证书、不加密的 PKCS12 信任库（无口令）。"""
    from cryptography.hazmat.primitives import serialization  # noqa: PLC0415
    from cryptography.hazmat.primitives.serialization import pkcs12  # noqa: PLC0415

    path = tmp_path / "trust.p12"
    path.write_bytes(
        pkcs12.serialize_key_and_certificates(
            b"r043", None, None, [_self_signed_ca()], serialization.NoEncryption()
        )
    )
    return str(path)


class _RecordingDecryptor:
    """宿主解密器替身：记下每次调用；空白密文即抛（AES-GCM／KMS 类实现的常见行为）。"""

    def __init__(self, plain: Any = "unused") -> None:
        self.calls: list[tuple[str, str]] = []
        self._plain = plain

    def decrypt(self, ciphertext: str, *, scene: str = "") -> Any:
        self.calls.append((scene, ciphertext))
        if not ciphertext.strip():
            raise ValueError("ciphertext must not be empty")
        return self._plain


# ── R043-1 ──────────────────────────────────────────────────────


@pytest.fixture
def host_app_module(monkeypatch):
    """参考宿主组合根 `deploy/host_app.py`（不在包内，按 `test_outbound_security_wiring.py` 的写法加路径）。"""
    monkeypatch.syspath_prepend(str(_SUBTREE / "deploy"))
    sys.modules.pop("host_app", None)
    module = importlib.import_module("host_app")
    yield module
    sys.modules.pop("host_app", None)


def test_r043_1_inline_tls_endpoint_without_security_section_still_builds_outbound_security(
    tmp_path: Path, host_app_module: Any
) -> None:
    """R043-1：配置里只有一个 `ref: inline` 的 TLS 端点、没有 `security` 段。

    期望（详设 §6.3、§4.10 接线表第 2 步、C01「`ref=inline` 完全不读全局」）：
    ①`RuntimeConfig.security` 是缺省段，全局 TLS 未启用；②参考宿主构造出 `OutboundSecurity`；
    ③同步装配检查通过，不报 E22（`tls_config/security_missing`，§8 的含义是「装配函数没收到安全对象」，
    不是配置缺段）。修复前：①为 `None`、②为 `None`、③抛 `ConfigError`。
    """
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )
    from agent_runtime.bootstrap.config.loader import (  # noqa: PLC0415
        ConfigLoader,
        ConfigSource,
        SourceKind,
    )
    from agent_runtime.bootstrap.config.runtime_config import (  # noqa: PLC0415
        RuntimeConfig,
        SecurityConfig,
    )
    from agent_runtime.bootstrap.remote_wiring import (  # noqa: PLC0415
        _check_outbound_security_config,
    )

    path = tmp_path / "runtime.yaml"
    path.write_text(
        "openjiuwen:\n"
        "  service:\n"
        "    a2a:\n"
        "      remote-invocation:\n"
        "        endpoints:\n"
        "          - agent-id: wealth-advisor\n"
        "            url: https://wealth.internal:8443\n"
        "            tls:\n"
        "              enabled: true\n"
        "              ref: inline\n"
        "              trust-store: /etc/runtime/tls/wealth-ca.pem\n"
        "              trust-store-type: PEM\n",
        encoding="utf-8",
    )
    config = ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))
    endpoints = config.a2a.remote_invocation.endpoints
    assert endpoints[0].tls is not None and endpoints[0].tls.enabled, "前提：端点确实启用了 inline TLS"

    assert config.security == SecurityConfig(), "无 security 段取缺省段（§6.3），不是 None"
    assert config.security.tls.enabled is False

    security = host_app_module.build_outbound_security(config, endpoints)
    assert isinstance(security, OutboundSecurity), "端点启用目标 TLS 即构造安全件，不以 security 段存在为条件"
    assert security.global_tls.enabled is False

    _check_outbound_security_config(
        security, endpoints, config.a2a.remote_invocation.session_headers
    )


def test_r043_1_host_builds_outbound_security_when_the_config_object_has_no_security_section(
    host_app_module: Any,
) -> None:
    """R043-1 宿主一层：`build_outbound_security` 收的是任意配置对象（形参 `Any`），对象上没有安全段
    （`security` 为空）而有端点启用目标 TLS 时，照样构造 `OutboundSecurity`，全局段取缺省。

    上一条走真加载器，缺省段已由配置一层补上，宿主一层的早退被兜住、单独回退它不转红；本条把配置一层
    拿掉，单独钉宿主一层（详设 §4.10 接线表第 2 步：构造条件只看端点）。
    """
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )

    class _Tls:
        enabled = True

    class _Endpoint:
        agent_id = "wealth-advisor"
        url = "https://wealth.internal:8443"
        tls = _Tls()

    class _ConfigWithoutSecurity:
        credential = None
        security = None

    security = host_app_module.build_outbound_security(_ConfigWithoutSecurity(), [_Endpoint()])
    assert isinstance(security, OutboundSecurity), "构造条件只看端点，不看配置对象有没有安全段"
    assert security.global_tls.enabled is False


# ── R043-2 ──────────────────────────────────────────────────────


@pytest.mark.parametrize("blank", ["", "   "], ids=["empty", "whitespace"])
def test_r043_2_blank_password_never_reaches_the_decryptor(pem_ca: str, blank: str) -> None:
    """R043-2：只配 PEM 信任库、口令空白，解密器遇空白即抛 → 上下文照常建成、解密器 0 次调用。

    依据：Java `TlsMaterialLoader.decryptPassword` 对 `ciphertext == null || ciphertext.isBlank()`
    直接返回空口令、不进解密器；详设 §4.2.1「空白口令表示库无口令」。修复前两个库（含未配置的
    客户端证书库）的空口令都送进解密器，得到假的 `tls_material/password_invalid`。
    """
    tls = TlsSettings(
        enabled=True,
        ref="inline",
        trust_store=pem_ca,
        trust_store_type="PEM",
        trust_store_password=SecretValue.of(blank),
    )
    material = resolve_tls_material("agent-pem", tls, GlobalTlsSettings())
    decryptor = _RecordingDecryptor()

    ctx = build_ssl_context("agent-pem", material, decryptor)

    assert decryptor.calls == [], f"空白口令不得进解密器：{decryptor.calls}"
    assert ctx.cert_store_stats()["x509_ca"] == 1, "只信任该库里的那一张 CA"


def test_r043_2_decryptor_returning_none_counts_as_no_password(
    p12_trust_store_without_password: str,
) -> None:
    """R043-2：口令非空（占位密文）、解密器解出 `None` → 按空口令处理，无口令的 PKCS12 信任库照常加载。

    依据同上（Java 对解出 `null` 同样归空）。修复前 `None` 原样下传，`None.encode` 在读取件里被
    归成 `tls_material/store_unreadable`。
    """
    tls = TlsSettings(
        enabled=True,
        ref="inline",
        trust_store=p12_trust_store_without_password,
        trust_store_type="PKCS12",
        trust_store_password=SecretValue.of("ENC(placeholder)"),
    )
    material = resolve_tls_material("agent-p12", tls, GlobalTlsSettings())
    decryptor = _RecordingDecryptor(plain=None)

    ctx = build_ssl_context("agent-p12", material, decryptor)

    assert decryptor.calls == [("tls_truststore_password", "ENC(placeholder)")]
    assert ctx.cert_store_stats()["x509_ca"] == 1


# ── R043-3 ──────────────────────────────────────────────────────

_CARD_BASE = "https://remote.example:8443/tenant-a"
_TLS_ALERT = "[SSL: TLSV13_ALERT_CERTIFICATE_REQUIRED] tlsv13 alert certificate required"


def _card_transport(mode: str) -> httpx.MockTransport:
    """远端 Card 服务替身：`tls_alert` 模拟要求客户端证书才给 Card 的握手失败，`http_404` 模拟 Card 不在根路径。"""

    def handler(request: httpx.Request) -> httpx.Response:
        if mode == "tls_alert":
            raise httpx.ConnectError(_TLS_ALERT, request=request)
        return httpx.Response(404, text="not found")

    return httpx.MockTransport(handler)


async def _fetch_card_logging(mode: str, caplog: pytest.LogCaptureFixture) -> tuple[Any, list[logging.LogRecord]]:
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )
    from agent_runtime.ports.external_auth import AuthMaterial  # noqa: PLC0415

    class _Auth:
        @staticmethod
        def authenticate(target: Any) -> Any:  # noqa: ARG004
            return AuthMaterial.none()

    shared = httpx.AsyncClient(transport=_card_transport(mode))
    try:
        security = OutboundSecurity(authenticator=_Auth())
        target = security.register_target(
            target_id="agent-x",
            url=_CARD_BASE,
            tls=None,
            shared_client=shared,
            shared_factory=object(),
            shared_config=object(),
            make_factory=lambda _c: (None, None),
        )
        assert target is not None, "前提：注入了认证扩展，目标被接管"
        caplog.clear()
        with caplog.at_level(logging.DEBUG):
            card = await target.fetch_card()
        records = [
            r for r in caplog.records
            if r.name.startswith("agent_runtime") and r.levelno >= logging.WARNING
        ]
        return card, records
    finally:
        await shared.aclose()


_MODES = [("tls_alert", "TLSV13_ALERT_CERTIFICATE_REQUIRED"), ("http_404", "404")]


@pytest.mark.parametrize(("mode", "cause_marker"), _MODES, ids=[m for m, _ in _MODES])
async def test_r043_3_card_fetch_failure_logs_one_warning_with_target_and_cause(
    mode: str, cause_marker: str, caplog: pytest.LogCaptureFixture
) -> None:
    """R043-3：受保护目标 Card 拉取失败 → 返回 `None`，且 runtime 记恰一条 WARNING，含目标标识与异常原文。

    依据：详设 §2.3.1 `SecuredTarget.fetch_card` 行「日志记异常原文（照上游 `A2AAgentCardDiscovery`
    记 `getMessage()`）」；Java `log.warn("Failed to discover {}, retry every {}s: {}", ..., e.getMessage())`。
    修复前 `except Exception: return None`，runtime 一行日志都没有。
    """
    card, records = await _fetch_card_logging(mode, caplog)

    assert card is None, "拉取失败按降级语义返回 None"
    assert len(records) == 1, [r.getMessage() for r in records]
    record = records[0]
    assert record.levelno == logging.WARNING
    assert "agent-x" in record.getMessage(), "须带目标标识"
    assert cause_marker in record.getMessage(), f"须带异常原文：{record.getMessage()!r}"


_SECRET = "s3cr3t-TOKEN-value"


class _LoopbackServer:
    """回环真 TCP 服务：记下收到的全部字节，对任何请求回给定状态码。"""

    def __init__(self, status_line: bytes) -> None:
        self.received = bytearray()
        self.connections = 0
        self._status_line = status_line
        self._server: Any = None
        self.port = 0

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self.connections += 1
        try:
            head = await reader.readuntil(b"\r\n\r\n")
        except (asyncio.IncompleteReadError, asyncio.LimitOverrunError) as exc:
            self.received += getattr(exc, "partial", b"") or b""
            writer.close()
            return
        self.received += head
        length = 0
        for line in head.split(b"\r\n"):
            if line.lower().startswith(b"content-length:"):
                length = int(line.split(b":", 1)[1].strip() or 0)
        if length:
            self.received += await reader.readexactly(length)
        writer.write(self._status_line + b"\r\ncontent-length: 0\r\nconnection: close\r\n\r\n")
        await writer.drain()
        writer.close()

    async def __aenter__(self) -> "_LoopbackServer":
        self._server = await asyncio.start_server(self._serve, "127.0.0.1", 0)
        self.port = self._server.sockets[0].getsockname()[1]
        return self

    async def __aexit__(self, *exc: Any) -> None:
        self._server.close()
        await self._server.wait_closed()


def _all_log_text(caplog: pytest.LogCaptureFixture) -> str:
    """全部记录的消息与回溯文本（`exc_info` 带出的异常原文同样算进日志）。"""
    formatter = logging.Formatter("%(name)s %(levelname)s %(message)s")
    return "\n".join(formatter.format(record) for record in caplog.records)


_BAD_HEADERS = {
    "value-vt": {"Authorization": f"Bearer {_SECRET}\x0b"},
    "value-soh": {"Authorization": f"Bearer {_SECRET}\x01x"},
    "value-del": {"Authorization": f"Bearer {_SECRET}\x7f"},
    "value-trailing-space": {"Authorization": f"Bearer {_SECRET} "},
    "name-not-token": {"X Auth": f"Bearer {_SECRET}"},
}


@pytest.mark.parametrize("case", list(_BAD_HEADERS))
async def test_r043_4_illegal_auth_header_is_rejected_before_send_and_never_logged(
    case: str, caplog: pytest.LogCaptureFixture
) -> None:
    """R043-4：认证扩展返回非法头名或头值 → 准备期 `auth_failed/header_invalid`，不发业务请求、不重发，
    令牌原文不出现在任何日志（含回溯文本）。

    依据：详设 §2.3.1 请求头校验行「非法头值不放过去，是因为 httpx 会对含换行的值抛出协议错误并重连，
    且把值写进第三方日志」；§9.1「禁止入日志：认证头的值」；C10；§8 E12（认证头不合法）；T37 同族
    「安全准备失败……无业务 POST，不重发」。字段规则取 RFC 9110（token 头名；字段值不含除水平制表外的
    控制字符、首尾无空白）。修复前只拦 `\\r \\n \\0`，其余字符到发送期才被 h11 拒绝，异常文案带完整头值，
    `stream_with_fallback` 的重发 WARNING 用 `%s` 打印整个异常，令牌进日志并白重发。
    """
    from a2a.client import ClientConfig, ClientFactory  # noqa: PLC0415
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        AgentCapabilities,
        AgentCard,
        AgentInterface,
        Message,
        Part,
        Role,
        SendMessageRequest,
    )

    from agent_runtime.adapters.outbound.remote.resilient_stream import (  # noqa: PLC0415
        stream_with_fallback,
    )
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )
    from agent_runtime.ports.external_auth import AuthMaterial  # noqa: PLC0415

    headers = _BAD_HEADERS[case]

    class _Auth:
        def __init__(self) -> None:
            self.calls = 0

        def authenticate(self, target: Any) -> Any:  # noqa: ARG002
            self.calls += 1
            return AuthMaterial(headers=dict(headers))

    caplog.set_level(logging.DEBUG)
    async with _LoopbackServer(b"HTTP/1.1 500 x") as server:
        shared = httpx.AsyncClient()
        try:
            config = ClientConfig(httpx_client=shared, streaming=False)
            factory = ClientFactory(config)
            auth = _Auth()
            security = OutboundSecurity(authenticator=auth)
            base = f"http://127.0.0.1:{server.port}"
            target = security.register_target(
                target_id="agent-x",
                url=base,
                tls=None,
                shared_client=shared,
                shared_factory=factory,
                shared_config=config,
                make_factory=lambda _c: (None, None),
            )
            card = AgentCard(
                name="x",
                capabilities=AgentCapabilities(streaming=False),
                supported_interfaces=[
                    AgentInterface(url=f"{base}/rpc", protocol_binding="JSONRPC", protocol_version="1.0")
                ],
            )
            proxy = target.client(card)
            request = SendMessageRequest(
                message=Message(message_id="m1", role=Role.ROLE_USER, parts=[Part(text="hi")])
            )
            opened = 0
            first_exc: list[BaseException] = []

            async def open_stream():
                nonlocal opened
                opened += 1
                try:
                    async for event in proxy.send_message(request):
                        yield event
                except Exception as exc:
                    first_exc.append(exc)
                    raise

            async def no_sleep(_seconds: float) -> None:
                return None

            try:
                stream = stream_with_fallback(
                    open_stream,
                    remote_task_id_of=lambda: "",
                    delivery_acknowledged=lambda: False,
                    sleep=no_sleep,
                )
                _out = [chunk async for chunk in stream]
            except Exception as exc:  # noqa: BLE001  落到哪一层由下面的断言判
                first_exc.append(exc)
        finally:
            await shared.aclose()

    assert first_exc, "前提：本次调用确实失败了"
    exc = first_exc[0]
    assert isinstance(exc, OutboundSecurityError), f"须在准备期拒绝，得到 {type(exc).__name__}: {exc}"
    assert (exc.kind, exc.code) == ("auth_failed", "auth_failed/header_invalid")
    assert opened == 1, f"准备期的确定性失败不重发：open_stream 被调 {opened} 次"
    assert bytes(server.received) == b"", "非法头值不放过去：远端不得收到业务请求"
    assert _SECRET not in str(exc)
    assert _SECRET not in _all_log_text(caplog), "令牌原文不得进任何日志（含异常回溯）"


# ── R043-5 ──────────────────────────────────────────────────────

_CRED = "cred-SECRET-123"


def _push_config(url: str, case: str, *, suffix: str) -> Any:
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        AuthenticationInfo,
        TaskPushNotificationConfig,
    )

    if case == "token":
        return TaskPushNotificationConfig(url=url, token=_CRED + suffix)
    return TaskPushNotificationConfig(
        url=url, authentication=AuthenticationInfo(scheme="Basic", credentials=_CRED + suffix)
    )


async def _deliver_once(config_for: Any) -> bytes:
    """经真 `TrustedWebhookSender` 向回环服务投一次终态通知，返回服务端收到的原始字节。"""
    from a2a.types.a2a_pb2 import Task, TaskState, TaskStatus  # noqa: PLC0415

    from agent_runtime.adapters.inbound.a2a.webhook import (  # noqa: PLC0415
        TrustedWebhookSender,
        WebhookSettings,
    )

    class _Store:
        def __init__(self, configs: list[Any]) -> None:
            self._configs = configs

        async def get_info(self, task_id: str, ctx: Any) -> list[Any]:  # noqa: ARG002
            return self._configs

    async with _LoopbackServer(b"HTTP/1.1 200 OK") as server:
        client = httpx.AsyncClient()
        try:
            config = config_for(f"http://127.0.0.1:{server.port}/cb")
            # 回环接收端须写进受信任主机清单才会被投递（上游同类判据同样配
            # `callback-allowed-hosts=127.0.0.1`）；否则非公网目标在投递前即被拒。
            settings = WebhookSettings(enabled=True, allowed_hosts=["127.0.0.1"])
            sender = TrustedWebhookSender(client, _Store([config]), settings=settings)
            task = Task(id="t1", status=TaskStatus(state=TaskState.TASK_STATE_COMPLETED))
            await sender.send_notification("t1", task)
        finally:
            await client.aclose()
    return bytes(server.received)


_WEBHOOK_CASES = {"token-newline": ("token", "\n"), "credentials-crlf": ("credentials", "\r\nX-Evil: 1")}


@pytest.mark.parametrize("case", list(_WEBHOOK_CASES))
async def test_r043_5_webhook_credential_with_newline_sends_no_auth_header_and_never_logs_it(
    case: str, caplog: pytest.LogCaptureFixture
) -> None:
    """R043-5：推送配置的 `token` 或 `authentication.credentials` 含换行 → 不发认证头、日志无凭据原文。

    依据：详设 C13「两者都不进日志」；§10「扩展返回的非法头值（含换行）在发送前拒绝，不让它进入第三方
    日志」（回调一侧对齐出站认证一侧）。修复前 h11 在发送期以 `Illegal header value b'<完整值>'` 拒绝，
    投递失败的 ERROR 日志把凭据原文写进去。

    **对照腿防空绿**：同一装配、去掉换行的合法凭据必须真发出认证头（C13 的正向规则：`token` 非空白发
    `Authorization: Bearer <token>`；仅 `authentication` 完整时发 `Authorization: <scheme> <credentials>`）。
    本判据不断言非法那一腿的通知是否照常投出（Java `HttpRequest.Builder.header` 对非法值在构造期抛错、
    整条不发，与本侧「去头照发」形态不同，是否对齐不在本条范围），只断「若有请求到达，其中没有认证头与凭据」。
    """
    field, bad_suffix = _WEBHOOK_CASES[case]

    caplog.set_level(logging.DEBUG)
    raw_bad = await _deliver_once(lambda url: _push_config(url, field, suffix=bad_suffix))
    bad_log_text = _all_log_text(caplog)
    caplog.clear()
    raw_good = await _deliver_once(lambda url: _push_config(url, field, suffix=""))

    assert b"authorization: " in raw_good.lower() and _CRED.encode() in raw_good, (
        "对照：合法凭据须真发出认证头，否则下面的「没有认证头」是空绿"
    )
    lowered = raw_bad.lower()
    assert b"authorization:" not in lowered, "非法凭据不得以任何形态进认证头"
    assert b"x-a2a-notification-token:" not in lowered
    assert _CRED.lower().encode() not in lowered
    assert _CRED not in bad_log_text, "凭据原文不得进任何日志（含异常回溯）"
