# coding: utf-8

"""端口层安全类型（Feat-Func-043b 第 1 段）：掩码、构造期形状校验、安全准备失败异常的语义。

## 它防的是什么

- 凭据经 ``repr``/``str``/``format``/日志插值四条路径泄出（详设 C10：材料对象的字符串
  表示恒为掩码）——T21 的端口层一半。
- 认证材料的键值非字符串要到线上才现形（httpx 对含换行的值抛协议错误并重连、把值
  写进第三方日志）——构造期 ``TypeError`` 把它变成当场可见的失败。
- 扩展事后改动它自己返回的映射，线上头跟着变——构造期复制断掉这条路。
- 安全准备失败靠文案机器分支——``OutboundSecurityError`` 的 ``str()`` 就是固定文案，
  机器分支走 ``kind``/``code`` 属性。
- TLS 失败注记改写异常本体（类型、cause、context）——注记只加一个属性。

## 期望值来源

详设 ``Feat-Func-043b`` §2.3.1（端口层 API 声明）、§2.3.2（数据类型约束）、§8（kind/code
与 str 语义）、§12.2 T21；掩码形态 ``AuthMaterial(***)`` 逐字取自详设。
"""

from __future__ import annotations

import asyncio
import logging
from typing import Any, Awaitable, Optional

import pytest

from agent_runtime.ports.external_auth import (
    AuthMaterial,
    ExternalAuthenticator,
    ExternalTargetRef,
)
from agent_runtime.ports.outbound_security import (
    CredentialDecryptor,
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
    note_tls_failure,
    outbound_security_reason_text,
    safe_message,
    tls_failure_note,
)
from agent_runtime.ports.secret import SecretValue

_SENTINEL = "SENTINEL-TLS-7f3a9c"


# ── AuthMaterial：掩码与构造期校验 ─────────────────────────────


def test_auth_material_masks_every_string_path(caplog: pytest.LogCaptureFixture) -> None:
    """T21（端口半）：哨兵值在 repr/str/format/日志插值四条路径 0 次出现。

    怎样才会失败：任一字符串化路径带出哨兵，本条转红。
    """
    material = AuthMaterial(headers={"authorization": f"Bearer {_SENTINEL}"})
    logger = logging.getLogger("security-port.test")
    logger.warning("material=%s", material)
    handler_emitted = [
        record.getMessage() for record in caplog.records if record.name == "security-port.test"
    ]
    observed = (
        repr(material),
        str(material),
        format(material),
        f"{material}",
        "%s" % material,
        "{}".format(material),
        handler_emitted[0],
    )
    for text in observed:
        assert _SENTINEL not in text, f"字符串化路径泄出哨兵：{text!r}"
    assert repr(material) == "AuthMaterial(***)"
    assert str(material) == "AuthMaterial(***)"


def test_auth_material_repr_is_fixed_mask_even_with_query_and_extensions() -> None:
    """T21：query_params 与 extensions 里的值同样不输出。"""
    material = AuthMaterial(
        query_params={"token": _SENTINEL},
        extensions={"client": _SENTINEL},
    )
    for text in (repr(material), str(material)):
        assert _SENTINEL not in text
    assert repr(material) == "AuthMaterial(***)"


@pytest.mark.parametrize(
    ("headers", "query_params", "why"),
    [
        ({1: "v"}, {}, "非字符串键"),
        ({"k": 1}, {}, "非字符串值"),
        ([("k", "v")], {}, "非映射容器"),
        ({}, {"k": True}, "查询参数非字符串值"),
        ({"k": "v"}, [1], "查询参数非映射容器"),
    ],
    ids=["int-key", "int-value", "list-headers", "bool-query-value", "int-list-query"],
)
def test_auth_material_constructor_rejects_non_string_shapes(
    headers: Any, query_params: Any, why: str
) -> None:
    """E12 构造期一半：键值非字符串、容器非映射，构造即 TypeError。"""
    with pytest.raises(TypeError, match="AuthMaterial"):
        AuthMaterial(headers=headers, query_params=query_params)
    del why


