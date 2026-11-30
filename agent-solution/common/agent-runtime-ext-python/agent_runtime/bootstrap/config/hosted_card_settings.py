# coding: utf-8

"""配置树 → Card 工厂的配置面（Feat-Func-037b §4.4.3、§2.3.2）。

`HostedCardFactory` 现在在 `adapters/` 里，不能 import `bootstrap` 的配置类
（arch 门禁 `DEP-DIRECTION`）。数据面定义在 `ports/hosting.py`
（`HostedCardSettings` 及其子项），本模块是**唯一**的转换点：装配层把配置树解成
那份数据，再交给工厂。

**这是哑拷贝，不做任何校验**。三条校验留在工厂原地，因此既有行为判据钉的仍是原
逻辑、改动面只有「读的对象换型」：

1. `json-rpc-path` 只能是 `/a2a` 或 `/a2a/`（工厂构造期）；
2. 公开地址必须是 HTTP(S) 基地址（工厂构造期，含尾斜杠规范化）；
3. 配置里的实例键必须 ⊆ 已登记实例（工厂构造期）。

**`None` 与空元组的区别必须原样带过去**：`None` = 「没写这一项」（按 §4.4.3 从
全局面继承），空元组 = 「写了空列表」（配置绑定阶段已拒收）。转换时把 `None`
补成 `()`，继承规则就会静默改义——实例「没写模态」会变成「显式空模态」。
"""

from __future__ import annotations

from agent_runtime.bootstrap.config.runtime_config import (
    AgentSkillConfig,
    HostedCardConfig,
    RuntimeConfig,
)
from agent_runtime.ports.hosting import (
    HostedCardSettings,
    HostedInstanceSettings,
    HostedSkillSettings,
)


def _settings_of_skill(skill: AgentSkillConfig) -> HostedSkillSettings:
    """技能项逐字段搬运（七个字段，与 `AgentSkillConfig` 一一对应）。"""
    return HostedSkillSettings(
        id=skill.id,
        name=skill.name,
        description=skill.description,
        tags=tuple(skill.tags),
        examples=tuple(skill.examples),
        input_modes=tuple(skill.input_modes),
        output_modes=tuple(skill.output_modes),
    )


def _settings_of_instance(override: HostedCardConfig) -> HostedInstanceSettings:
    """实例覆盖项逐字段搬运；`None` 原样保留（见模块文档）。"""
    return HostedInstanceSettings(
        agent_name=override.agent_name,
        agent_description=override.agent_description,
        version=override.version,
        skills=tuple(_settings_of_skill(skill) for skill in override.skills),
        default_input_modes=None
        if override.default_input_modes is None
        else tuple(override.default_input_modes),
        default_output_modes=None
        if override.default_output_modes is None
        else tuple(override.default_output_modes),
        streaming=override.streaming,
        push_notifications=override.push_notifications,
    )


def hosted_card_settings(config: RuntimeConfig) -> HostedCardSettings:
    """从运行期配置解出 Card 工厂的配置面（全局面 + 逐实例覆盖项）。

    只读 `a2a_access`（公开地址、JSON-RPC 路径、版本、能力位、卡片级默认模态）与
    `a2a.agents`（逐实例覆盖项）。`a2a.agents` 的键序原样保留——工厂按登记顺序
    冻结内容，配置侧的键序不参与那份顺序，但保持稳定可减少无谓差异。
    """
    access = config.a2a_access
    return HostedCardSettings(
        json_rpc_path=access.json_rpc_path,
        public_url=access.public_url,
        version=access.version,
        streaming=access.capabilities.streaming,
        default_input_modes=tuple(access.default_input_modes),
        default_output_modes=tuple(access.default_output_modes),
        instances={
            agent_id: _settings_of_instance(override)
            for agent_id, override in config.a2a.agents.items()
        },
    )
