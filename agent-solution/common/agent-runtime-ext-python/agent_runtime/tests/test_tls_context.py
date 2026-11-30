# coding: utf-8
"""安全上下文构造（Feat-Func-043b T49-T53/T57/§4.2/§4.3.3/§9 日志安全）。

本地起 TLS 服务器（127.0.0.1 随机端口）做真握手判据：信任库决定谁能连上；
客户端证书让服务器看到它的主体（T57，两种库类型都实测）；失败按 E06/E07/
E20/E21 归码，文案含目标与库位置、不含口令。
"""

from __future__ import annotations

import asyncio
import datetime
import ipaddress
import re
import ssl
from pathlib import Path

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

from agent_runtime.adapters.outbound.security.ssl_context import (
    build_ssl_context,
)
from agent_runtime.ports.outbound_security import OutboundSecurityError

# ────────────────────────── 证书材料 ──────────────────────────


def _key():
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def _name(cn: str):
    return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])


def _issue(subject: str, key, *, signer=None, ca: bool = False, san=()):
    """签一张测试证书；`signer` 为（签发者私钥，签发者证书），不给即自签。

    CA 证书带基本约束与密钥用途：OpenSSL 3.5 严格校验（Python 3.13 的缺省上下文开 VERIFY_X509_STRICT）要求 CA 证书带它；
    每张证书都带 SKID 与 AKID：同一版本校验链时缺了报 Missing Authority Key Identifier。
    """
    signer_key, signer_cert = signer if signer is not None else (key, None)
    now = datetime.datetime.now(datetime.timezone.utc)
    extensions = [
        (x509.SubjectKeyIdentifier.from_public_key(key.public_key()), False),
        (x509.AuthorityKeyIdentifier.from_issuer_public_key(signer_key.public_key()), False),
    ]
    if ca:
        usage = dict.fromkeys(("content_commitment", "key_encipherment", "data_encipherment", "key_agreement",
                               "encipher_only", "decipher_only"), False)
        extensions += [(x509.BasicConstraints(ca=True, path_length=None), True),
                       (x509.KeyUsage(digital_signature=True, key_cert_sign=True, crl_sign=True, **usage), True)]
    if san:
        extensions.append((x509.SubjectAlternativeName(list(san)), False))
    builder = x509.CertificateBuilder(
        subject_name=_name(subject),
        issuer_name=_name(subject) if signer_cert is None else signer_cert.subject,
        public_key=key.public_key(),
        serial_number=x509.random_serial_number(),
        not_valid_before=now - datetime.timedelta(minutes=5),
        not_valid_after=now + datetime.timedelta(days=30),
    )
    for extension, critical in extensions:
        builder = builder.add_extension(extension, critical=critical)
    return builder.sign(signer_key, hashes.SHA256())


def _self_signed(key, cn: str, *, is_ca: bool):
    """自签证书。同目录与 harness 侧的判据按这个名字导入，签法见 `_issue`。"""
    return _issue(cn, key, ca=is_ca)


# ────────────────────────── 材料 ──────────────────────────


def _material(**kw):
    base = dict(
        key_store_location="",
        key_store_password="",
        key_store_type="",
        trust_store_location="",
        trust_store_password="",
        trust_store_type="",
        enabled_protocols=("TLSv1.2", "TLSv1.3"),
        verify_hostname=True,
    )
    base.update(kw)
    from types import SimpleNamespace  # noqa: PLC0415

    return SimpleNamespace(**base)


# ────────────────────────── 本地 TLS 服务器 ──────────────────────────


async def _serve_tls(server_pem: Path, *, require_client_cert: bool, ca_pem: Path | None):
    """起一个回显服务器；返回 (server, port, seen_client_subjects)。"""
    server_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_ctx.load_cert_chain(str(server_pem))
    if require_client_cert:
        server_ctx.load_verify_locations(str(ca_pem))
        server_ctx.verify_mode = ssl.CERT_REQUIRED

    subjects: list = []

    async def _handler(reader, writer):
        try:
            await asyncio.wait_for(reader.readline(), timeout=10.0)
            peer = writer.get_extra_info(
                "peercert"
            )  # asyncio 的 API（非 SSLSocket 的 getpeercert）
            if peer:
                for rdn in peer.get("subject", ()):
                    for key, value in rdn:
                        if key == "commonName":
                            subjects.append(value)
            writer.write(b"ok\n")
            await writer.drain()
        except Exception:  # noqa: BLE001  客户端异常退出时不卡死服务器任务
            pass
        finally:
            writer.close()

    server = await asyncio.start_server(_handler, "127.0.0.1", 0, ssl=server_ctx)
    socks = server.sockets  # 3.13+ 为属性；旧版本为方法——两种都兼容
    if not isinstance(socks, tuple):
        socks = socks()
    port = socks[0].getsockname()[1]
    return server, port, subjects