def test_auth_material_copies_mappings_on_construction() -> None:
    """构造时各映射复制成只读快照：扩展事后改原映射，材料不变；反过来也改不动。

    2026-10-22 独立评审：材料会被缓存并在多次请求间复用，可变映射能让缓存材料在
    校验之后被改（实测换掉 Host／Authorization 后请求照发）。照上游 Java
    ``AuthMaterial`` 构造器的 ``Map.copyOf``，三个映射都成为只读快照。
    """
    source = {"authorization": "Bearer first"}
    material = AuthMaterial(headers=source)
    source["authorization"] = "Bearer changed"
    assert material.headers["authorization"] == "Bearer first"
    for name in ("headers", "query_params", "extensions"):
        mapping = getattr(material, name)
        with pytest.raises(TypeError):
            mapping["x"] = "y"
    assert source["authorization"] == "Bearer changed"

    # 扩展返回的原映射被复制：改扩展手里的那份不影响材料
    ext_source = {"client": "first"}
    with_ext = AuthMaterial(extensions=ext_source)
    ext_source["client"] = "changed"
    assert with_ext.extensions["client"] == "first"


def test_auth_material_accepts_none_extensions_as_empty() -> None:
    """``extensions=None`` 归一成空映射，不拒收。

    2026-10-22 第 2 轮增量评审：返回 ``AuthMaterial(headers=…, extensions=None)`` 的
    认证扩展此前的请求照发，对 `extensions` 加类型校验后整次委派归成「远端不可用」。
    照上游把 null 映射归一为空（`headers`/`query_params` 本来就没有 None 的说法）。
    """
    # 运行期这里就是 None：契约面是映射，None 由构造器归一成空映射（下面钉住）
    none_extensions: Any = None
    material = AuthMaterial(headers={"Authorization": "Bearer x"}, extensions=none_extensions)
    assert dict(material.extensions) == {}
    assert material.headers["Authorization"] == "Bearer x"
    not_a_mapping: Any = ["not", "a", "mapping"]
    with pytest.raises(TypeError):
        AuthMaterial(extensions=not_a_mapping)


def test_auth_material_is_empty_counts_only_headers_and_query_params() -> None:
    """is_empty 只看 headers 与 query_params；extensions 不计。"""
    assert AuthMaterial().is_empty()
    assert AuthMaterial(headers={"authorization": "x"}).is_empty() is False
    assert AuthMaterial(query_params={"token": "x"}).is_empty() is False
    assert AuthMaterial(extensions={"client": "x"}).is_empty() is True
    assert AuthMaterial(extensions={"client": "x"}, headers={}).is_empty() is True


def test_auth_material_none_is_an_empty_anonymous_material() -> None:
    """none()：匿名材料，空头空查询，字符串表示同样掩码。"""
    material = AuthMaterial.none()
    assert material.is_empty()
    assert material.headers == {}
    assert material.query_params == {}
    assert _SENTINEL not in repr(material)


def test_auth_material_is_frozen() -> None:
    material = AuthMaterial()
    with pytest.raises(AttributeError):
        material.headers = {}  # type: ignore[misc]


def test_auth_material_is_explicitly_unhashable() -> None:
    """显式不可哈希（M1 审查第 2 条）：误用作键当场失败，不拼靠映射顺序的哈希。"""
    with pytest.raises(TypeError):
        hash(AuthMaterial())
    with pytest.raises(TypeError):
        {AuthMaterial(): "x"}


def test_authenticator_and_decryptor_protocols_carry_their_method() -> None:
    """M1 审查第 1 条：协议形状用例要对协议自身断言，不只是调桩。

    把 ``ExternalAuthenticator.authenticate`` 改成错名，本条转红。
    """
    assert "authenticate" in vars(ExternalAuthenticator)
    assert "decrypt" in vars(CredentialDecryptor)


# ── ExternalTargetRef ─────────────────────────────────────────


