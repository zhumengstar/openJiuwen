# coding: utf-8

"""护栏装配层测试（Feat-DFX-003b T36 / T65 / T95）。

T36：缺省或 enabled 为假 → 无护栏组件、set_guardrail 未调用、guardrail_enabled 为假
T65：护栏启用但 REST 未注入任务存储 → 启动失败
T95：require_guardrail_orchestrator 的分支矩阵
补充：start/stop 生命周期、审计落地解析、深拷贝、真实配置
"""

from __future__ import annotations

import asyncio
import logging
from typing import Any

import pytest

from agent_runtime.adapters.outbound.agentcore.guardrail.config_converter import (
    convert_guardrail_to_permission_config,
)
from agent_runtime.bootstrap.config import guardrail_wiring
from agent_runtime.bootstrap.config.guardrail_wiring import (
    attach_guardrail,
    build_guardrail_wiring,
    require_guardrail_orchestrator,
)
from agent_runtime.bootstrap.config.runtime_config import ExtensionConfig, GuardrailConfig
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.ports.guardrail import GuardrailDecision, GuardrailDecisionKind
from agent_runtime.tests.doubles import RecordingAuditSink

#: 缺省落地的日志器名，设计字面（§2.3.1 第 353 行）；判据按字面写，不取被测模块的常量。
_AUDIT_LOGGER = "agent_runtime.guardrail.audit"

# ---------------------------------------------------------------------------
# 配置替身
# ---------------------------------------------------------------------------


class _FakeConfig:
    """宿主配置壳：护栏段挂在**真字段名** `guardrail` 上，值是**真** `GuardrailConfig`。

    2026-10-22 之前这个壳把段挂在 `permissions` 上（那是宿主侧另一个对象的段名），
    与生产实现的读法一起错，于是「真实部署护栏永不启用」这处缺陷在判据里看不出来。
    现在壳与生产代码都对 `RuntimeConfig.guardrail`，属性名另有判据钉住。
    """

    def __init__(
        self,
        *,
        enabled: bool,
        defaults: str = "allow",
        tools: dict[str, str] | None = None,
        rules: dict[str, Any] | None = None,
        allowed_tools: tuple[str, ...] = (),
        file_guard: dict[str, Any] | None = None,
        workspace_root: str = "",
    ) -> None:
        self.guardrail = GuardrailConfig(
            enabled=enabled,
            defaults=defaults,
            tools=tools or {},
            rules=rules or {},
            allowed_tools=allowed_tools,
            file_guard=file_guard or {},
            workspace_root=workspace_root,
        )
        self.extensions: dict[str, Any] = {}


class _FakeHandler:
    """有 set_guardrail 的处理器替身。"""

    def __init__(self) -> None:
        self.installer: Any = None

    def set_guardrail(self, installer: Any) -> None:
        self.installer = installer


class _BareHandler:
    """没有 set_guardrail 的处理器替身。"""

    pass


class _FakeOrchestrator:
    """编排器替身。"""

    def __init__(self, guardrail_enabled: bool | None = True) -> None:
        if guardrail_enabled is not None:
            self._guardrail_enabled = guardrail_enabled

    @property
    def guardrail_enabled(self) -> bool:
        return getattr(self, "_guardrail_enabled", False)


class _BareOrchestrator:
    """没有 guardrail_enabled 属性的编排器替身。"""

    pass


def _land_one_decision(audit: Any) -> None:
    """经分派器的公开入口投一条决策、再关闭排空：落地实现在后台消费者里被调用。

    判据据此看「这条决策落到了哪个落地实现上」，不读分派器内部持有的落地对象。
    """
    decision = GuardrailDecision(
        kind=GuardrailDecisionKind.ALLOW,
        tool_name="bash",
        tool_call_id="call-sink",
        matched_rule="",
        timestamp_ms=1729500000000,
        origin="evaluation",
    )

    async def _run() -> None:
        audit.on_decision(decision)
        await audit.close()

    asyncio.run(_run())


# ---------------------------------------------------------------------------
# T36：总开关假时组件存在性
# ---------------------------------------------------------------------------


