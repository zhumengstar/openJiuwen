# coding: utf-8

"""配置树 → Card 工厂数据面的转换保真（Feat-Func-037b §4.4.3、§2.3.2）。

## 判什么

`HostedCardFactory` 在 `adapters/` 里，不能 import `bootstrap` 的配置类（arch 门禁
`DEP-DIRECTION`）。两者之间现在隔着一份 `ports` 数据面（`HostedCardSettings`），
由 `bootstrap/config/hosted_card_settings.py::hosted_card_settings` 做**哑拷贝**。

**哑拷贝没有人钉就会静默漏字段**：漏一个字段的门禁面全绿，行为面只有在某个具体
用例恰好走到那一项时才变——而漏 `streaming` 会让所有实例的能力位退回全局值，
没有任何报错。

## 期望值来源

逐字段对照 `Feat-Func-037b` §4.4.3 的字段表与 §6.2 的配置属性表；`None` 与空元组
之分取自 §4.4.3 的继承规则（`None` = 没写这一项 → 从全局面取值）。

## 这组判据必须能红

转换件里漏抄任一字段（例如把 `streaming` 恒置真、把 `None` 补成空元组）→ 对应用例
转红。
"""

from __future__ import annotations

from agent_runtime.bootstrap.config.hosted_card_settings import hosted_card_settings
from agent_runtime.bootstrap.config.runtime_config import (
    A2AAccessConfig,
    A2AConfig,
    AgentCardCapabilitiesConfig,
    AgentSkillConfig,
    HostedCardConfig,
    RuntimeConfig,
)
from agent_runtime.ports.hosting import (
    HostedCardSettings,
    HostedInstanceSettings,
    HostedSkillSettings,
)


def _config(
    *,
    public_url: str = "",
    json_rpc_path: str = "/a2a",
    version: str = "1.0.0",
    streaming: bool = True,
    default_input_modes: tuple[str, ...] = (),
    default_output_modes: tuple[str, ...] = (),
    instances: dict[str, HostedCardConfig] | None = None,
) -> RuntimeConfig:
    return RuntimeConfig(
        a2a_access=A2AAccessConfig(
            public_url=public_url,
            json_rpc_path=json_rpc_path,
            version=version,
            capabilities=AgentCardCapabilitiesConfig(streaming=streaming),
            default_input_modes=default_input_modes,
            default_output_modes=default_output_modes,
        ),
        a2a=A2AConfig(agents=instances or {}),
    )


def test_the_global_card_surface_is_copied_field_by_field() -> None:
    """全局面五字段逐字搬：公开地址、JSON-RPC 路径、版本、能力位、两张模态表。"""
    settings = hosted_card_settings(
        _config(
            public_url="https://host.example",
            json_rpc_path="/a2a/",
            version="2.3.4",
            streaming=False,
            default_input_modes=("text", "audio"),
            default_output_modes=("text",),
        )
    )

    assert settings == HostedCardSettings(
        json_rpc_path="/a2a/",
        public_url="https://host.example",
        version="2.3.4",
        streaming=False,
        default_input_modes=("text", "audio"),
        default_output_modes=("text",),
        instances={},
    ), settings


def test_an_instance_override_keeps_none_apart_from_an_empty_tuple() -> None:
    """`None`（没写这一项）与空元组（写了空列表）必须过得泾渭分明。

    怎样才会失败：转换时把 `None` 补成 `()`——「没写模态」于是变成「显式空模态」，
    继承规则静默改义（实例本该继承全局、结果拿到空表）。
    """
    # 「写了空列表」这一形态在配置绑定阶段就被拒收（§4.4.3：模态列表是整体替换，
    # 空列表等于把实例模态清空），所以这里只能用「写了一个非空列表」的显式值。
    explicit = HostedCardConfig(
        agent_name="a",
        agent_description="实例描述",
        version="9.9.9",
        default_input_modes=("text",),
        default_output_modes=("text",),
        streaming=False,
        push_notifications=True,
    )
    omitted = HostedCardConfig(agent_name="b")

    settings = hosted_card_settings(_config(instances={"a": explicit, "b": omitted}))

    assert settings.instances["a"] == HostedInstanceSettings(
        agent_name="a",
        agent_description="实例描述",
        version="9.9.9",
        skills=(),
        default_input_modes=("text",),
        default_output_modes=("text",),
        streaming=False,
        push_notifications=True,
    ), settings.instances["a"]
    assert settings.instances["b"] == HostedInstanceSettings(agent_name="b"), (
        settings.instances["b"]
    )
    assert settings.instances["b"].default_input_modes is None, (
        "『没写这一项』被补成了空元组：继承规则会静默改义"
    )
    assert settings.instances["a"].default_input_modes == ("text",), (
        "『写了模态』被当成了没写：实例的显式模态会丢失"
    )


def test_an_empty_mode_list_is_rejected_before_the_conversion() -> None:
    """空模态列表在配置绑定阶段即失败——转换件永远见不到这种形态。

    这条钉的是「转换件不必为它兜底」这个前提：若哪天配置侧放宽了校验，这里先红，
    而不是让转换件把空列表悄悄带成「显式空模态」。
    """
    import pytest

    with pytest.raises(ValueError, match="default-input-modes"):
        HostedCardConfig(agent_name="a", default_input_modes=())


def test_skills_are_copied_as_tuples_with_all_seven_fields() -> None:
    """技能项七个字段逐字搬，且搬成元组（数据面不可变）。"""
    skill = AgentSkillConfig(
        id="s1",
        name="技能一",
        description="描述",
        tags=("t1", "t2"),
        examples=("e1",),
        input_modes=("text",),
        output_modes=("text", "audio"),
    )
    settings = hosted_card_settings(
        _config(instances={"a": HostedCardConfig(agent_name="a", skills=(skill,))})
    )

    assert settings.instances["a"].skills == (
        HostedSkillSettings(
            id="s1",
            name="技能一",
            description="描述",
            tags=("t1", "t2"),
            examples=("e1",),
            input_modes=("text",),
            output_modes=("text", "audio"),
        ),
    ), settings.instances["a"].skills
