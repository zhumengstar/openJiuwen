# coding: utf-8

"""安全配置段的绑定（Feat-Func-043b 第 1 段）：T27 与 T99 全局半。

## 它防的是什么

- 端口层数据类（``GlobalTlsSettings``/``TlsSettings``）经加载器的同一套反射绑定
  绑不出来（嵌套数据类、``Optional[数据类]``、``SecretValue`` 的组合在端点列表里）
  ——T27。
- 口令字段绑成裸字符串、``${VAR}`` 占位符被展开成环境变量、环境变量覆盖不到标量
  ——T27 的三个对照。
- 未知键按旧规则告警（全局段）——T99 全局半（实例局部段的严格性归 037 层）。

## 期望值来源

详设 ``Feat-Func-043b`` §6.1（完整配置示例，逐字取用）、§6.3 四档校验的第一档、
§12.2 T27/T99；加载器行为（未知键只告警、环境变量只支持标量、``${}`` 不展开）
取现行加载器实现。
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any, get_type_hints

import pytest
import yaml

from agent_runtime.bootstrap.config.loader import (
    DEFAULT_ENV_PREFIX,
    ENV_NESTING_SEPARATOR,
    ConfigError,
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import (
    RemoteEndpointConfig,
    RuntimeConfig,
    SecurityConfig,
)
from agent_runtime.ports.outbound_security import GlobalTlsSettings, TlsSettings
from agent_runtime.ports.secret import SecretValue

#: 详设 §6.1 的完整配置示例（口令用占位密文，逐字取用）。
_DESIGN_YAML_6_1 = """
openjiuwen:
  service:
    security:
      tls:
        enabled: true
        trust-store: /etc/runtime/tls/corp-ca.p12
        trust-store-password: "ENC-CORP"
        trust-store-type: PKCS12
        enabled-protocols: [TLSv1.2, TLSv1.3]
    a2a:
      remote-invocation:
        session-headers: sensitive-excluded
        endpoints:
          - agent-id: balance-agent
            url: https://balance.internal:8443
            timeout-s: 300
            tls:
              enabled: true
              ref: global
              key-store: /etc/runtime/tls/client.p12
              key-store-password: "ENC-CLIENT"
              key-store-type: PKCS12
          - agent-id: wealth-advisor
            url: https://wealth.internal:8443
            tls:
              enabled: true
              ref: inline
              trust-store: /etc/runtime/tls/wealth-ca.pem
              trust-store-type: PEM
              enabled-protocols: [TLSv1.3]
          - agent-id: plain-agent
            url: http://plain.internal:8080
