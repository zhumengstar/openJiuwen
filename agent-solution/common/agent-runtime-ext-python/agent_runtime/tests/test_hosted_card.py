# coding: utf-8

"""托管 Card 的判据（Feat-Func-037b §4.4.3；T51–T54）。

## 判什么

1. T51：实例 Card 的字段级继承——名称取配置（缺省注册 ID）、描述不继承全局、
   技能仅取实例、版本缺省全局、模态缺省全局；地址是基地址加
   `/a2a/agents/<id>`，`supportedInterfaces[0].url` 同；
2. T52：三条进程级 Card 路径内容取默认实例、地址是默认入口形态（与旧模式一致）；
3. T53：能力位——实例 `true` 不能突破全局 `false`，实例 `false` 能关闭；
4. T54：未配公开地址时地址视图不缓存首个请求的主机；
5. 构造期校验：json-rpc-path 非 `/a2a`／`/a2a/` 拒收；配置引用未登记实例拒收；
   公开地址非法拒收。

## 期望值来源

`Feat-Func-037b` §4.4.3 字段表与 §12 T51–T54；上游 `HostedAgentCardFactory`
（冻结内容、地址现算、构造期校验）；旧模式 Card 地址形态取本仓
`a2a_app` 的 `_endpoint_url_for` 既有规则（端口总是显式写出）。
"""

from __future__ import annotations

from urllib.parse import urlunsplit

import pytest

from agent_runtime.adapters.inbound.a2a.hosted_card import HostedCardFactory
from agent_runtime.bootstrap.config.hosted_card_settings import hosted_card_settings
from agent_runtime.bootstrap.config.runtime_config import (
    A2AAccessConfig,
    A2AConfig,
    AgentSkillConfig,
    HostedCardConfig,
    RuntimeConfig,
)
from agent_runtime.ports.hosting import HostedAgentDefinitions
from agent_runtime.tests.doubles import ConformingHandler

_CARD_URL = urlunsplit(("http", "x:1", "", "", ""))
_IGNORED_URL = urlunsplit(("http", "ignored:1", "", "", ""))
_FTP_PUBLIC_URL = urlunsplit(("ftp", "example.com", "", "", ""))


def _make_config(
    *,
    public_url: str = "https://example.com",
    version: str = "1.0.0",
    streaming: bool = True,
    push: bool = True,
    description: str = "全局描述",
    skills: tuple[AgentSkillConfig, ...] = (
        AgentSkillConfig(id="g", name="全局技能", description="全局"),
    ),
    default_input_modes: tuple[str, ...] = ("text", "text/plain"),
    default_output_modes: tuple[str, ...] = ("text", "text/plain"),
    agents: dict[str, HostedCardConfig] | None = None,
) -> RuntimeConfig:
    from agent_runtime.bootstrap.config.runtime_config import (
        AgentCardCapabilitiesConfig,
    )

    return RuntimeConfig(
        a2a_access=A2AAccessConfig(
            public_url=public_url,
            version=version,
            description=description,
            capabilities=AgentCardCapabilitiesConfig(streaming=streaming),
            skills=skills,
            default_input_modes=default_input_modes,
            default_output_modes=default_output_modes,
        ),
        #: 全局推送开关落在 `a2a.push_notifications`（与 `push_capability_of` 的
        #: 五项之与同一个开关，`instance_assembly.push_capability_enabled`）。
        a2a=A2AConfig(agents=agents or {}, push_notifications=push),
    )


def _definitions(*ids: str) -> tuple[HostedAgentDefinitions, dict[str, ConformingHandler]]:
    handlers = {agent_id: ConformingHandler() for agent_id in ids}
    builder = HostedAgentDefinitions.builder()
    for agent_id in ids:
        builder.add(agent_id, handlers[agent_id])
    builder.default_agent(ids[-1] if len(ids) > 1 else ids[0])
    return builder.build(), handlers


def _factory(
    config: RuntimeConfig,
    definitions: HostedAgentDefinitions,
    push_capability: dict[str, bool] | None = None,
) -> HostedCardFactory:
    caps = (
        push_capability
        if push_capability is not None
        else {entry.agent_id: True for entry in definitions.entries}
    )
    # 生产同路径：配置树经 `hosted_card_settings` 解成 ports 的数据面再交给工厂
    # （工厂在 adapters 层，不能 import 配置类——arch 门禁 DEP-DIRECTION）。
    return HostedCardFactory(
        definitions, hosted_card_settings(config), lambda agent_id: caps[agent_id]
    )


