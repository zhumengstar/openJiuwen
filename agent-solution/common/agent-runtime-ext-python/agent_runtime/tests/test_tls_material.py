# coding: utf-8
"""目标 TLS 配置解析与同步装配校验（Feat-Func-043b §4.2/§4.3.1⑤/§6.3②）。

覆盖 T22–T31（材料合并与校验 E01–E05）与装配期 E17/E22/E23：
- ``resolve_tls_material``：纯函数，不读文件；``tls`` 为空或 ``enabled=False``
  整段不检查（返回 None）；``ref=global`` 才读全局，六库字段与协议「内联非空
  否则全局」，``ref=inline`` 完全不读全局；``verify_hostname`` 恒取内联值。
- ``validate_endpoints``：同步装配阶段的配置检查（端点元素读 agent_id/url/tls
  三个属性，配置层与适配层端点都满足）：E22（端点启用目标 TLS 而装配未传
  security）、E01–E05（经 resolve 的纯函数检查）、E23（被接管端点与其他端点
  发现基址重复）。
- 装配函数（``build_remote_coordinator`` / ``build_remote_batch_runner_with_init``）
  顶部把本体异常翻译成装配层 ``ConfigError``（E17 消息带
  ``a2a.remote-invocation.session-headers`` 属性路径；因果不断：raise ... from）。
"""

# pylint: disable=protected-access
from __future__ import annotations

import asyncio
from types import SimpleNamespace
from typing import Any

import pytest

from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig, RemoteEndpoint
from agent_runtime.adapters.outbound.remote.session_headers import (
    SessionHeaderModeConfigError,
    register_session_header_mode,
)
from agent_runtime.adapters.outbound.security.tls_material import (
    TlsConfigError,
    TlsMaterial,
    resolve_tls_material,
    validate_endpoints,
)
from agent_runtime.bootstrap.config.runtime_config import RemoteEndpointConfig, TlsSettings
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.remote_wiring import (
    build_remote_batch_runner_with_init,
    build_remote_coordinator,
)
from agent_runtime.ports.outbound_security import GlobalTlsSettings
from agent_runtime.ports.secret import SecretValue


def _tls(**kw: Any) -> TlsSettings:
    base: dict[str, Any] = dict(enabled=True, ref="inline", key_store="/ks.p12")
    base.update(kw)
    return TlsSettings(**base)


class _SecurityStub:
    """validate_endpoints 对 security 只读 involves 与 global_tls（鸭子）。"""

    def __init__(self, global_tls: GlobalTlsSettings | None = None, *, all_involved: bool = False) -> None:
        self.global_tls = global_tls or GlobalTlsSettings()
        self._all_involved = all_involved

    def involves(self, tls) -> bool:  # noqa: ANN001
        if self._all_involved:
            return True
        return bool(tls is not None and getattr(tls, "enabled", False))


# ── resolve_tls_material：整段不检查（步 1） ───────────────────────────


def test_resolve_none_or_disabled_returns_none_without_checks() -> None:
    assert resolve_tls_material("t", None, GlobalTlsSettings()) is None
    # enabled=False 时其中的非法值不报错（整段不检查）
    disabled = TlsSettings(enabled=False, ref="local")
    assert resolve_tls_material("t", disabled, GlobalTlsSettings()) is None
    global_disabled = GlobalTlsSettings(enabled=False)
    assert resolve_tls_material("t", _tls(), global_disabled) is not None


# ── E01：ref 非法（步 2，先于步 3） ──────────────────────────────────


def test_resolve_ref_invalid_is_e01_before_e02() -> None:
    with pytest.raises(TlsConfigError) as exc:
        resolve_tls_material("ep-a", _tls(ref="local"), GlobalTlsSettings(enabled=False))
    assert "tls_config/ref_invalid" in str(exc.value)
    assert "ep-a" in str(exc.value)


@pytest.mark.parametrize("ref", ["global", "GLOBAL", "  Global  ", "inline", "INLINE"])
def test_resolve_ref_normalized_strip_and_lower(ref: str) -> None:
    material = resolve_tls_material("t", _tls(ref=ref), GlobalTlsSettings(enabled=True))
    assert isinstance(material, TlsMaterial)


# ── E02：ref=global 而全局未启用（步 3 前半） ─────────────────────────


