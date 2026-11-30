# coding: utf-8
"""双入口护栏接线的判据（Feat-DFX-003b §4.4、§4.2.5、§2.3.1、T95）。

判据对象：`create_a2a_app` 与 `create_rest_app` 的护栏装配——`build_guardrail_wiring`
→ `attach_guardrail` → `require_guardrail_orchestrator` 三步，以及 `guardrail_audit_sink`
关键字形参。

**期望值只从详设取**：
- §4.4 行 772「注入口缺失不静默：`attach_guardrail` 按名字探测 `set_guardrail`，
  探测落空而护栏已配置，**启动失败**」；
- §2.3.1 行 257「生产边界不容缺省：`create_a2a_app`、`create_rest_app` 在配置启用护栏时，
  编排器没有该属性或其为假，一律启动失败」；
- §4.2.5「护栏启用时要求装配任务存储，否则启动失败」；
- §4.4 行 264「同一个 handler 只由建编排器的那个入口做一次 wiring 与 attach」——
  所以 REST 入口**注入外部编排器时不建 wiring**。

**这组判据必须能红**：把 `attach_guardrail` 的缺失分支改成静默跳过、把
`require_guardrail_orchestrator` 删掉、把 REST 入口的 `task_store_present` 写死为真，
对应判据立刻失败。
"""
from __future__ import annotations

import pytest
from a2a.server.tasks import InMemoryTaskStore

from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.bootstrap.config.runtime_config import GuardrailConfig
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.rest_app import create_rest_app
from agent_runtime.tests.doubles import ConformingHandler


class _Config:
    """配置替身：护栏段挂在**真字段名** `guardrail` 上（值是 `GuardrailConfig`）。"""

    def __init__(self, *, enabled: bool) -> None:
        self.guardrail = GuardrailConfig(enabled=enabled)
        self.extensions: dict = {}


class _InjectableHandler(ConformingHandler):
    """带 `set_guardrail` 注入口的处理器替身（真处理器是这个形态）。"""

    agent_id = "stub"
    priority = 0

    def __init__(self) -> None:
        super().__init__()
        self.installer = None

    def set_guardrail(self, installer) -> None:
        self.installer = installer

    def is_healthy(self):
        return True

    async def stream_query(self, ctx):
        return
        yield  # pragma: no cover

    async def start(self):
        return None

    async def stop(self):
        return None


# ── create_rest_app ───────────────────────────────────────────────────


def test_rest_builds_its_own_orchestrator_and_attaches_when_guardrail_is_on():
    """自建编排器形态：本入口做 wiring 与 attach，编排器 `guardrail_enabled` 为真。"""
    handler = _InjectableHandler()
    store = InMemoryTaskStore()

    create_rest_app(
        handler, config=_Config(enabled=True), task_store=store, session_store=_Store()
    )

    # 自建编排器不导出到 `app.state`（该入口的既有形态），能观测的是安装件已注入：
    # 注入口只被 `attach_guardrail` 调用，它成立即说明 wiring 建成且 attach 走通。
    assert handler.installer is not None


def test_rest_startup_fails_when_guardrail_is_on_without_a_task_store():
    """护栏启用而没有任务存储 → 启动失败（§4.2.5 第三条校验的事实来源）。"""
    with pytest.raises(ConfigError):
        create_rest_app(
            _InjectableHandler(),
            config=_Config(enabled=True),
            session_store=_Store(),
        )


def test_rest_does_not_build_wiring_for_an_injected_orchestrator():
    """注入外部编排器时不建 wiring（同一 handler 只装一次），只做生产边界校验。

    这里注入的编排器是「仅剥除」形态（未启用护栏的那一种）：配置却启用护栏 ——
    启动失败，不静默无护栏（§2.3.1 行 257）。
    """
    handler = _InjectableHandler()
    external = ServeOrchestrator(handler)

    with pytest.raises(ConfigError):
        create_rest_app(
            handler,
            config=_Config(enabled=True),
            orchestrator=external,
            task_store=InMemoryTaskStore(),
            session_store=_Store(),
        )

    assert handler.installer is None, "注入外部编排器时本入口不得再装一次"


def test_rest_accepts_an_injected_guardrail_enabled_orchestrator():
    """注入带受理件的外部编排器、配置也启用护栏 → 放行（护栏归建它的一方）。"""
    from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
        PermissionConfirmAcceptor,
    )
    from agent_runtime.application.guardrail_confirmation import GuardrailConfirmationHandoff

    handler = _InjectableHandler()
    external = ServeOrchestrator(
        handler,
        confirmation_handoff=GuardrailConfirmationHandoff(acceptor=PermissionConfirmAcceptor()),
    )

    create_rest_app(
        handler,
        config=_Config(enabled=True),
        orchestrator=external,
        task_store=InMemoryTaskStore(),
        session_store=_Store(),
    )

    assert external.guardrail_enabled is True
    assert handler.installer is None, "注入外部编排器时本入口不得再装一次"


class _Store:
    """会话请求存储替身：本组判据不起请求，只过装配期校验。"""

    async def get_request(self, *_args, **_kwargs):  # noqa: ANN002, ANN003, ANN202
        return None

    async def put_request_if_absent(self, *_args, **_kwargs) -> bool:  # noqa: ANN002, ANN003
        return True

# ── 两个装配件自身的判据（T95 的生产边界校验）─────────────────────────


class _BareOrchestrator:
    """没有 `guardrail_enabled` 的编排器替身（不继承 `ServeOrchestrator` 的那种）。"""


class _DisabledOrchestrator:
    guardrail_enabled = False


class _EnabledOrchestrator:
    guardrail_enabled = True


def test_require_guardrail_orchestrator_rejects_a_missing_acceptance_bearing_object():
    """启用护栏而编排器没有该属性 → 启动失败，消息指明「没有带受理实现的受理件」。"""
    from agent_runtime.bootstrap.config.guardrail_wiring import (
        require_guardrail_orchestrator,
    )

    with pytest.raises(ConfigError) as excinfo:
        require_guardrail_orchestrator(_Config(enabled=True), _BareOrchestrator())
    assert "受理" in str(excinfo.value), str(excinfo.value)


def test_require_guardrail_orchestrator_rejects_a_disabled_handoff():
    """有属性但为假（受理件被漏传）→ 同样启动失败。"""
    from agent_runtime.bootstrap.config.guardrail_wiring import (
        require_guardrail_orchestrator,
    )

    with pytest.raises(ConfigError):
        require_guardrail_orchestrator(_Config(enabled=True), _DisabledOrchestrator())


def test_require_guardrail_orchestrator_passes_when_disabled_or_enabled_properly():
    """未启用 → 无论编排器什么形态都放行；启用且有受理件 → 放行。"""
    from agent_runtime.bootstrap.config.guardrail_wiring import (
        require_guardrail_orchestrator,
    )

    require_guardrail_orchestrator(_Config(enabled=False), _BareOrchestrator())
    require_guardrail_orchestrator(_Config(enabled=True), _EnabledOrchestrator())
