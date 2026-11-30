# coding: utf-8

"""护栏装配层（Feat-DFX-003b §2.3.1 / §4.4 / C05 / T36 / T95）。

## 它解决什么

把 `RuntimeConfig` 的 `guardrail` 段变成护栏对象图（引擎、分派器、rail、
installer、受理件），并提供三个装配入口函数：

- `build_guardrail_wiring`：配置 → 对象图（总开关判定、审计落地解析、启动摘要）
- `attach_guardrail`：按名字探测 handler 的 `set_guardrail` 注入口
- `require_guardrail_orchestrator`：生产边界校验（编排器有没有受理件）

## 总开关（C05）

`config.guardrail.enabled` 为假、段缺省或整段为 `None` 时：
- 护栏组件、审计分派器、安装器**均不创建**
- 受理件是"仅剥除"实例（无受理实现）
- `guardrail_enabled` 为假（身份不绑定）
- 启动时记一行"护栏未启用"信息日志

## 依赖

装配层依赖 application + adapters + ports（允许）。
"""

from __future__ import annotations

import copy
import logging
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional, cast

from agent_runtime.adapters.outbound.agentcore.guardrail import startup_warnings
from agent_runtime.adapters.outbound.agentcore.guardrail.audit_dispatcher import (
    LOGGING_SINK_LOGGER_NAME,
    GuardrailAuditDispatcher,
    LoggingGuardrailAuditSink,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.config_converter import (
    convert_guardrail_to_permission_config,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (
    CapturingPermissionEngine,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (
    GuardrailInstaller,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.rail import (
    GuardedPermissionRail,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.whitelist import (
    build_whitelist_host,
)
from agent_runtime.application.guardrail_confirmation import (
    GuardrailConfirmationHandoff,
)
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.extension_wiring import resolve_extension
from agent_runtime.ports.guardrail import GuardrailAuditSink

#: 审计落地的扩展点名（§2.3.1 第 1195 行：`extensions.guardrail_audit_sink.impl`）。
_AUDIT_SINK_EXTENSION_POINT = "guardrail_audit_sink"

# 记录器名取**包根**下详设钉死的字面 `agent_runtime.bootstrap.guardrail_wiring`，不是
# `__name__`（本模块在 `bootstrap/config/` 下，模块名会多一段 `.config`）：启动警告的记录名
# 是用例断言的设计字面；安装器在别的包里也发同一批警告，故统一注入这一个固定记录名。
logger = logging.getLogger(startup_warnings.LOGGER_NAME)


@dataclass(frozen=True)
class GuardrailWiring:
    """护栏对象图（§2.3.1 接口说明）。

    未启用时 `installer` 和 `audit` 为 None，`confirmation_handoff` 是仅剥除实例。
    """

    installer: Optional[GuardrailInstaller]
    confirmation_handoff: GuardrailConfirmationHandoff
    audit: Optional[GuardrailAuditDispatcher]
    enabled: bool = False

    async def start(self) -> None:
        """应用启动钩子：启用时启动审计分派器（§4.9.6 上下文干净）。

        装配期失败不静默：若消费者任务未成功创建（无事件环），抛 ConfigError。
        裸 dispatcher 的惰性降级只留给自己 new 的用法，wiring 场景不允许。
        """
        if self.audit is not None:
            self.audit.start()
            if not self.audit.started:
                raise ConfigError(
                    "guardrail.audit: 护栏审计分派器无法在装配期创建消费者任务"
                    "（无运行事件环）。wiring 场景不允许惰性降级。"
                )

    async def stop(self) -> None:
        """应用关闭钩子：启用时关闭审计分派器（排空队列）。"""
        if self.audit is not None:
            await self.audit.close()
            logger.debug("护栏审计分派器已关闭")


def _guardrail_section(config: Any) -> Any:
    """取护栏配置段 `RuntimeConfig.guardrail`（§2.3.2 第 1124 行、§6.2 第 1188 行）。

    属性名是 `guardrail`，不是 `permissions`：`RuntimeConfig` 只有 `guardrail` 这一属性，
    读错名时真实部署的护栏恒判为未启用——引擎、分派器、缺省落地不创建，rail 不安装，
    白名单不生效，审计一条不出，且只有从 YAML 走到装配的判据能发现。上游 Java 同源判定：
    `GuardrailAutoConfiguration` 从绑定的 `guardrail.*` 属性构造（DP-5）。
    沿革见台账 NAR-0556。
    """
    return getattr(config, "guardrail", None)


def _is_guardrail_enabled(config: Any) -> bool:
    """总开关判定：`config.guardrail.enabled` 为真（整段缺省＝未启用）。"""
    section = _guardrail_section(config)
    if section is None:
        return False
    return bool(getattr(section, "enabled", False))


def is_guardrail_enabled(config: Any) -> bool:
    """护栏总开关的公开判定，与 `build_guardrail_wiring` 用的是同一条（供不装配护栏的入口拒绝用）。"""
    return _is_guardrail_enabled(config)


def _resolve_audit_sink(
    config: Any,
    audit_sink: Optional[GuardrailAuditSink],
) -> Optional[GuardrailAuditSink]:
    """审计落地解析（§2.3.1 第 993 行三级，用 `resolve_extension` 解析扩展点）：

    优先级：`audit_sink` 形参 > `extensions.guardrail_audit_sink.impl` > 缺省落地。

    **缺省不是「不落盘」**：§1195 给缺省落地（`LoggingGuardrailAuditSink`）的理由是
    「与上游一致，保证未提供自有实现的智能体也能看见决策」，所以没配也要有一条落地，
    否则未配部署的审计直接不可见。解析扩展点走既有的 `resolve_extension`——本处是它
    的首个生产调用方（§993 明写），不在这里另写一套 dict 取值：配置了名字却解析不到时
    那个函数会抛出，装配期就该失败，而不是静默回落到缺省。
    """
    if audit_sink is not None:
        logger.info("护栏审计落地：宿主注入的 sink")
        return audit_sink
    impl = resolve_extension(config, _AUDIT_SINK_EXTENSION_POINT)
    if impl is not None:
        logger.info("护栏审计落地：扩展点 %s 的实现", _AUDIT_SINK_EXTENSION_POINT)
        return cast(GuardrailAuditSink, impl)
    logger.info("护栏审计落地：缺省落地（%s）", LOGGING_SINK_LOGGER_NAME)
    return LoggingGuardrailAuditSink()


def build_guardrail_wiring(
    config: Any,
    *,
    audit_sink: Optional[GuardrailAuditSink] = None,
    task_store_present: bool = True,
) -> GuardrailWiring:
    """配置段 → 对象图（§2.3.1）。

    - 总开关判定、对象图构造、审计落地解析
    - 启用而 task_store_present 为假：抛 ConfigError
    - 未启用：只返回"仅剥除"受理件，其余为空，记"护栏未启用"信息日志
    """
    if not _is_guardrail_enabled(config):
        logger.info("护栏未启用（config.guardrail.enabled 为假或缺省）")
        return GuardrailWiring(
            installer=None,
            confirmation_handoff=GuardrailConfirmationHandoff(),
            audit=None,
            enabled=False,
        )

    # 启用：检查任务存储（T65）。
    if not task_store_present:
        raise ConfigError(
            "guardrail.task_store: 护栏已启用但未注入任务存储（task_store_present=False），"
            "无法受理确认。请在 REST 入口注入任务存储。"
        )

    # 构造对象图。
    perms = _guardrail_section(config)
    # 装配摘要与 `deny` 通配符警告读的都是这几项作者面字段（`GuardrailConfig`
    # 的 `tools`／`rules`／`allowed_tools`／`file_guard`，见 §2.3.2）。
    tools = getattr(perms, "tools", None) or {}
    rules = getattr(perms, "rules", None) or {}
    allowed_tools = getattr(perms, "allowed_tools", None) or ()
    file_guard = getattr(perms, "file_guard", None) or {}
    permission_config = convert_guardrail_to_permission_config(perms)

    # 深拷贝：rail 与 engine 各拿一份转换产物深拷贝（§4.5）。
    engine_config = copy.deepcopy(permission_config)
    rail_config = copy.deepcopy(permission_config)

    # 审计落地解析（§2.3.1 两级）。
    resolved_sink = _resolve_audit_sink(config, audit_sink)

    # 工作区根必须作为构造参数传给引擎（详设 §4.3.3、§2.3.1）：只传给工厂时
    # 引擎 `_workspace_root` 为空，`file-guard` 守护的路径全部按默认动作放行、且无任何告警。
    # 其余三项照详设取固定值（引擎不调模型：llm、model_name 为空；不另设信任目录）。
    # 沿革见台账 NAR-0557。
    workspace_root = getattr(perms, "workspace_root", "") or ""
    engine = CapturingPermissionEngine(
        engine_config,
        llm=None,
        model_name=None,
        workspace_root=Path(workspace_root) if workspace_root else None,
        trusted_dirs=[],
    )
    dispatcher = GuardrailAuditDispatcher(sink=resolved_sink)
    # 宿主扩展点：**只设场景钩子**（§4.5.4 白名单的唯一执行通道 / 详设 §811）。
    # 不传时父类给的是缺省 `ToolPermissionHost()`，钩子永不执行——白名单等于没配。
    host = build_whitelist_host(frozenset(allowed_tools))
    # `tool_names` 不传：§2.3.1 第 318 行写明「tool_names、llm、model_name 取父类缺省
    # （对任意工具名判定）」。`GuardrailConfig` 没有工具名清单字段，传入的值恒空，
    # 会让命令级规则静默失效。沿革见台账 NAR-0558。
    rail = GuardedPermissionRail(
        config=rail_config,
        engine=engine,
        host=host,
        audit=dispatcher,
    )
    installer = GuardrailInstaller(rail)

    # 受理件：启用时带受理实现 + close_text_channel=True。
    from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
        PermissionConfirmAcceptor,
    )
    acceptor = PermissionConfirmAcceptor()
    handoff = GuardrailConfirmationHandoff(
        acceptor=acceptor,
        close_text_channel=True,
    )

    # 启动摘要与警告（§2.3.1 四类 / §9.1）。
    builtin_count = startup_warnings.builtin_rule_count()
    parse_ok = startup_warnings.parse_backend_available()
    logger.info(
        "护栏装配摘要：工具级条数=%s, 规则条数=%s, 白名单条数=%s, 文件护栏条数=%s, "
        "内置规则条数=%s, 解析后端可用=%s, 框架有路径防护=%s",
        len(tools),
        len(rules),
        len(allowed_tools),
        len(file_guard),
        "读不到" if builtin_count is None else builtin_count,
        "读不到" if parse_ok is None else parse_ok,
        startup_warnings.path_guard_available(),
    )
    # 四条启动警告（§9.1 字面；并行开关那条由安装器在真实注册时发，见 §4.4.2）。
    if builtin_count == 0:
        startup_warnings.warn_builtin_rules_absent()
    if parse_ok is False:
        startup_warnings.warn_parse_backend_absent()
    for rule_id in startup_warnings.deny_wildcard_rule_ids(rules):
        startup_warnings.warn_deny_rule_wildcard(rule_id)

    return GuardrailWiring(
        installer=installer,
        confirmation_handoff=handoff,
        audit=dispatcher,
        enabled=True,
    )


def attach_guardrail(handler: Any, wiring: GuardrailWiring) -> None:
    """按名字探测 handler 的 set_guardrail 注入口（§4.4.1）。

    启用时探测并调用；探测落空而护栏已配置，抛 ConfigError（不静默）。
    未启用为空操作。
    """
    if not wiring.enabled:
        return

    set_guardrail = getattr(handler, "set_guardrail", None)
    if set_guardrail is None:
        raise ConfigError(
            "guardrail.handler: 护栏已配置但处理器没有 set_guardrail 注入口，"
            "无法安装护栏。请检查处理器是否继承 _AgentCoreRuntimeHandler。"
        )
    set_guardrail(wiring.installer)
    logger.debug("护栏已附着到处理器")


def require_guardrail_orchestrator(config: Any, orchestrator: Any) -> None:
    """生产边界校验：编排器有没有带受理实现的受理件（T95）。

    配置启用护栏而 orchestrator 没有 guardrail_enabled 属性或其为假：
    抛 ConfigError，消息指明"编排器没有带受理实现的受理件"。
    未启用为空操作。
    """
    if not _is_guardrail_enabled(config):
        return

    guardrail_enabled = getattr(orchestrator, "guardrail_enabled", None)
    if guardrail_enabled is None:
        raise ConfigError(
            "guardrail.orchestrator: 护栏已启用但编排器没有 guardrail_enabled 属性。"
            "编排器没有带受理实现的受理件，请检查装配是否漏传 confirmation_handoff。"
        )
    if not guardrail_enabled:
        raise ConfigError(
            "guardrail.orchestrator: 护栏已启用但编排器的 guardrail_enabled 为假。"
            "编排器没有带受理实现的受理件，请检查 confirmation_handoff 是否注入了受理实现。"
        )