def test_resolve_ref_global_but_global_disabled_is_e02() -> None:
    with pytest.raises(TlsConfigError) as exc:
        resolve_tls_material("t", _tls(ref="global"), GlobalTlsSettings(enabled=False))
    msg = str(exc.value)
    assert "tls_config/global_disabled" in msg
    assert "tls.ref=global 要求 security.tls.enabled=true" in msg


# ── ref=global 合并（步 3 后半：内联非空白否则全局） ──────────────────


def test_resolve_global_merge_prefers_non_blank_inline() -> None:
    glob = GlobalTlsSettings(
        enabled=True,
        key_store="/g/ks.p12",
        key_store_password=SecretValue.of("gpw"),
        key_store_type="PEM",
        trust_store="/g/ts.pem",
        trust_store_password=SecretValue.of("tpw"),
        trust_store_type="PEM",
        enabled_protocols=("TLSv1.3",),
    )
    inline = _tls(
        ref="global",
        key_store="/i/ks.p12",
        key_store_password=SecretValue.of("ipw"),
        key_store_type=" ",  # 仅空白视同空 → 取全局
        trust_store="   ",  # 仅空白视同空 → 取全局
        trust_store_password=SecretValue.of("  "),  # 仅空白视同空 → 取全局
    )
    material = resolve_tls_material("t", inline, glob)
    assert material is not None
    assert material.key_store_location == "/i/ks.p12"
    assert material.key_store_password.reveal() == "ipw"
    assert material.key_store_type == "PEM"
    assert material.trust_store_location == "/g/ts.pem"
    assert material.trust_store_password.reveal() == "tpw"
    assert material.trust_store_type == "PEM"
    assert material.enabled_protocols == ("TLSv1.3",)


def test_resolve_global_merge_protocols_inline_else_global_else_default() -> None:
    inline_empty = _tls(ref="global", key_store="", trust_store="/g/ts.pem")
    glob_default = GlobalTlsSettings(enabled=True, trust_store="/g/ts.pem")
    material = resolve_tls_material("t", inline_empty, glob_default)
    assert material is not None
    assert material.enabled_protocols == ("TLSv1.2", "TLSv1.3")  # 全局缺省值
    glob_empty = GlobalTlsSettings(enabled=True, trust_store="/g/ts.pem", enabled_protocols=())
    material2 = resolve_tls_material("t", inline_empty, glob_empty)
    assert material2 is not None
    assert material2.enabled_protocols == ("TLSv1.2", "TLSv1.3")  # 两级皆空 → 缺省


def test_resolve_verify_hostname_always_inline() -> None:
    glob = GlobalTlsSettings(enabled=True, trust_store="/g/ts.pem")
    material = resolve_tls_material("t", _tls(ref="global", verify_hostname=False), glob)
    assert material is not None
    assert material.verify_hostname is False


# ── ref=inline 完全不读全局 ──────────────────────────────────────────


def test_resolve_inline_never_reads_global() -> None:
    glob = GlobalTlsSettings(
        enabled=True,
        key_store="/g/ks.p12",
        trust_store="/g/ts.pem",
    )
    # 内联无库 → E03（全局的库不算数）
    with pytest.raises(TlsConfigError) as exc:
        resolve_tls_material("t", _tls(key_store=""), glob)
    assert "tls_config/no_store" in str(exc.value)
    # 全局未启用不碍事（E02 只对 ref=global）
    material = resolve_tls_material(
        "t", _tls(key_store="/i/ks.p12"), GlobalTlsSettings(enabled=False, trust_store="/g/ts.pem"),
    )
    assert isinstance(material, TlsMaterial)
    # 内联仅空白库视同未配、全局不读 → E03
    with pytest.raises(TlsConfigError) as exc2:
        resolve_tls_material(
            "t", _tls(key_store="  "), GlobalTlsSettings(enabled=False, trust_store="/g/ts.pem"),
        )
    assert "tls_config/no_store" in str(exc2.value)


# ── E04：协议名（步 4） ──────────────────────────────────────────────


@pytest.mark.parametrize("protocols", [("TLSv1.1",), ("tls1.2",), ("TLSv1.2", "TLSv1.4")])
def test_resolve_protocol_invalid_is_e04(protocols: tuple[str, ...]) -> None:
    with pytest.raises(TlsConfigError) as exc:
        resolve_tls_material("t", _tls(enabled_protocols=protocols), GlobalTlsSettings())
    assert "tls_config/protocol_invalid" in str(exc.value)