def test_external_target_ref_carries_the_four_fields_verbatim() -> None:
    ref = ExternalTargetRef(
        adapter_type="A2A",
        target_id="balance",
        url="https://balance.internal:8443/rpc",
        credential_scene="remote_auth_token",
    )
    assert (ref.adapter_type, ref.target_id, ref.url, ref.credential_scene) == (
        "A2A",
        "balance",
        "https://balance.internal:8443/rpc",
        "remote_auth_token",
    )


@pytest.mark.parametrize(
    "kwargs",
    [
        {"adapter_type": "", "target_id": "a", "url": "u", "credential_scene": "s"},
        {"adapter_type": "A2A", "target_id": "  ", "url": "u", "credential_scene": "s"},
        {"adapter_type": "A2A", "target_id": "a", "url": "", "credential_scene": "s"},
        {"adapter_type": "A2A", "target_id": "a", "url": "u", "credential_scene": ""},
    ],
    ids=["empty-adapter", "blank-target", "empty-url", "empty-scene"],
)
def test_external_target_ref_rejects_empty_fields(kwargs: dict) -> None:
    """§2.3.2：字段均非空——空值构造即失败，不留到扩展调用时。"""
    with pytest.raises(ValueError):
        ExternalTargetRef(**kwargs)


# ── OutboundSecurityError ─────────────────────────────────────


def test_outbound_security_error_str_is_exactly_the_message() -> None:
    """str() 即固定文案（message），不含 kind 与 code；二者是属性。"""
    error = OutboundSecurityError(
        kind="auth_failed",
        code="auth_failed/extension_error",
        target_id="balance",
        message="出站安全准备失败：认证扩展失败，目标 balance",
    )
    assert str(error) == "出站安全准备失败：认证扩展失败，目标 balance"
    assert "auth_failed" not in str(error)
    assert "extension_error" not in str(error)
    assert error.kind == "auth_failed"
    assert error.code == "auth_failed/extension_error"
    assert error.target_id == "balance"
    assert isinstance(error, Exception)


def test_outbound_security_error_message_may_carry_target_and_location() -> None:
    """启动期错误（不对外）的文案可含目标标识与库位置，同样只含 message。"""
    error = OutboundSecurityError(
        kind="tls_material",
        code="store_missing",
        target_id="wealth",
        message="目标 wealth 的信任库文件不存在：/etc/runtime/tls/wealth-ca.pem",
    )
    assert str(error).endswith("/etc/runtime/tls/wealth-ca.pem")
    assert "tls_material" not in str(error)
    assert "store_missing" not in str(error)


def test_outbound_security_error_str_first_use_family_fixed_sentence_and_cause_tail() -> None:
    """首用家族（M4b2）：str 是固定句式「出站安全准备失败：<原因>，目标 <id>」，

    有原异常时句尾追加原异常原文；原文空白取类名（safe_message）。
    """
    error = OutboundSecurityError(
        kind="auth_failed",
        code="auth_failed/extension_error",
        target_id="t43",
        message="任意构造文案（首用家族不读它）",
    )
    assert str(error) == "出站安全准备失败：认证扩展失败，目标 t43"
    error.__cause__ = RuntimeError("boom from extension")
    assert str(error) == "出站安全准备失败：认证扩展失败，目标 t43：boom from extension"
    blank = OutboundSecurityError(
        kind="client_build",
        code="client_build/create_failed",
        target_id="t44",
        message="任意构造文案（首用家族不读它）",
    )
    blank.__cause__ = ValueError("   ")  # 空白原文 → 取类名
    assert str(blank).endswith("：ValueError")


def test_outbound_security_error_str_startup_family_no_cause_tail() -> None:
    """启动期家族（M4b2）：str 返回构造参数 message 原样，有 cause 也不追加尾句。"""
    error = OutboundSecurityError(
        kind="tls_material",
        code="tls_material/password_invalid",
        target_id="t43",
        message="目标 t43：口令错误或库内容损坏",
    )
    error.__cause__ = ValueError("Invalid password or PKCS12 data")
    assert str(error) == "目标 t43：口令错误或库内容损坏"


