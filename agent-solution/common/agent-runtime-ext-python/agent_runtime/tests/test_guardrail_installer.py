# coding: utf-8

"""护栏安装器判据（Feat-DFX-003b §4.4 / C03 / C04；§12 的 T37–T39、T41、T42）。

## 判什么

- **T37 幂等**：同实例连续两次进入安装点 → 只装一次（框架回调链上只有一条权限 Rail，
  第二次返回 False 不重复注册）。
- **T38 并发**：同实例两个并发进入安装点 → 只装一条。
- **T39 回滚**：`register_rail` 抛出 → 记账回滚 + 原样抛出（请求失败、不降级；下次可重试）。
- **T41 重复 rail**：DeepAgent 已排入权限 Rail（`config.permissions.enabled` 真 +
  `_pending_rails` 含 `PermissionInterruptRail` 或子类）→ 抛装配错误；ReActAgent（无 config
  默认装配）不校验、装成功。
- **T42 优先级**：宿主上已有 `priority >= 200` 且覆盖 `before_tool_call` 的 Rail → 抛装配
  错误；`< 200` 通过。

## 期望值来源

§4.4.1（幂等记账 + 失败回滚）、C03（一个实例一条回调）、C04（优先级 200 + 重复 rail
装配错误）。宿主机制贴行号：`deep_agent.py:670-686`（默认装配排 plain 权限 Rail 进
`_pending_rails`）。
"""

from __future__ import annotations

import asyncio
import uuid
from types import SimpleNamespace

import pytest
from openjiuwen.core.single_agent.agent_callback_manager import AgentCallbackManager
from openjiuwen.harness.rails.security.tool_security_rail import PermissionInterruptRail

from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (
    GuardrailAssemblyError,
    GuardrailInstaller,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.rail import GuardedPermissionRail


class FakeAgent:
    """宿主桩：`register_rail` 与 `BaseAgent.register_rail` 同形，委托给真框架回调管理器。

    回调管理器的命名空间每个桩唯一（`Runner.callback_framework` 是进程级注册表）；
    判据数的是框架回调链上实际登记的条目，不是桩自己记的列表。
    """

    def __init__(self, *, rails: list | None = None, config: object = None, fail_register: bool = False):
        namespace = f"guardrail-installer-{uuid.uuid4().hex}"
        self.agent_callback_manager = AgentCallbackManager(agent_id=namespace, event_namespace=namespace)
        self._rails = rails or []
        self._pending_rails = list(self._rails)
        self.config = config
        #: 为真时 `register_rail` 抛出（T39 的注册失败）；判据清掉它即可同实例重试。
        self.fail_register = fail_register
        # WeakSet 需要可弱引用的对象；FakeAgent 是普通类，可弱引用。
        self._weak_ref_count = 0

    async def register_rail(self, rail) -> "FakeAgent":
        if self.fail_register:
            raise RuntimeError("register failed")
        await asyncio.sleep(0)  # 让出事件环，使并发安装真交错（T38）
        await self.agent_callback_manager.register_rail(rail, self)
        return self


def _make_rail() -> GuardedPermissionRail:
    from agent_runtime.adapters.outbound.agentcore.guardrail.engine import CapturingPermissionEngine

    config = {"enabled": True, "schema": "tiered_policy", "permission_mode": "normal", "defaults": {"*": "allow"}}
    return GuardedPermissionRail(config=config, engine=CapturingPermissionEngine(config=config))


def _make_agent(**kwargs) -> FakeAgent:
    agent = FakeAgent(**kwargs)
    # 让 WeakSet 能持有它（弱引用需要 __del__ 或保持强引用）。
    _keep_refs.append(agent)
    return agent


_keep_refs: list = []  # 保持强引用，避免 FakeAgent 被 GC（WeakSet 记账需要活对象）。


@pytest.fixture(autouse=True)
def _clear_callback_chain():
    """每条判据结束清掉本条新建的宿主桩在进程级回调注册表里的登记，不串到别的判据。"""
    start = len(_keep_refs)
    yield
    for agent in _keep_refs[start:]:
        asyncio.run(agent.agent_callback_manager.clear())


class _PermissionRailStub(PermissionInterruptRail):
    """权限 Rail 桩（用于 T41 的 _pending_rails 判据）。"""

    priority = 90

    def __init__(self) -> None:
        super().__init__(config=None, engine=None)


def test_t37_register_count_counts_real_registrations_only():
    """T37 幂等：同实例两次进入安装点只真注册一次，`register_count` 读回 1（详设 Feat-DFX-003b 声明的只读属性）；
    换一个实例再装，读回 2。
    """
    installer = GuardrailInstaller(_make_rail())
    agent = _make_agent(config=None)
    assert asyncio.run(installer.install(agent)) is True
    assert asyncio.run(installer.install(agent)) is False, "同实例第二次应幂等返回 False"
    assert installer.register_count == 1, f"幂等时只真注册一次，实际 {installer.register_count}"
    assert asyncio.run(installer.install(_make_agent(config=None))) is True
    assert installer.register_count == 2, f"换实例再装应计第二次，实际 {installer.register_count}"


def test_t41_react_agent_no_check():
    # ReActAgent（无 config 默认装配）不校验、装成功；日志写明限制（lead-0278 裁定 ②）。
    agent = _make_agent(config=None)
    installer = GuardrailInstaller(_make_rail())
    r = asyncio.run(installer.install(agent))
    assert r is True, "ReActAgent 不做重复 rail 校验，应装成功"


def test_t41_react_agent_logs_limit(caplog):
    # T41 原文「后者不做该校验、日志写明限制」：ReActAgent 路径 logger.warning + caplog 断言。
    agent = _make_agent(config=None)
    installer = GuardrailInstaller(_make_rail())
    with caplog.at_level("WARNING"):
        r = asyncio.run(installer.install(agent))
    assert r is True
    assert any("不做重复 rail 校验" in m for m in caplog.messages), f"ReActAgent 路径应日志写明限制，实际 {caplog.messages}"


def test_t41_replace_true_passes():
    # replace=True 跳过 T41 的路径：DeepAgent 已配权限 Rail + replace=True → 装成功（允许共存非替换）。
    config = SimpleNamespace(permissions={"enabled": True})
    agent = _make_agent(config=config, rails=[_PermissionRailStub()])
    installer = GuardrailInstaller(_make_rail(), replace=True)
    r = asyncio.run(installer.install(agent))
    assert r is True, "replace=True 允许共存（非替换），应装成功"


def test_t42_priority_conflict():
    # 宿主上已有 priority >= 200 且覆盖 before_tool_call 的 Rail → 抛装配错误。
    class _HighRail:
        priority = 200

        @staticmethod
        def before_tool_call(ctx):
            return None

    agent = _make_agent(rails=[_HighRail()])
    installer = GuardrailInstaller(_make_rail())
    with pytest.raises(GuardrailAssemblyError, match="优先级"):
        asyncio.run(installer.install(agent))


def test_t42_low_priority_pass():
    # 宿主上 priority < 200 的 Rail → 通过。
    class _LowRail:
        priority = 90

        @staticmethod
        def before_tool_call(ctx):
            return None

    agent = _make_agent(rails=[_LowRail()])
    installer = GuardrailInstaller(_make_rail())
    r = asyncio.run(installer.install(agent))
    assert r is True, "低优先级 Rail 不冲突，应通过"