def test_resolve_protocol_order_insensitive() -> None:
    material = resolve_tls_material(
        "t", _tls(enabled_protocols=("TLSv1.3", "TLSv1.2")), GlobalTlsSettings(),
    )
    assert material is not None
    assert set(material.enabled_protocols) == {"TLSv1.2", "TLSv1.3"}


# ── E05：库类型（步 5） ──────────────────────────────────────────────


def test_resolve_store_type_case_insensitive_normalized_upper() -> None:
    material = resolve_tls_material(
        "t", _tls(key_store_type="pEm", trust_store_type="PkCs12"), GlobalTlsSettings(),
    )
    assert material is not None
    assert material.key_store_type == "PEM"
    assert material.trust_store_type == "PKCS12"


def test_resolve_store_type_blank_defaults_to_pkcs12() -> None:
    material = resolve_tls_material("t", _tls(), GlobalTlsSettings())
    assert material is not None
    assert material.key_store_type == "PKCS12"
    assert material.trust_store_type == "PKCS12"


@pytest.mark.parametrize("value", ["JKS", "jks", "BKS"])
def test_resolve_store_type_unsupported_is_e05(value: str) -> None:
    with pytest.raises(TlsConfigError) as exc:
        resolve_tls_material("t", _tls(trust_store="/ts.pem", trust_store_type=value), GlobalTlsSettings())
    msg = str(exc.value)
    assert "tls_config/store_type_unsupported" in msg
    assert f"库类型 {value} 不支持，可用 PKCS12 或 PEM" in msg


# ── E03：合并后无库（步 6） ──────────────────────────────────────────


def test_resolve_no_store_is_e03() -> None:
    with pytest.raises(TlsConfigError) as exc:
        resolve_tls_material("t", _tls(key_store="   "), GlobalTlsSettings())
    msg = str(exc.value)
    assert "tls_config/no_store" in msg
    assert "tls.enabled=true 要求至少配置 key-store 或 trust-store" in msg


def test_resolve_either_store_satisfies_e03() -> None:
    material = resolve_tls_material("t", _tls(), GlobalTlsSettings())
    assert material is not None  # 只有 key_store（缺省 /ks.p12）
    material2 = resolve_tls_material(
        "t", _tls(key_store="", trust_store="/ts.pem", trust_store_type="PEM"), GlobalTlsSettings(),
    )
    assert material2 is not None  # 只有 trust_store


# ── TlsMaterial 字段可空性（详设 §2.3.1 字段可空性行） ────────────────


def test_resolve_material_unconfigured_store_is_empty_fields() -> None:
    material = resolve_tls_material("t", _tls(), GlobalTlsSettings())
    assert material is not None
    assert material.trust_store_location == ""
    assert material.trust_store_password.reveal() == ""
    assert material.trust_store_type == "PKCS12"  # 空按 PKCS12 规范化
    assert material.enabled_protocols  # 恒非空


# ── validate_endpoints：E22 ──────────────────────────────────────────


def test_validate_e22_security_missing() -> None:
    ep = RemoteEndpointConfig(agent_id="ep-a", url="https://a.example", tls=_tls())
    with pytest.raises(TlsConfigError) as exc:
        validate_endpoints(None, [ep])
    msg = str(exc.value)
    assert "tls_config/security_missing" in msg
    assert "ep-a" in msg


def test_validate_no_tls_endpoints_and_no_security_passes() -> None:
    ep1 = RemoteEndpointConfig(agent_id="a", url="https://a.example")
    ep2 = RemoteEndpointConfig(agent_id="b", url="https://b.example", tls=TlsSettings(enabled=False))
    validate_endpoints(None, [ep1, ep2])  # 不抛


# ── validate_endpoints：E01–E05 经 resolve 透传 ───────────────────────


def test_validate_passes_resolve_errors_with_target() -> None:
    ep = RemoteEndpointConfig(agent_id="ep-b", url="https://b.example", tls=_tls(ref="local"))
    with pytest.raises(TlsConfigError) as exc:
        validate_endpoints(_SecurityStub(), [ep])
    assert "ep-b" in str(exc.value)
    assert "tls_config/ref_invalid" in str(exc.value)


def test_validate_stub_security_involves_all_resolves_none_tls() -> None:
    # 注入认证扩展式的 involves（全部接管）：tls 为 None 的端点 resolve 返回 None，不报错
    eps = [
        RemoteEndpointConfig(agent_id="a", url="https://a.example"),
        RemoteEndpointConfig(agent_id="b", url="https://b.example", tls=_tls()),
    ]
    validate_endpoints(_SecurityStub(all_involved=True), eps)  # 不抛