def test_outbound_security_reason_text_only_first_use_family() -> None:
    """归类匹配文本（M4b2）：首用家族返回固定原因句；启动期家族与非 OSE 返回 None

    （归类走现行路径）；目标标识与原文都不进匹配。
    """
    first = OutboundSecurityError(
        kind="auth_failed",
        code="auth_failed/extension_error",
        target_id="protocol-agent",
        message="认证扩展抛出异常",
    )
    first.__cause__ = RuntimeError("429 rate limit from protocol-agent backend")
    assert outbound_security_reason_text(first) == "出站安全准备失败：认证扩展失败"
    startup = OutboundSecurityError(
        kind="tls_material",
        code="tls_material/password_invalid",
        target_id="t43",
        message="目标 t43：口令错误或库内容损坏",
    )
    assert outbound_security_reason_text(startup) is None
    assert outbound_security_reason_text(ValueError("429 rate limit protocol")) is None


def test_safe_message_reads_urllib_http_error_reason() -> None:
    """标准库 ``urllib.error.HTTPError`` 的原文要读得到：429 才能归成限流。

    2026-10-22 独立评审：它的 args 是 ``(url, code, msg, hdrs, fp)``，args[0] 是 URL。
    只读 args[0] 时原文成了一条地址，「429」随之丢失，远端以限流拒收被错归成
    「不可用」（认证扩展走 urllib 发型请求时就会碰到）。判据同时钉住分类结果，
    不只看文案。
    """
    from http.client import HTTPMessage
    from urllib.error import HTTPError

    from agent_runtime.adapters.outbound.remote.resilient_stream import is_rate_limited

    err = HTTPError("https://svc/429-path", 429, "Too Many Requests", HTTPMessage(), None)
    assert "429" in safe_message(err)
    assert is_rate_limited(_wrapped(err)) is True

    refused = HTTPError("https://svc/", 403, "Forbidden", HTTPMessage(), None)
    assert "403" in safe_message(refused)
    assert is_rate_limited(_wrapped(refused)) is False


def _wrapped(original: BaseException) -> BaseException:
    """照真实路径包一层：认证扩展透传的原异常挂在 ``OutboundSecurityError.__cause__`` 上。

    分类与外发文案都取这个原异常的原文（`_ose_match_text`），故包装类型不能用普通异常：
    非 OSE 路径只读包装自己的消息，看不到原异常。
    """
    outer = OutboundSecurityError(
        "auth_failed", "auth_failed/provider_error", "t43", "取认证材料失败"
    )
    outer.__cause__ = original
    return outer


def test_safe_message_blank_cause_yields_class_name() -> None:
    """safe_message（照上游）：消息空白取类的简单名，非空白原文不去首尾空白。"""
    assert safe_message(ValueError()) == "ValueError"
    assert safe_message(RuntimeError("   ")) == "RuntimeError"
    assert safe_message(KeyError("  boom  ")) == "  boom  "


# ── TLS 失败注记 ──────────────────────────────────────────────


def test_tls_failure_note_absent_reads_none() -> None:
    exc = ValueError("x")
    assert tls_failure_note(exc) is None


def test_tls_failure_note_records_recognized_and_unrecognized() -> None:
    recognized = ValueError("x")
    note_tls_failure(recognized, recognized=True)
    assert tls_failure_note(recognized) is True
    unrecognized = ValueError("y")
    note_tls_failure(unrecognized, recognized=False)
    assert tls_failure_note(unrecognized) is False
    note_tls_failure(recognized, recognized=False)
    assert tls_failure_note(recognized) is False
    assert tls_failure_note(ValueError("z")) is None


def test_tls_failure_note_leaves_type_cause_and_context_untouched() -> None:
    """注记只加属性：类型、__cause__、__context__ 原样（T63 的重发判定输入）。"""
    cause = OSError("root")
    hidden = ValueError("hidden")
    captured: OSError
    try:
        raise OSError("mid") from cause
    except OSError as outer:
        # except-as 在块尾删名字：在块内交出引用
        outer.__context__ = hidden
        captured = outer
    note_tls_failure(captured, recognized=True)
    assert isinstance(captured, OSError)
    assert captured.__cause__ is cause
    assert captured.__context__ is hidden