async def _client_hello(ctx: ssl.SSLContext, port: int, host: str = "127.0.0.1") -> str:
    """连接→发一行→读服务器回应；握手与读写都有超时（卡住即失败）。"""
    reader, writer = await asyncio.wait_for(
        asyncio.open_connection(host, port, ssl=ctx), timeout=15.0
    )
    try:
        writer.write(b"hello\n")
        await writer.drain()
        line = await asyncio.wait_for(reader.readline(), timeout=15.0)
    except asyncio.TimeoutError as exc:
        raise AssertionError(f"TLS 往返超时（握手或读取卡在 {port}）") from exc
    finally:
        writer.close()
    return line.decode().strip()


# ────────────────────────── 协议范围（T49） ──────────────────────────


def test_protocol_scope_only_tls13() -> None:
    ctx = build_ssl_context("t", _material(enabled_protocols=("TLSv1.3",)))
    assert ctx.minimum_version is ssl.TLSVersion.TLSv1_3
    assert ctx.maximum_version is ssl.TLSVersion.TLSv1_3


def test_protocol_scope_default_range() -> None:
    ctx = build_ssl_context("t", _material(enabled_protocols=("TLSv1.2", "TLSv1.3")))
    assert ctx.minimum_version is ssl.TLSVersion.TLSv1_2
    assert ctx.maximum_version is ssl.TLSVersion.TLSv1_3


def test_protocol_scope_only_12() -> None:
    ctx = build_ssl_context("t", _material(enabled_protocols=("TLSv1.2",)))
    assert ctx.minimum_version is ssl.TLSVersion.TLSv1_2
    assert ctx.maximum_version is ssl.TLSVersion.TLSv1_2


def test_check_hostname_flag_follows_material() -> None:
    assert build_ssl_context("t", _material(verify_hostname=True)).check_hostname is True
    assert build_ssl_context("t", _material(verify_hostname=False)).check_hostname is False


# ────────────────────────── 信任库（T50/T52） ──────────────────────────


_SUBTREE = Path(__file__).resolve().parents[2]


def _requirement_name(requirement: str) -> str:
    """依赖声明串里的包名（PEP 508 名字部分，小写）。"""
    match = re.match(r"[A-Za-z0-9._-]+", requirement.strip())
    return match.group(0).lower() if match else ""


def test_pem_trust_store_garbage_and_empty(tmp_path) -> None:
    bad = tmp_path / "bad.pem"
    bad.write_bytes(b"not a pem at all")
    with pytest.raises(OutboundSecurityError) as exc:
        build_ssl_context("t43", _material(trust_store_location=str(bad), trust_store_type="PEM"))
    assert exc.value.code == "tls_material/store_unreadable"
    empty = tmp_path / "empty.pem"
    empty.write_bytes(b"")
    with pytest.raises(OutboundSecurityError) as exc:
        build_ssl_context("t43", _material(trust_store_location=str(empty), trust_store_type="PEM"))
    assert exc.value.code == "tls_material/store_unreadable"


# ────────────────────────── lead-0288 补测 B1（T10/T11/T12/T13/T14/T16/T18/T23） ──────────────────────────


def _server_pem_signed_by(tmp_path: Path, ca_key, ca_cert, name: str) -> Path:
    """由给定 CA 签发的服务器证书＋私钥（SAN 含 127.0.0.1，可被主机名校验）。"""
    key = _key()
    cert = _issue("localhost", key, signer=(ca_key, ca_cert),
                  san=(x509.DNSName("localhost"), x509.IPAddress(ipaddress.ip_address("127.0.0.1"))))
    path = tmp_path / f"{name}.pem"
    pkcs8 = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                              serialization.NoEncryption())
    path.write_bytes(cert.public_bytes(serialization.Encoding.PEM) + pkcs8)
    return path