class TestT36Disabled:
    """T36：缺省或 enabled 为假。"""

    @staticmethod
    def test_no_components_created() -> None:
        config = _FakeConfig(enabled=False)
        wiring = build_guardrail_wiring(config)

        assert not wiring.enabled
        assert wiring.installer is None
        assert wiring.audit is None
        assert wiring.confirmation_handoff is not None
        assert not wiring.confirmation_handoff.accepting

    @staticmethod
    def test_attach_guardrail_noop() -> None:
        config = _FakeConfig(enabled=False)
        wiring = build_guardrail_wiring(config)
        handler = _FakeHandler()

        attach_guardrail(handler, wiring)

        assert handler.installer is None

    @staticmethod
    def test_require_guardrail_orchestrator_noop() -> None:
        config = _FakeConfig(enabled=False)
        require_guardrail_orchestrator(config, _BareOrchestrator())

    @staticmethod
    def test_startup_log_message(caplog: pytest.LogCaptureFixture) -> None:
        config = _FakeConfig(enabled=False)
        with caplog.at_level(logging.INFO):
            build_guardrail_wiring(config)
        assert "护栏未启用" in caplog.text


# ---------------------------------------------------------------------------
# T36 补充：总开关真时组件存在性
# ---------------------------------------------------------------------------


class TestT36Enabled:
    """T36 补充：enabled 为真时全部创建。"""

    @staticmethod
    def test_all_components_created() -> None:
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)

        assert wiring.enabled
        assert wiring.installer is not None
        assert wiring.audit is not None
        assert wiring.confirmation_handoff is not None
        assert wiring.confirmation_handoff.accepting

    @staticmethod
    def test_attach_guardrail_calls_set_guardrail() -> None:
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)
        handler = _FakeHandler()

        attach_guardrail(handler, wiring)

        assert handler.installer is not None

    @staticmethod
    def test_attach_guardrail_missing_set_guardrail_raises() -> None:
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)
        handler = _BareHandler()

        with pytest.raises(ConfigError, match="set_guardrail"):
            attach_guardrail(handler, wiring)

    @staticmethod
    def test_deep_copy_separate_configs(monkeypatch) -> None:
        """rail 与 engine 各拿一份深拷贝（§4.5）。

        经装配点的三处构造入口观察——转换器的返回值、引擎实例、rail 的 `config`／`engine`
        形参——不读 rail 父类存放引擎的私有属性。「各拿一份深拷贝」= 引擎配置与**装配自己
        那次**转换的产物等值而不同一，rail 那份也不同一，且两份彼此不同一；交给 rail 的
        引擎就是装配建的那个。
        """
        converted: list = []
        engines: list = []
        rail_kwargs: list = []
        real_convert = guardrail_wiring.convert_guardrail_to_permission_config
        real_engine = guardrail_wiring.CapturingPermissionEngine
        real_rail = guardrail_wiring.GuardedPermissionRail

        def _convert(section: Any) -> Any:
            converted.append(real_convert(section))
            return converted[-1]

        def _engine(*args: Any, **kwargs: Any) -> Any:
            engines.append(real_engine(*args, **kwargs))
            return engines[-1]

        def _rail(*args: Any, **kwargs: Any) -> Any:
            rail_kwargs.append(kwargs)
            return real_rail(*args, **kwargs)

        monkeypatch.setattr(guardrail_wiring, "convert_guardrail_to_permission_config", _convert)
        monkeypatch.setattr(guardrail_wiring, "CapturingPermissionEngine", _engine)
        monkeypatch.setattr(guardrail_wiring, "GuardedPermissionRail", _rail)

        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)

        assert wiring.installer is not None
        assert (len(converted), len(engines), len(rail_kwargs)) == (1, 1, 1)
        original = converted[0]
        engine = engines[0]
        rail_config = rail_kwargs[0]["config"]
        assert rail_kwargs[0]["engine"] is engine, "交给 rail 的引擎不是装配建的那个"
        # 与独立转换一次的结果等值：转换产物本身没被装配改动。
        assert original == convert_guardrail_to_permission_config(config.guardrail)
        assert engine.config is not original
        assert engine.config == original
        assert rail_config is not original
        assert engine.config is not rail_config, "rail 与 engine 共用了同一份配置，不是各拿一份"