# ── TLS 配置类型 ──────────────────────────────────────────────


def test_tls_settings_defaults_match_the_design() -> None:
    """TlsSettings() 全默认：enabled 假、ref inline、库字段空、类型空、协议空、校验开。"""
    settings = TlsSettings()
    assert settings.enabled is False
    assert settings.ref == "inline"
    assert settings.key_store == ""
    assert settings.key_store_password == SecretValue.of("")
    assert not settings.key_store_password
    assert settings.key_store_type == ""
    assert settings.trust_store == ""
    assert settings.trust_store_password == SecretValue.of("")
    assert settings.trust_store_type == ""
    assert settings.enabled_protocols == ()
    assert settings.verify_hostname is True


def test_global_tls_settings_defaults_match_the_design() -> None:
    """GlobalTlsSettings() 全默认：库类型 PKCS12、协议 TLS 1.2 与 1.3。"""
    settings = GlobalTlsSettings()
    assert settings.enabled is False
    assert settings.key_store_type == "PKCS12"
    assert settings.trust_store_type == "PKCS12"
    assert settings.enabled_protocols == ("TLSv1.2", "TLSv1.3")
    assert settings.key_store == ""
    assert settings.trust_store == ""
    assert not settings.key_store_password
    assert not settings.trust_store_password


@pytest.mark.parametrize("cls", [TlsSettings, GlobalTlsSettings])
def test_tls_settings_are_frozen(cls: Any) -> None:
    instance = cls()
    with pytest.raises(AttributeError):
        instance.enabled = True  # type: ignore[misc]


def test_tls_settings_passwords_are_secret_values_not_strings() -> None:
    settings = TlsSettings(key_store_password=SecretValue.of(_SENTINEL))
    assert isinstance(settings.key_store_password, SecretValue)
    assert _SENTINEL not in repr(settings)
    assert settings.key_store_password.reveal() == _SENTINEL


# ── 协议形状 ──────────────────────────────────────────────────


class _SyncAuthenticator:
    @staticmethod
    def authenticate(target: ExternalTargetRef) -> Optional[AuthMaterial]:
        return AuthMaterial(headers={"authorization": f"Bearer {target.target_id}"})


class _AsyncAuthenticator:
    async def authenticate(self, target: ExternalTargetRef) -> Optional[AuthMaterial]:
        return AuthMaterial(headers={"authorization": f"Bearer {target.target_id}"})


def test_authenticator_protocol_accepts_sync_and_async_shapes() -> None:
    """同步函数或协程函数都满足协议：返回可等待对象时本篇会等待（形状检查）。

    结构协议不做运行时 issubclass（详设未声明 runtime_checkable）；这里验证两种
    实现都能被本篇的消费方式调用。
    """

    ref = ExternalTargetRef("A2A", "t", "https://t", "remote_auth_token")
    sync = _SyncAuthenticator()
    result = sync.authenticate(ref)
    assert isinstance(result, AuthMaterial)
    async_auth = _AsyncAuthenticator()
    returned = async_auth.authenticate(ref)
    assert isinstance(returned, Awaitable)
    awaited = asyncio.run(returned)
    assert awaited is not None and not awaited.is_empty()


class _DecryptorStub:
    """CredentialDecryptor 形状：decrypt(ciphertext, *, scene) -> str。"""

    def __init__(self) -> None:
        self.scenes: list[str] = []

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        self.scenes.append(scene)
        return f"plain({ciphertext})"


def test_credential_decryptor_protocol_shape_is_call_with_scene_keyword() -> None:
    """与既有的凭据解密契约同形（loader 的 PassthroughDecryptor.decrypt 签名）。"""
    stub = _DecryptorStub()
    assert stub.decrypt("enc", scene="tls_truststore_password") == "plain(enc)"
    assert stub.decrypt("enc") == "plain(enc)"
    assert stub.scenes == ["tls_truststore_password", ""]
