# coding: utf-8

"""护栏安装器（Feat-DFX-003b §4.4 / C03 安装与幂等 / C04 时序与优先级）。

## 它解决什么

把「带护栏的权限 Rail」（`GuardedPermissionRail` + `CapturingPermissionEngine` + 审计
分派器）装进宿主智能体，并保证**一个实例一条回调**：框架的 rail 注册经回调框架逐个
注册（`BaseAgent.register_rail` → `AgentCallbackManager.register_rail` 遍历
`rail.get_callbacks()` 逐个 `register_callback`，已装 rail 不可枚举），重复注册
同一实例会让回调执行多次，所以由本安装器的记账保证一实例一条。

## 幂等与回滚（§4.4.1）

- **幂等**：以宿主实例为键记账（`weakref.WeakSet`）；同实例再次进入安装点直接返回
  （T37：含中断恢复重入也只装一次）；并发进入只装一条（T38）。
- **回滚**：`register_rail` 抛出 → 回滚记账（移除键）→ 原样抛出（请求失败、不降级为
  无护栏；下次请求可重试，T39）。
- **重复 rail 校验（降级）**：rail 经回调框架注册、不可枚举（`BaseAgent.register_rail`
  → `AgentCallbackManager.register_rail` 遍历 `get_callbacks`），无法直接断言
  「链上只有一条权限 Rail」。降级依据：宿主默认装配（`DeepAgent` 经
  `build_permission_interrupt_rail` 排入 `_pending_rails`）在
  `config.permissions.enabled` 为真时已排入 plain 权限 Rail，与本护栏同覆盖
  `before_tool_call`，会双重判定。故安装器**缺省拒绝**已配权限的宿主（`replace=False`
  缺省），抛装配错误（T41）；调用方可显式 `replace=True` 承担双判定风险。ReActAgent
  不做该校验（无默认装配），日志写明限制。

## 优先级断言（C04）

护栏 `priority=200` 高于现有拦截类 Rail（`PermissionInterruptRail` 的 90）。宿主上若
已有一条 `priority >= 200` 且覆盖 `before_tool_call` 的 Rail，安装器抛装配错误（T42）；
`< 200` 的通过。可枚举宿主（暴露已装 Rail 列表时）才断言；否则降级为记账 + 注释。

## 依赖

出站适配层依赖 agent-core（允许）：构造注入 `GuardedPermissionRail`。安装器本身不直接
import 框架类型（宿主经构造注入，便于 FakeAgent 测试）。沿革见台账 NAR-0230。
"""

from __future__ import annotations

import logging
import weakref
from typing import Any

from agent_runtime.adapters.outbound.agentcore.guardrail import startup_warnings
from agent_runtime.adapters.outbound.agentcore.guardrail.rail import GuardedPermissionRail

logger = logging.getLogger(__name__)


class GuardrailAssemblyError(Exception):
    """护栏装配错误：宿主已配权限 Rail、优先级冲突、重复 rail（§4.4 / C03 / C04）。"""


def _is_deepagent_with_permissions(agent: Any) -> bool:
    """宿主是否 DeepAgent 且开着权限确认（T41 判据）：`config.permissions.enabled` 为真即是。

    框架在该开关为真时构造权限确认 Rail 并排入懒注册队列（`deep_agent.py` 的 `build_permission_interrupt_rail`）。
    **只看配置、不枚举队列**（详设 §4.4.2「配置为真即保守拒绝」）：队列何时排空不定（可能早于安装点，Rail 已注册、
    队列已空），枚举结果改变不了结论。此前这里先枚举一遍再无条件返回真，枚举的结果被丢掉，枚举本身还可能
    抛导入错误、让本判定走不到返回（测试团队 2026-10-28 反馈 DFX-003b 草稿 05，判定代理复现）。
    按实例记账（WeakSet）是 T37 幂等用的，不是 T41 的替代。
    """
    config = getattr(agent, "config", None)
    if config is None:
        return False
    permissions = getattr(config, "permissions", None)
    if isinstance(permissions, dict):
        return bool(permissions.get("enabled"))
    return bool(getattr(permissions, "enabled", False))