def test_trust_pkcs12_key_only_no_trusted_cert(tmp_path) -> None:
    """T23 第一形态：信任库 PKCS12 只含客户端密钥（零证书）→ no_trusted_cert，文案含位置。

    次序对齐上游（详设 §4.2.3 订正 2026-10-21、§12 T23）：上游对私钥条目静默忽略，
    私钥而零证书即「无受信证书」；私钥且证书数 > 0 才判 key_in_truststore。
    """
    from cryptography.hazmat.primitives.serialization import pkcs12  # noqa: PLC0415

    key = _key()
    p12 = tmp_path / "keyonly.p12"
    p12.write_bytes(
        pkcs12.serialize_key_and_certificates(
            None,
            key,
            None,
            None,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    with pytest.raises(OutboundSecurityError) as exc:
        build_ssl_context(
            "t23", _material(trust_store_location=str(p12), trust_store_type="PKCS12")
        )
    e = exc.value
    assert e.kind == "tls_material"
    assert e.code == "tls_material/no_trusted_cert"
    assert e.target_id == "t23"
    assert str(p12) in str(e)


# ────────────────────────── lead-0288 补测 B3（T60） ──────────────────────────


def test_t60_system_trust_not_merged(tmp_path, monkeypatch) -> None:
    """T60：信任面两态都不并入系统信任——

    ①无信任库（默认信任）连自签服务器：系统信任不认自签，握手失败；
    ②信任库只含 CA-X，服务器由 CA-Y 签发且 CA-Y 已放进系统信任（SSL_CERT_FILE）：
    仍失败（只信库内证书，不与系统信任合并）。
    对照：默认上下文（SSL_CERT_FILE 生效）连 CA-Y 服务器成功——证明 CA-Y 确在系统信任面。
    """
    ca_x_key = _key()
    ca_x = _issue("T60CA-X", ca_x_key, ca=True)
    ca_x_pem = tmp_path / "ca_x.pem"
    ca_x_pem.write_bytes(ca_x.public_bytes(serialization.Encoding.PEM))
    ca_y_key = _key()
    ca_y = _issue("T60CA-Y", ca_y_key, ca=True)
    ca_y_pem = tmp_path / "ca_y.pem"
    ca_y_pem.write_bytes(ca_y.public_bytes(serialization.Encoding.PEM))
    monkeypatch.setenv("SSL_CERT_FILE", str(ca_y_pem))

    dir_self = tmp_path / "self"
    dir_y = tmp_path / "y"
    dir_self.mkdir()
    dir_y.mkdir()
    # ①的服务器由 CA-Z 签（CA-Z 既不在目标信任库也不在系统信任）
    ca_z_key = _key()
    ca_z = _issue("T60CA-Z", ca_z_key, ca=True)
    self_signed_pem = _server_pem_signed_by(dir_self, ca_z_key, ca_z, name="self")
    server_y_pem = _server_pem_signed_by(dir_y, ca_y_key, ca_y, name="y")

    async def run():
        # ①无信任库（默认信任）连自签服务器：失败
        server1, port1, _seen1 = await _serve_tls(
            self_signed_pem, require_client_cert=False, ca_pem=None
        )
        try:
            ctx_none = build_ssl_context("t60a", _material())
            try:
                await _client_hello(ctx_none, port1)
                raise AssertionError("①自签服务器在无信任库（默认信任）下握手成功")
            except ssl.SSLError:
                pass
        finally:
            server1.close()

        # 对照：默认上下文（系统信任 = CA-Y）连 CA-Y 签的服务器：成功
        server2, port2, _seen2 = await _serve_tls(
            server_y_pem, require_client_cert=False, ca_pem=None
        )
        try:
            ctx_sys = ssl.create_default_context()
            reply = await _client_hello(ctx_sys, port2)
            assert reply == "ok"
        finally:
            server2.close()

        # ②信任库只含 CA-X，服务器由 CA-Y 签（CA-Y 已在系统信任）：仍失败
        server3, port3, _seen3 = await _serve_tls(
            server_y_pem, require_client_cert=False, ca_pem=None
        )
        try:
            ctx_x = build_ssl_context(
                "t60b", _material(trust_store_location=str(ca_x_pem), trust_store_type="PEM")
            )
            try:
                await _client_hello(ctx_x, port3)
                raise AssertionError("②CA-Y 签的服务器在只含 CA-X 的信任库下握手成功")
            except ssl.SSLError:
                pass
        finally:
            server3.close()

    asyncio.run(run())