"""


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    """加载器始终读环境变量：判据只认本条写下的配置文件。"""
    for name in list(os.environ):
        if name.startswith(("OPENJIUWEN__", "RUNTIME__", "REDIS_")):
            monkeypatch.delenv(name)


def _load(tmp_path: Path, yaml_text: str, **env: str) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(yaml_text, encoding="utf-8")
    for name, value in env.items():
        os.environ[name] = value
    try:
        return ConfigLoader().load(
            RuntimeConfig,
            sources=(ConfigSource(SourceKind.FILE, str(path)),),
        )
    finally:
        for name in env:
            os.environ.pop(name, None)


def test_t27_design_yaml_binds_port_types(tmp_path: Path) -> None:
    """T27：§6.1 的 YAML 绑为端口层类型；无 tls 的端点为 None。

    怎样才会失败：端口层数据类进不了加载器的反射绑定（嵌套、Optional、SecretValue
    组合），本条转红或绑出裸字典/字符串。
    """
    config = _load(tmp_path, _DESIGN_YAML_6_1)

    assert config.security is not None, "本用例的配置里显式给了 security 段"
    tls = config.security.tls
    assert isinstance(tls, GlobalTlsSettings)
    assert tls.enabled is True
    assert tls.trust_store == "/etc/runtime/tls/corp-ca.p12"
    assert isinstance(tls.trust_store_password, SecretValue)
    assert tls.trust_store_password.reveal() == "ENC-CORP"
    assert tls.trust_store_type == "PKCS12"
    assert tls.enabled_protocols == ("TLSv1.2", "TLSv1.3")

    endpoints = config.a2a.remote_invocation.endpoints
    assert len(endpoints) == 3
    balance, wealth, plain = endpoints
    assert isinstance(balance, RemoteEndpointConfig)
    assert isinstance(balance.tls, TlsSettings)
    assert balance.tls.enabled is True
    assert balance.tls.ref == "global"
    assert balance.tls.key_store == "/etc/runtime/tls/client.p12"
    assert balance.tls.key_store_password.reveal() == "ENC-CLIENT"
    assert balance.tls.key_store_type == "PKCS12"
    assert balance.tls.trust_store == ""  # 端点没写信任库：内联空，合并在装配期
    assert balance.tls.verify_hostname is True
    assert balance.tls.enabled_protocols == ()

    assert isinstance(wealth.tls, TlsSettings)
    assert wealth.tls.ref == "inline"
    assert wealth.tls.trust_store_type == "PEM"
    assert wealth.tls.enabled_protocols == ("TLSv1.3",)

    assert plain.tls is None

    assert config.a2a.remote_invocation.session_headers == "sensitive-excluded"


def test_t27_env_overrides_scalar_password(tmp_path: Path) -> None:
    """T27：环境变量覆盖标量口令（加载器覆盖约定，键按 §6.1 的命名空间推出）。"""
    override_value = "ENV-CORP"
    secret_field = next(
        name
        for name, hint in get_type_hints(GlobalTlsSettings).items()
        if hint is SecretValue and name.startswith("trust_store")
    )
    config = _load(
        tmp_path,
        _DESIGN_YAML_6_1,
        **{
            ENV_NESTING_SEPARATOR.join(
                [DEFAULT_ENV_PREFIX, "SECURITY", "TLS", secret_field.upper()]
            ): override_value
        },
    )
    assert config.security is not None
    assert config.security.tls.trust_store_password.reveal() == "ENV-CORP"
    # 未被覆盖的口令保持文件值
    endpoints = config.a2a.remote_invocation.endpoints
    assert endpoints[0].tls is not None
    assert endpoints[0].tls.key_store_password.reveal() == "ENC-CLIENT"


def test_t27_placeholder_is_not_expanded(tmp_path: Path) -> None:
    """T27：写 ${VAR} 占位符保持字面量（加载器不展开）。"""
    text = (
        "openjiuwen:\n"
        "  service:\n"
        "    security:\n"
        "      tls:\n"
        "        trust-store-password: ${CORP_PASSWORD}\n"
    )
    placeholder_value = "SHOULD-NOT-APPEAR"
    os.environ["CORP_PASSWORD"] = placeholder_value
    try:
        config = _load(tmp_path, text)
    finally:
        os.environ.pop("CORP_PASSWORD", None)
    assert config.security is not None
    assert config.security.tls.trust_store_password.reveal() == "${CORP_PASSWORD}"


def test_t27_env_override_of_tuple_uses_existing_loader_error(tmp_path: Path) -> None:
    """T27：用环境变量设协议列表报加载器的既有错误（环境变量只支持标量）。

    既有错误的措辞由 Feat-DFX-003b 统一为「是列表字段，只能由配置文件提供」（所有列表字段同一句，
    说明出路），这里随之判新措辞；判的仍是「环境变量给列表字段时加载即失败、不静默接受」。
    """
    with pytest.raises(ConfigError, match="security.tls.enabled_protocols 是列表字段，只能由配置文件提供"):
        _load(
            tmp_path,
            _DESIGN_YAML_6_1,
            **{"OPENJIUWEN__SERVICE__SECURITY__TLS__ENABLED_PROTOCOLS": "TLSv1.3"},
        )


def test_t99_global_unknown_keys_warn_only(tmp_path: Path, caplog: pytest.LogCaptureFixture) -> None:
    """T99（全局半）：security.tls 与端点 tls 里多写未知键只告警、不失败。"""
    text = yaml.safe_load(_DESIGN_YAML_6_1)
    assert isinstance(text, dict)
    service = text["openjiuwen"]["service"]
    service["security"]["tls"]["bogus-key"] = 1
    service["a2a"]["remote-invocation"]["endpoints"][0]["tls"]["another-bogus"] = 2
    with caplog.at_level("WARNING"):
        config = _load(
            tmp_path,
            yaml.safe_dump(text, allow_unicode=True, sort_keys=False),
        )
    assert config.security is not None
    assert isinstance(config.security.tls, GlobalTlsSettings)
    assert config.security.tls.enabled is True
    warned = "\n".join(r.message for r in caplog.records)
    assert "bogus-key" in warned
    assert "another-bogus" in warned


def test_security_section_absent_defaults_to_empty_section(tmp_path: Path) -> None:
    """没有 security 段：取缺省段（§6.3 `field(default_factory=SecurityConfig)`），全局 TLS 未启用；

    端点绑定不受影响。是否构造安全件只看端点（§4.10 接线表第 2 步），与该段是否出现无关。
    """
    text = (
        "openjiuwen:\n"
        "  service:\n"
        "    a2a:\n"
        "      remote-invocation:\n"
        "        endpoints:\n"
        "          - agent-id: plain-agent\n"
        "            url: http://plain.internal:8080\n"
    )
    config = _load(tmp_path, text)
    assert config.security == SecurityConfig()
    assert config.security.tls.enabled is False
    assert config.a2a.remote_invocation.endpoints[0].tls is None
    assert config.a2a.remote_invocation.session_headers == "sensitive-excluded"


def test_endpoint_tls_explicit_null_binds_none(tmp_path: Path) -> None:
    """端点写了 tls: 空值：显式空与没配同归 None，不绑成默认值段。"""
    text = (
        "openjiuwen:\n"
        "  service:\n"
        "    a2a:\n"
        "      remote-invocation:\n"
        "        endpoints:\n"
        "          - agent-id: plain-agent\n"
        "            url: http://plain.internal:8080\n"
        "            tls:\n"
    )
    config = _load(tmp_path, text)
    endpoint: Any = config.a2a.remote_invocation.endpoints[0]
    assert endpoint.tls is None