def _has_conflicting_rail(agent: Any, priority: int) -> bool:
    """宿主上是否已有 `priority >= 本护栏` 且覆盖 `before_tool_call` 的 Rail（T42）。

    可枚举宿主（暴露 `rails` 列表/`get_rails`）才断言；否则降级为 False（记账兜底）。
    """
    rails = None
    for attr in ("rails", "_pending_rails"):
        candidate = getattr(agent, attr, None)
        if isinstance(candidate, (list, tuple)):
            rails = candidate
            break
    if rails is None:
        getter = getattr(agent, "get_rails", None)
        if callable(getter):
            try:
                rails = list(getter())
            except Exception:  # noqa: BLE001 - 枚举失败降级
                return False
    if not rails:
        return False
    for rail in rails:
        rail_priority = getattr(rail, "priority", 0) or 0
        if rail_priority >= priority and hasattr(rail, "before_tool_call"):
            return True
    return False


class GuardrailInstaller:
    """护栏安装器：幂等记账 + 重复 rail 校验（降级）+ 优先级断言 + 失败回滚。

    一个安装器实例对应一个宿主智能体；`install` 幂等（同实例重入只装一次）。
    """

    def __init__(self, rail: GuardedPermissionRail, *, replace: bool = False) -> None:
        self._rail = rail
        self._replace = replace
        self._installed: "weakref.WeakSet[Any]" = weakref.WeakSet()
        self._register_count = 0

    async def install(self, agent: Any) -> bool:
        """把护栏装进宿主智能体。返回是否实际注册（False = 已装，幂等返回）。

        §4.4.1 顺序：幂等检查 → 先记账 → 校验 → 注册 → 校验或注册失败 → 回滚。
        重复进入（同实例重入、并发）→ 幂等返回 False（T37/T38）。
        宿主已配权限 Rail 且 `replace=False` → 抛 `GuardrailAssemblyError` + 回滚记账（T41）。
        优先级冲突（`>= 200` 且覆盖 `before_tool_call`）→ 抛 `GuardrailAssemblyError` + 回滚（T42）。
        `register_rail` 抛出 → 回滚记账 + 原样抛出（T39）。
        """
        # 幂等：同实例已装 → 直接返回（不重复注册）。
        if agent in self._installed:
            return False

        # §4.4.1 先记账（校验或注册失败均回滚）。
        self._installed.add(agent)
        try:
            # 重复 rail 校验（lead-0278 裁定 ①不降级）：宿主已配权限 Rail 且未显式 replace → 抛装配错误。
            if _is_deepagent_with_permissions(agent) and not self._replace:
                raise GuardrailAssemblyError(
                    "宿主已配权限 Rail（config.permissions.enabled），护栏缺省拒绝重复安装；"
                    "如需共存请显式 replace=True（允许共存非替换，承担双判定风险）。"
                )
            if not _is_deepagent_with_permissions(agent):
                logger.warning(
                    "护栏安装：宿主无 config.permissions（如 ReActAgent），不做重复 rail 校验（日志写明限制）。"
                )
            # 优先级断言：宿主上已有 >= 本护栏优先级且覆盖 before_tool_call 的 Rail → 抛装配错误。
            priority = getattr(self._rail, "priority", 0) or 0
            if _has_conflicting_rail(agent, priority):
                raise GuardrailAssemblyError(
                    f"宿主已有优先级 {priority} 及以上且覆盖 before_tool_call 的 Rail，"
                    f"与本护栏（{priority}）冲突。"
                )
            # 注册。
            await agent.register_rail(self._rail)
            self._register_count += 1
            # 并行工具调用开关为真 → 记一条启动警告（§4.4.2 / §9.1 第四条）。
            # 放在**真实注册之后**：幂等返回的那一支不重发，重复请求不会把日志刷满。
            # 探测读不到时静默（§4.4.2 原文是「能读到…且为真时」），且不抛。
            startup_warnings.warn_parallel_tool_calls_if_enabled(agent)
            return True
        except Exception:
            self._installed.discard(agent)
            raise

    @property
    def register_count(self) -> int:
        """实际注册次数（详设 Feat-DFX-003b 声明的只读属性：幂等时只装一次）。"""
        return self._register_count

    @property
    def rail(self) -> GuardedPermissionRail:
        return self._rail
