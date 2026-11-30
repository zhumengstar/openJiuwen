# coding: utf-8

"""执行环境送达开关的装配入口判据（Feat-DFX-002b V14 的直调三腿）。

## 覆盖范围与缺口（读这段再判红绿）

V14 的原案有四腿：普通处理器、被技能中心代理包装的处理器（透传名单）、没有注入口的
处理器、配置缺省。本阶段建成的只有**直调装配入口**的三腿——开关为真时注入、开关为真而
无注入口时告警、开关为假时不调用注入口。缺的两腿与一处依赖是：

- 经真 `create_a2a_app`／`create_rest_app` 的装配（那两个文件是热点，等主控排期）；
- 技能中心代理的透传（`adapters/outbound/skillhub/handler.py` 的
  `_FORWARDED_INJECTION_POINTS`，同样是热点）；
- 「配置缺省」这一腿要读真 `RuntimeConfig()`，而它的 `agentcore` 段与
  `runtime_config.py` 里 FEAT-043、DFX-002-ALIGN 的插入点冲突（在途分支试合并冲突，
  本层靠后须让），故本文件用等价的鸭子类型配置对象，真配置类的绑定判据（V13）随配置段
  一起进后续批次。

因此本文件**不登记** V14 到 `design-cases-map.json`（用例未整案建成，登记会夸大覆盖）。

## 期望值来源

详设 §6.2「探测落空而开关已开则记警告（沿 `set_trajectory` 注入点的既有做法）」、
§4.2.1 边界条件表「装配时处理器没有 `set_request_context` 入口而开关为真」行、
V14「配置缺省时不调用注入口，处理器开关保持假」。装配入口的入参面就是「有
`agentcore.request_context.enabled` 的对象」，鸭子类型配置不改变被判行为。
"""

from __future__ import annotations

import logging
from types import SimpleNamespace
from typing import Any

import pytest

from agent_runtime.bootstrap.agentcore_wiring import (
    CONFIG_PATH,
    inject_request_context,
    request_context_enabled,
)


def _config(enabled: bool) -> Any:
    return SimpleNamespace(
        agentcore=SimpleNamespace(request_context=SimpleNamespace(enabled=enabled))
    )


class _HandlerWithEntry:
    def __init__(self) -> None:
        self.calls: list[bool] = []

    def set_request_context(self, enabled: bool) -> None:
        self.calls.append(enabled)


class _HandlerWithoutEntry:
    pass


def test_request_context_enabled_reads_the_config_section():
    assert request_context_enabled(_config(True)) is True
    assert request_context_enabled(_config(False)) is False
    # 没有配置对象（宿主直接构造处理器）时按缺省关闭处理。
    assert request_context_enabled(None) is False
    # 段缺失（宿主给了一份没有 agentcore 的旧配置对象）时同样按缺省关闭。
    assert request_context_enabled(SimpleNamespace()) is False


def test_v14_enabled_config_injects_into_handler():
    handler = _HandlerWithEntry()
    assert inject_request_context(handler, _config(True)) is True
    assert handler.calls == [True]


def test_v14_disabled_config_does_not_call_the_entry_point():
    handler = _HandlerWithEntry()
    assert inject_request_context(handler, _config(False)) is False
    assert handler.calls == [], "开关为假时不得调用注入口（处理器开关应保持自己的缺省）"


def test_v14_missing_entry_point_warns_instead_of_failing(caplog: pytest.LogCaptureFixture):
    # 直调腿用**不含契约其余成员**的替身：它判的是注入口缺失这件事本身，与真应用工厂的
    # 装配期契约校验无关。真装配腿才需要用满足契约的 `_FullHandlerWithoutEntry`。
    handler = _HandlerWithoutEntry()
    with caplog.at_level(logging.WARNING):
        assert inject_request_context(handler, _config(True)) is False
    warnings = [record for record in caplog.records if record.levelno == logging.WARNING]
    assert len(warnings) == 1, "开关已开而注入口缺失必须告警，不得静默"
    text = warnings[0].getMessage()
    assert CONFIG_PATH in text
    assert "_HandlerWithoutEntry" in text

# ── V14 的真装配腿（经真 `create_a2a_app`／`create_rest_app`） ──────────────


class _FullHandler:
    """满足 `AgentHandler` 契约的最小处理器：真应用工厂在装配期会校验契约，
    只实现注入口的替身会被拒绝（这正是契约校验该有的行为，不是判据要测的东西）。

    `set_request_context` 可选——`_HandlerWithEntry`／`_HandlerWithoutEntry` 的差别只在这里，
    所以真装配腿用本类派生两个变体。
    """

    agent_id = "stub-agent"
    priority = 0

    @staticmethod
    def is_healthy() -> bool:
        return True

    async def start(self) -> None:
        return None

    async def stop(self) -> None:
        return None

    async def stream_query(self, ctx: Any):  # noqa: ARG002
        return
        yield  # pragma: no cover

    async def query(self, ctx: Any):  # noqa: ARG002
        raise AssertionError("装配腿不驱动执行")

    async def clear_session(self, conversation_id: str) -> None:  # noqa: ARG002
        return None


class _FullHandlerWithEntry(_FullHandler):
    def __init__(self) -> None:
        self.calls: list[bool] = []

    def set_request_context(self, enabled: bool) -> None:
        self.calls.append(enabled)


def _rest_app(handler: Any, *, enabled: bool):
    from agent_runtime.bootstrap.rest_app import create_rest_app

    return create_rest_app(handler, config=_config(enabled))


def test_v14_real_rest_assembly_injects_when_enabled():
    handler = _FullHandlerWithEntry()
    _rest_app(handler, enabled=True)
    assert handler.calls == [True], "REST 应用工厂同样必须把开关送到处理器"


def test_v14_real_rest_assembly_leaves_the_handler_alone_when_disabled():
    handler = _FullHandlerWithEntry()
    _rest_app(handler, enabled=False)
    assert handler.calls == []


def test_v14_skillhub_proxy_forwards_the_entry_point():
    """技能中心代理把注入口转给内层处理器（透传名单里有 `set_request_context`）。

    漏了这一项，套了代理层的部署即使配置打开也永远送不到内层——而代理层对装配根是透明的，
    装配根看不出这一项丢了（判据 V14 的「被包装的处理器」腿）。
    """
    from agent_runtime.adapters.outbound.skillhub.handler import (
        _FORWARDED_INJECTION_POINTS,
        SkillHubProxyHandler,
    )

    assert "set_request_context" in _FORWARDED_INJECTION_POINTS

    inner = _HandlerWithEntry()
    proxy = SkillHubProxyHandler(inner=inner, coordinator=object())
    inject_request_context(proxy, _config(True))
    assert inner.calls == [True], "代理层应把开关转给内层"
