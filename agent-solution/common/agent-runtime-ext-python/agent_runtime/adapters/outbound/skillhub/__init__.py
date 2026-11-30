# coding: utf-8

"""智能体中间件请求代理的出站适配包（Feat-Func-005b §3.1）。

导出协调器、装饰处理器、装配工厂与默认实现。**本包不导入框架子包**——
换 Skill Hub 不动框架适配、换框架不动 Hub 客户端，两个出站子包只经端口相连
（同层横向依赖门禁按这条判）。

**装配工厂也不例外**：它收「移交实现」为必填入参，由组合根给。
做成必填而不是「不给就用默认」，正是为了不把那条跨包依赖藏回来——
默认值会让本包在调用方没留意时又导入框架子包一次。
"""
from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.factory import (
    SKILL_HUB_PROVIDER_EXTENSION_POINT,
    build_skill_hub_coordinator,
)
from agent_runtime.adapters.outbound.skillhub.handler import (
    SkillHubProxyHandler,
    wrap_with_skill_hub,
)
from agent_runtime.adapters.outbound.skillhub.openjiuwen import OpenJiuwenSkillHubProvider

__all__ = [
    "SKILL_HUB_PROVIDER_EXTENSION_POINT",
    "OpenJiuwenSkillHubProvider",
    "SkillHubCoordinator",
    "SkillHubProxyHandler",
    "build_skill_hub_coordinator",
    "wrap_with_skill_hub",
]
