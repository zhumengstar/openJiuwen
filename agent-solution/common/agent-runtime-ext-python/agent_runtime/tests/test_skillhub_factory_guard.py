# coding: utf-8

"""技能中心代理与任务对象工厂的组合（Feat-DFX-002b §4.1.1 末段、判据 F21）。

## 为什么是装配期失败而不是运行期降级

技能中心代理的职责是「启动取材、执行前移交」，它在请求过程中会换掉执行材料；任务对象工厂
要求「本次执行的对象由工厂产出、各步骤对它动手」。两者叠在一起时，移交会把工厂刚产出的
对象通向别处，`_execution_target` 的单一来源保证当场失效——而且**失效是静默的**：请求照常
成功，只是护栏与工具装到了别处。这类组合是部署配置错误，让它起不来比让它带着隐患跑要好。

## 期望值来源

- 详设 §4.1.1 末段「技能中心代理在内层处理器配了工厂时抛配置错误」。
- F21 的验收列：抛 `ValueError`；协调器为 `None` 时原样返回内层；`task_agent_factory`
  为配入的工厂，未配时为 `None`。
"""

from __future__ import annotations

from typing import Any

import pytest

from agent_runtime.adapters.outbound.skillhub.handler import (
    SkillHubProxyHandler,
    wrap_with_skill_hub,
)


class _Inner:
    """内层处理器替身：只需要 `agent_id`／`priority`／工厂属性这三样被包装层读到。"""

    agent_id = "inner-agent"
    priority = 0

    def __init__(self, factory: Any = None) -> None:
        self._factory = factory

    @property
    def task_agent_factory(self) -> Any:
        return self._factory


class _Factory:
    @staticmethod
    def create() -> object:
        return object()

    @staticmethod
    def destroy(agent: object) -> None:  # noqa: ARG002
        return None


def test_f21_wrapping_a_factory_configured_handler_is_a_configuration_error():
    """F21 第一组：内层配了工厂 → 装配期抛 `ValueError`，文案说明冲突与出路。"""
    with pytest.raises(ValueError) as excinfo:
        wrap_with_skill_hub(_Inner(_Factory()), coordinator=object())

    text = str(excinfo.value)
    assert "任务对象工厂" in text
    assert "二选一" in text, "配置错误要说清怎么改，否则装配方只能猜"


def test_f21_none_coordinator_returns_the_inner_handler_unchanged():
    """F21 第二组：没启用技能中心（协调器为空）时原样返回内层，对象图逐字不变。

    **这一组与工厂无关**：它守的是「未启用就别套」这条——即使内层配了工厂，只要本特性
    没启用，就不该因为工厂而报错（两者根本没叠在一起）。
    """
    inner = _Inner(_Factory())
    assert wrap_with_skill_hub(inner, coordinator=None) is inner


def test_f21_factory_is_readable_through_the_proxy():
    """F21 第三组：`task_agent_factory` 为 `None`（未配工厂）时包装照常成立。"""
    inner = _Inner()
    proxy = wrap_with_skill_hub(inner, coordinator=object())

    assert isinstance(proxy, SkillHubProxyHandler)
    assert getattr(proxy, "task_agent_factory", None) is None, (
        "未配工厂时读到的就是 None——装配根靠这一项判断要不要拒绝包装"
    )