# ---------------------------------------------------------------------------
# T65：护栏启用但 REST 未注入任务存储
# ---------------------------------------------------------------------------


class TestT65NoTaskStore:
    """T65：护栏启用 + task_store_present=False → 启动失败。"""

    @staticmethod
    def test_raises_config_error() -> None:
        config = _FakeConfig(enabled=True)

        with pytest.raises(ConfigError, match="任务存储"):
            build_guardrail_wiring(config, task_store_present=False)

    @staticmethod
    def test_task_store_present_default_is_true() -> None:
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)
        assert wiring.enabled


# ---------------------------------------------------------------------------
# T95：require_guardrail_orchestrator 分支矩阵
# ---------------------------------------------------------------------------


class TestT95RequireGuardrail:
    """T95：生产边界校验。"""

    @staticmethod
    def test_enabled_and_orchestrator_true() -> None:
        config = _FakeConfig(enabled=True)
        orchestrator = _FakeOrchestrator(guardrail_enabled=True)
        require_guardrail_orchestrator(config, orchestrator)

    @staticmethod
    def test_enabled_and_orchestrator_false() -> None:
        config = _FakeConfig(enabled=True)
        orchestrator = _FakeOrchestrator(guardrail_enabled=False)
        with pytest.raises(ConfigError, match="guardrail_enabled 为假"):
            require_guardrail_orchestrator(config, orchestrator)

    @staticmethod
    def test_enabled_and_no_property() -> None:
        config = _FakeConfig(enabled=True)
        orchestrator = _BareOrchestrator()
        with pytest.raises(ConfigError, match="guardrail_enabled 属性"):
            require_guardrail_orchestrator(config, orchestrator)

    @staticmethod
    def test_disabled_no_check() -> None:
        config = _FakeConfig(enabled=False)
        require_guardrail_orchestrator(config, _BareOrchestrator())


# ---------------------------------------------------------------------------
# 生命周期：start/stop
# ---------------------------------------------------------------------------


class TestLifecycle:
    """start/stop 生命周期（§4.9.6 上下文干净）。"""

    @pytest.mark.asyncio
    async def test_start_creates_consumer(self) -> None:
        """start() 幂等创建消费者任务。"""
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)
        assert wiring.audit is not None

        assert wiring.audit.started is False

        await wiring.start()

        assert wiring.audit.started is True

        await wiring.start()

        await wiring.stop()

    @pytest.mark.asyncio
    async def test_stop_without_start(self) -> None:
        """stop() 在无 start 时也正常工作（惰性消费者）。"""
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)
        assert wiring.audit is not None

        await wiring.stop()

    @pytest.mark.asyncio
    async def test_start_raises_config_error_without_loop(self) -> None:
        """R2：wiring.start() 无事件环时抛 ConfigError（不静默降级）。

        monkeypatch audit.start 为 no-op（started 恒 False）→ wiring.start() 应抛。
        """
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)
        assert wiring.audit is not None

        # monkeypatch: audit.start 不创建消费者任务
        def _no_op_start():
            pass  # 不创建 consumer_task

        wiring.audit.start = _no_op_start

        with pytest.raises(ConfigError, match="无法在装配期创建消费者任务"):
            await wiring.start()


# ---------------------------------------------------------------------------
# 审计落地解析（§2.3.1 第 993 行三级：形参 > 扩展点 > 缺省落地）
# ---------------------------------------------------------------------------