# ── validate_endpoints：E23 发现基址重复 ─────────────────────────────


def test_validate_e23_involved_duplicate_url() -> None:
    involved = RemoteEndpointConfig(agent_id="ep-x", url="https://same.example", tls=_tls())
    other = RemoteEndpointConfig(agent_id="ep-y", url="https://same.example")
    with pytest.raises(TlsConfigError) as exc:
        validate_endpoints(_SecurityStub(), [involved, other])
    msg = str(exc.value)
    assert "tls_config/duplicate_url" in msg
    assert "ep-x" in msg


def test_validate_e23_two_uninvolved_duplications_pass() -> None:
    # 两端点都没被接管：现行的键覆盖行为不变（本特性不扩到那里）
    e1 = RemoteEndpointConfig(agent_id="a", url="https://same.example")
    e2 = RemoteEndpointConfig(agent_id="b", url="https://same.example")
    validate_endpoints(None, [e1, e2])  # 不抛


def test_validate_accepts_adapter_layer_endpoints() -> None:
    # 适配层端点（agent_id/url/tls 同形）——装配函数直接传 config.endpoints
    ep = RemoteEndpoint(agent_id="a", url="https://a.example", tls=_tls())
    validate_endpoints(_SecurityStub(), [ep])  # 不抛


# ── 缺省值钉住（复审必修 1） ──────────────────────────────────────────


def test_bare_tls_settings_defaults_resolve_without_e01() -> None:
    """``ref`` 缺省必须在允许集——否则所有只写 ``enabled: true`` 的端点全数 E01。"""
    bare = TlsSettings()
    assert bare.ref in ("inline", "global")
    material = resolve_tls_material(
        "t", TlsSettings(enabled=True, key_store="/ks.p12"), GlobalTlsSettings(),
    )
    assert isinstance(material, TlsMaterial)
    # 配置层 TlsSettings 与端口层类是同一个类（两个同名类并存是隐患）
    from agent_runtime.ports.outbound_security import (
        TlsSettings as PortsTlsSettings,  # noqa: PLC0415
    )

    assert TlsSettings is PortsTlsSettings


# ── E05 先于 E03（复审必修 2：§4.2.1 步 5「两个库的类型」不以位置在场为条件） ──


def test_e05_precedes_e03_when_location_empty_type_invalid() -> None:
    # key_store 位置为空、该侧类型写非法值 → E05（不是 E03）：
    # 步 5 对两个库的类型无条件执行，步 6 才查合并后无库。
    try:
        resolve_tls_material(
            "t",
            _tls(key_store="", key_store_type="JKS", trust_store="/ts.pem", trust_store_type="PEM"),
            GlobalTlsSettings(),
        )
        raise AssertionError("空位置＋非法类型未报 E05")
    except TlsConfigError as exc:
        assert "tls_config/store_type_unsupported" in str(exc)


# ── validate_endpoints：E23 同对象两次（复审裁量另项） ─────────────────


def test_validate_e23_same_object_twice() -> None:
    ep = RemoteEndpointConfig(agent_id="ep-z", url="https://z.example", tls=_tls())
    with pytest.raises(TlsConfigError) as exc:
        validate_endpoints(_SecurityStub(), [ep, ep])
    assert "tls_config/duplicate_url" in str(exc.value)


# ── 装配函数顶部：本体异常翻译成 ConfigError（§6.3②，不受 init_fail_fast 影响） ──


def _coordinator_config() -> RemoteAgentConfig:
    return RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="a", url="https://a.example"),))


def _ri_stub(session_headers: str, endpoints: tuple = ()) -> SimpleNamespace:
    return SimpleNamespace(discovery="static", session_headers=session_headers, endpoints=endpoints)


def test_coordinator_e17_invalid_mode_becomes_config_error_with_path() -> None:
    with pytest.raises(ConfigError) as exc:
        asyncio.run(
            build_remote_coordinator(
                _coordinator_config(),
                httpx_client=object(),
                remote_invocation=_ri_stub("bogus"),
            )
        )
    msg = str(exc.value)
    assert "a2a.remote-invocation.session-headers" in msg
    assert "bogus" in msg
    assert isinstance(exc.value.__cause__, SessionHeaderModeConfigError)  # 因果不断