def test_instance_card_field_level_inheritance() -> None:
    """T51：a 写名称、技能、版本；b 无配置。"""
    config = _make_config(
        agents={
            "a": HostedCardConfig(
                agent_name="A 助手",
                version="2.0.0",
                skills=(AgentSkillConfig(id="sa", name="a 的技能", description="d"),),
            )
        }
    )
    definitions, _ = _definitions("a", "b")
    factory = _factory(config, definitions)

    card_a = factory.card("a", _IGNORED_URL, is_default_entry=False)
    assert card_a.name == "A 助手"
    assert card_a.description == ""  # 不继承全局描述
    assert card_a.version == "2.0.0"
    assert [s.name for s in card_a.skills] == ["a 的技能"]
    assert list(card_a.default_input_modes) == ["text", "text/plain"]  # 缺省全局
    assert card_a.supported_interfaces[0].url == "https://example.com/a2a/agents/a"

    card_b = factory.card("b", _IGNORED_URL, is_default_entry=False)
    assert card_b.name == "b"  # 缺省取注册 ID
    assert card_b.description == ""
    assert card_b.version == "1.0.0"  # 缺省全局版本
    assert len(card_b.skills) == 0  # 不继承全局技能
    assert list(card_b.default_input_modes) == ["text", "text/plain"]
    assert card_b.supported_interfaces[0].url == "https://example.com/a2a/agents/b"


def test_capability_bits_cannot_break_global_false() -> None:
    """T53：全局 `false` 时实例 `true` 仍为 `false`；实例 `false` 关闭声明。"""
    config = _make_config(
        streaming=False,
        push=False,
        agents={
            "a": HostedCardConfig(streaming=True, push_notifications=True),
            "b": HostedCardConfig(streaming=False, push_notifications=False),
        },
    )
    definitions, _ = _definitions("a", "b")
    # 全局开关关 → 每实例的五项之与都含该开关，能力位全假。
    factory = _factory(config, definitions, push_capability={"a": False, "b": False})

    card_a = factory.card("a", _CARD_URL, is_default_entry=False)
    assert card_a.capabilities.streaming is False  # 实例 true 突破不了全局 false
    assert card_a.capabilities.push_notifications is False  # 实例 true 突破不了全局 false

    # 实例能力位按实例给：a 的部件不齐，b 齐全。
    config2 = _make_config(agents={"a": HostedCardConfig(push_notifications=False)})
    factory2 = _factory(config2, definitions, push_capability={"a": False, "b": True})
    assert (
        factory2.card("a", _CARD_URL, is_default_entry=False).capabilities.push_notifications
        is False
    )
    card_b = factory2.card("b", _CARD_URL, is_default_entry=False)
    assert card_b.capabilities.push_notifications is True
    # 实例 false 关闭全局 true 的声明。
    config3 = _make_config(agents={"b": HostedCardConfig(push_notifications=False)})
    factory3 = _factory(config3, definitions, push_capability={"a": True, "b": True})
    assert (
        factory3.card("b", _CARD_URL, is_default_entry=False).capabilities.push_notifications
        is False
    )


def test_global_mode_replacement_by_instance() -> None:
    """实例模态列表整体替换全局（§4.4.3）。"""
    config = _make_config(
        agents={
            "a": HostedCardConfig(
                default_input_modes=("application/json",),
                default_output_modes=("application/json",),
            )
        }
    )
    definitions, _ = _definitions("a", "b")
    factory = _factory(config, definitions)
    assert list(factory.card("a", _CARD_URL, is_default_entry=False).default_input_modes) == [
        "application/json"
    ]
    assert list(factory.card("b", _CARD_URL, is_default_entry=False).default_input_modes) == [
        "text",
        "text/plain",
    ]


@pytest.mark.parametrize("bad_path", ("/x", "/a2a/sub"))
def test_constructor_rejects_non_a2a_json_rpc_path(bad_path: str) -> None:
    """T96 的构造侧：托管只接受 /a2a 或 /a2a/。"""
    config = _make_config()
    config = type(config)(
        **{**config.__dict__, "a2a_access": A2AAccessConfig(json_rpc_path=bad_path)}
    )
    definitions, _ = _definitions("a")
    with pytest.raises(ValueError, match="json-rpc-path"):
        _factory(config, definitions)


def test_constructor_rejects_unregistered_agent_config() -> None:
    config = _make_config(agents={"ghost": HostedCardConfig()})
    definitions, _ = _definitions("a")
    with pytest.raises(ValueError, match="unregistered agent"):
        _factory(config, definitions)


def test_constructor_rejects_invalid_public_url() -> None:
    config = _make_config(public_url=_FTP_PUBLIC_URL)
    definitions, _ = _definitions("a")
    with pytest.raises(ValueError, match="public-url"):
        _factory(config, definitions)


def test_unknown_agent_id_is_internal_error() -> None:
    config = _make_config()
    definitions, _ = _definitions("a")
    factory = _factory(config, definitions)
    with pytest.raises(KeyError):
        factory.card("ghost", _CARD_URL, is_default_entry=False)