class TestAuditSinkResolution:
    """审计落地解析：形参 > `extensions.guardrail_audit_sink.impl` > 缺省落地。

    **扩展点那一级必须经 `resolve_extension`**（§993 明写「护栏将是
    `resolve_extension` 的首个生产调用方」）：本组用具名 spy 钉住调用，不看
    「有没有取到值」——自己 dict 取值也能取到值，那样钉不住这条要求。
    """

    @staticmethod
    def test_param_overrides_all(monkeypatch) -> None:
        """形参优先级最高，且此时不去问扩展点。"""
        config = _FakeConfig(enabled=True)
        sink = RecordingAuditSink()
        asked: list[str] = []
        monkeypatch.setattr(
            guardrail_wiring, "resolve_extension", lambda *a, **k: asked.append(a[1]) or None
        )

        wiring = build_guardrail_wiring(config, audit_sink=sink)

        assert wiring.audit is not None
        _land_one_decision(wiring.audit)
        assert [r.decision.tool_call_id for r in sink.records] == ["call-sink"], (
            f"决策没有落到形参给的落地上：{sink.records}"
        )
        assert asked == [], f"形参已经给了落地，不该再去解析扩展点：{asked}"

    @staticmethod
    def test_extension_point_is_resolved_by_name(monkeypatch) -> None:
        """没有形参时经 `resolve_extension` 按扩展点名取实现。"""
        config = _FakeConfig(enabled=True)
        sink = RecordingAuditSink()
        asked: list[str] = []

        def _spy(cfg, point, **_kwargs):
            asked.append(point)
            return sink

        monkeypatch.setattr(guardrail_wiring, "resolve_extension", _spy)

        wiring = build_guardrail_wiring(config)

        assert wiring.audit is not None
        _land_one_decision(wiring.audit)
        assert [r.decision.tool_call_id for r in sink.records] == ["call-sink"], (
            f"决策没有落到扩展点解析出的落地上：{sink.records}"
        )
        assert asked == ["guardrail_audit_sink"], f"扩展点名不对：{asked}"

    @staticmethod
    def test_default_is_the_logging_sink(monkeypatch, caplog) -> None:
        """两级都没配 → 缺省落地（不是 None）。

        §1195 给缺省落地的理由：「与上游一致，保证未提供自有实现的智能体也能看见决策」。
        缺省成 None 时未配部署的审计不可见，与这条理由相反。判据就按这条理由看：
        投一条决策，缺省日志落地（`LoggingGuardrailAuditSink`）在设计字面的日志器上写出一行。
        """
        config = _FakeConfig(enabled=True)
        monkeypatch.setattr(guardrail_wiring, "resolve_extension", lambda *a, **k: None)
        caplog.set_level(logging.INFO, logger=_AUDIT_LOGGER)

        wiring = build_guardrail_wiring(config)

        assert wiring.audit is not None
        _land_one_decision(wiring.audit)
        landed = [
            r.getMessage()
            for r in caplog.records
            if r.name == _AUDIT_LOGGER and '"toolCallId": "call-sink"' in r.getMessage()
        ]
        assert len(landed) == 1, f"缺省落地不是日志落地：决策没有在 {_AUDIT_LOGGER} 上落成一行：{landed}"

    @staticmethod
    def test_a_configured_name_that_cannot_be_found_fails_at_assembly() -> None:
        """配置里写了实现名却解析不到 → 装配期失败，不静默回落到缺省落地。

        这条走**真** `resolve_extension`（不替它打桩）：`RuntimeConfig.extensions`
        指向一个仓里没有的实现名，装配就该当场抛，而不是让部署方以为自己配好了
        落地、实际一直在写缺省日志。
        """
        config = _FakeConfig(enabled=True)
        config.extensions = {
            "guardrail_audit_sink": ExtensionConfig(impl="不存在的实现"),
        }

        with pytest.raises(Exception) as caught:  # noqa: PT011 - 只关心「抛了」
            build_guardrail_wiring(config)

        assert "不存在的实现" in str(caught.value), f"错误没点名实现：{caught.value}"


# ---------------------------------------------------------------------------
# frozen dataclass
# ---------------------------------------------------------------------------


class TestFrozen:
    """GuardrailWiring 是 frozen dataclass。"""

    @staticmethod
    def test_cannot_modify() -> None:
        config = _FakeConfig(enabled=True)
        wiring = build_guardrail_wiring(config)

        with pytest.raises(AttributeError):
            wiring.enabled = False  # type: ignore[misc]