def test_coordinator_e17_legacy_mode_registered_passes_unregistered_fails(
    monkeypatch,  # noqa: ANN001
) -> None:
    # 复审点名：正负两例钉住「登记先于校验」（未登记 → E17；登记 → 通过）
    import a2a.client as _a2a  # noqa: PLC0415

    from agent_runtime.adapters.outbound.remote import session_headers as _sh
    from agent_runtime.bootstrap import remote_wiring as _rw

    name = "feat043-registered-mode"
    # 该模式尚未登记：按公开口径，过滤器认不出它就是未知模式
    with pytest.raises(_sh.SessionHeaderModeConfigError):
        _sh.filter_session_headers({}, name)
    with pytest.raises(ConfigError):
        asyncio.run(
            build_remote_coordinator(
                _coordinator_config(),
                httpx_client=object(),
                remote_invocation=_ri_stub(name),
            )
        )
    register_session_header_mode(name, lambda headers: dict(headers))
    try:
        # 登记后模式合法：校验通过，继续走现行装配——拉卡与建客户端用假件替身
        # （与 test_agent_event_wiring 同一模式），空 httpx_client 不再被触达。

        class _FakeResolver:
            def __init__(self, *_a, **_k) -> None:
                ...

            @staticmethod
            async def fetch(base_url: str):  # noqa: ANN001
                return {"skills": []}

        class _FakeClientFactory:
            def __init__(self, *_a, **_k) -> None:
                ...

            @staticmethod
            def register(_label, _generator) -> None:  # noqa: ANN001
                ...

            @staticmethod
            async def create_from_url(url: str):  # noqa: ANN001
                return object()

        monkeypatch.setattr(_rw, "RemoteCardResolver", _FakeResolver)
        monkeypatch.setattr(_a2a, "ClientFactory", _FakeClientFactory)
        asyncio.run(
            build_remote_coordinator(
                _coordinator_config(),
                httpx_client=object(),
                remote_invocation=_ri_stub(name),
            )
        )
    except ConfigError as exc:
        assert "session-headers" not in str(exc)
    finally:
        _sh._REGISTERED_MODES.pop(name, None)


def test_coordinator_e22_becomes_config_error() -> None:
    cfg = RemoteAgentConfig(
        endpoints=(RemoteEndpoint(agent_id="ep-c", url="https://c.example", tls=_tls()),),
    )
    with pytest.raises(ConfigError) as exc:
        asyncio.run(
            build_remote_coordinator(cfg, httpx_client=object(), remote_invocation=_ri_stub("sensitive-excluded")),
        )
    msg = str(exc.value)
    assert "tls_config/security_missing" in msg
    assert "ep-c" in msg
    assert isinstance(exc.value.__cause__, TlsConfigError)


def _runtime_stub(ri: SimpleNamespace) -> SimpleNamespace:
    return SimpleNamespace(a2a=SimpleNamespace(remote_invocation=ri))


def test_batch_runner_e17_and_e22_become_config_error() -> None:
    with pytest.raises(ConfigError) as exc:
        build_remote_batch_runner_with_init(
            _runtime_stub(_ri_stub("bogus", (RemoteEndpointConfig(agent_id="a", url="https://a.example"),))),
            httpx_client=object(),
            task_store=object(),
            task_factory=object(),
        )
    assert "a2a.remote-invocation.session-headers" in str(exc.value)

    with pytest.raises(ConfigError) as exc2:
        build_remote_batch_runner_with_init(
            _runtime_stub(_ri_stub("sensitive-excluded", (
                RemoteEndpointConfig(agent_id="ep-d", url="https://d.example", tls=_tls()),
            ))),
            httpx_client=object(),
            task_store=object(),
            task_factory=object(),
        )
    assert "tls_config/security_missing" in str(exc2.value)
    assert "ep-d" in str(exc2.value)


def test_batch_runner_no_tls_and_default_mode_unchanged() -> None:
    # 零影响守卫：无 TLS、缺省模式、未传 security → 与引入前同路径（照常返回执行器）
    runner, init = build_remote_batch_runner_with_init(
        _runtime_stub(_ri_stub("sensitive-excluded", (
            RemoteEndpointConfig(agent_id="a", url="https://a.example"),
        ))),
        httpx_client=object(),
        task_store=object(),
        task_factory=object(),
    )
    assert runner is not None
    assert callable(init)
