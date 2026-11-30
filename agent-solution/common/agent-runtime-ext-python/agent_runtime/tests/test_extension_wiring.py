# coding: utf-8

"""扩展点与凭据解密器**按配置选取**，且指定不存在的名字要在装配期失败。

来源：2026-08-19 的「配置段未接线」，本轮拆出的后半。两段配置读得到，
而 `ExtensionRegistry.resolve(point, name=...)` 与 `resolve_decryptor(name)`
两个按名选取的能力都完整、**生产代码里零调用**——宿主在配置里写了实现名，
装配照旧按优先级选第一个、解密器照旧是内建透传。

**「指定但未发现即失败」这条语义此前没有任何东西守**，而两段的文档串都写着它。
"""
from __future__ import annotations

import pytest

from agent_runtime.bootstrap.config.runtime_config import (
    CredentialConfig,
    ExtensionConfig,
    RuntimeConfig,
)
from agent_runtime.bootstrap.extension_wiring import (
    resolve_credential_decryptor,
    resolve_extension,
)


class _Entry:
    def __init__(self, name: str, value: object) -> None:
        self.name = name
        self._value = value


class _Registry:
    """只替最外层的发现与加载——选取逻辑本身走产品代码。"""

    def __init__(self, available: dict[str, object]) -> None:
        self._available = available
        self.asked: list[tuple[str, str]] = []

    def resolve(self, extension_point: str, *, name: str = "") -> object:
        self.asked.append((extension_point, name))
        if name not in self._available:
            raise LookupError(f"扩展点 {extension_point} 下未发现实现 {name!r}")
        return self._available[name]


def test_a_configured_extension_name_is_the_one_selected() -> None:
    """配了实现名就选它——**不是按优先级选第一个**。

    **这条判据能失败**：装配层不把配置里的名字传给选取器（传空或不传），
    选取器收到的名字为空，本条转红。
    """
    sentinel = object()
    registry = _Registry({"自定义实现": sentinel})
    config = RuntimeConfig(extensions={"agent_handler": ExtensionConfig(impl="自定义实现")})

    assert resolve_extension(config, "agent_handler", registry=registry) is sentinel
    assert registry.asked == [("agent_handler", "自定义实现")], (
        f"选取器收到的名字不对：{registry.asked}"
    )


def test_an_unconfigured_extension_point_returns_none() -> None:
    """没配就返回空——**不替调用方按优先级选一个**。

    在这里替调用方选，会让「没配」与「配了正好选中同一个」在读数上分不开；
    有的扩展点有内建默认、有的干脆不装，该由调用方决定。

    **这条判据能失败**：把未配置分支改成 `registry.resolve(point)`（不带名字），
    本条转红。
    """
    registry = _Registry({"某实现": object()})
    assert resolve_extension(RuntimeConfig(), "agent_handler", registry=registry) is None
    assert registry.asked == [], "没配扩展点却去选取了"


def test_a_configured_but_missing_extension_fails_at_wiring() -> None:
    """配了不存在的实现名，**在装配期抛出，不回退**。

    这正是 `ExtensionConfig` 文档串写明的语义（「指定但未发现该名称即启动失败，
    不回退」），而此前没有任何东西守它。静默回落会让跑起来的是另一个实现，
    行为差异要到运行期才暴露。

    **这条判据能失败**：把选取失败改成 `return None`，本条转红。
    """
    registry = _Registry({})
    config = RuntimeConfig(extensions={"agent_handler": ExtensionConfig(impl="没装的实现")})

    with pytest.raises(LookupError):
        resolve_extension(config, "agent_handler", registry=registry)


def test_the_decryptor_defaults_to_passthrough_when_unset() -> None:
    """没配解密器时用内建透传——那是宿主明确表示「配置里没有密文」。

    **这条判据能失败**：把未配置分支改成抛出，本条转红——那会让绝大多数
    不含密文的部署起不来。
    """
    from agent_runtime.bootstrap.config.loader import PassthroughDecryptor

    assert isinstance(resolve_credential_decryptor(RuntimeConfig()), PassthroughDecryptor)


def test_a_configured_but_missing_decryptor_fails_at_wiring() -> None:
    """配了不存在的解密器名，**装配期抛出，不回落到透传**。

    回落的后果不对称且很隐蔽：宿主以为密文已解密，而实际把密文原样传给了下游连接，
    表现为运行期认证失败——排查时不会有人想到解密器压根没装上。

    **这条判据能失败**：把 `resolve_decryptor` 的未发现分支改成返回透传实现，本条转红。
    """
    config = RuntimeConfig(credential=CredentialConfig(decryptor="没装的解密器"))
    with pytest.raises(Exception) as exc:
        resolve_credential_decryptor(config)
    assert "没装的解密器" in str(exc.value), f"错误没点名那个解密器：{exc.value}"
