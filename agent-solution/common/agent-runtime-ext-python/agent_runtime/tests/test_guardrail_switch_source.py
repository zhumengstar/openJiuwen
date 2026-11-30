# coding: utf-8

"""护栏总开关读的是 `RuntimeConfig.guardrail`，且真的从配置走到装配（Feat-DFX-003b §4.3/§6.2）。

**这组判据为 2026-10-22 的缺陷而写**：`guardrail_wiring` 此前读 `config.permissions`
（宿主侧另一个对象的段名），而 `RuntimeConfig` 没有这个属性——真加载器读出来的配置里
`dir()` 只有 `guardrail`，于是真实部署里护栏**永远**判定为未启用：引擎、分派器、缺省落地
不创建，rail 不安装，白名单不生效，审计一条不出。既有判据全部喂自造宿主壳（壳恰好把段
挂在 `permissions` 上，与实现一起错），没有一个从 YAML 走到装配，所以这处缺陷长期不可见。

**期望值只从详设取**：§2.3.2 第 1124 行（`GuardrailConfig` 挂在 `RuntimeConfig.guardrail`，
整段缺省即空、等同未启用）、§6.2 第 1188 行（`enabled` 缺省假）、§2.3.1 第 372 行
（`build_guardrail_wiring(config: RuntimeConfig, ...)`）。上游 Java 同源：
`GuardrailAutoConfiguration` 从绑定的 `guardrail.*` 属性构造（DP-5）。

**这组判据必须能红**：把开关读回 `config.permissions`，前两格与属性名钉格转红；忽略
`.enabled`，第二格转红。
"""
from __future__ import annotations

import asyncio
import os
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest

from agent_runtime.bootstrap.config.guardrail_wiring import (
    attach_guardrail,
    build_guardrail_wiring,
)
from agent_runtime.bootstrap.config.loader import (
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import GuardrailConfig, RuntimeConfig


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in list(os.environ):
        if name.startswith(("OPENJIUWEN__", "RUNTIME__")):
            monkeypatch.delenv(name)


def _load(tmp_path: Path, body: str) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(body, encoding="utf-8")
    return ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))


_ENABLED = """openjiuwen:
  service:
    guardrail:
      enabled: true
      defaults: allow
      allowed-tools: [execute_cmd]
"""

_DISABLED = """openjiuwen:
  service:
    guardrail:
      enabled: false
      defaults: allow
"""


def test_a_real_config_with_the_switch_on_builds_the_object_graph(tmp_path: Path) -> None:
    """真 YAML（`enabled: true`）→ 装配出引擎/分派器/rail，且护栏段真的被读到。

    修前这格必红：真 `RuntimeConfig` 没有 `permissions`，总开关恒假，`wiring.enabled`
    为 `False`、`installer`/`audit` 都是 `None`。
    """
    config = _load(tmp_path, _ENABLED)

    wiring = build_guardrail_wiring(config)

    assert wiring.enabled is True, "真配置开了总开关，装配却判成未启用"
    assert wiring.installer is not None, "没有安装器"
    assert wiring.audit is not None, "没有审计分派器"
    assert wiring.confirmation_handoff.accepting, "受理件不是启用态"


def test_a_real_config_with_the_switch_off_stays_inert(tmp_path: Path) -> None:
    """真 YAML（`enabled: false`）→ 组件全空，`attach_guardrail` 是空操作。"""
    config = _load(tmp_path, _DISABLED)

    wiring = build_guardrail_wiring(config)

    assert wiring.enabled is False
    assert wiring.installer is None
    assert wiring.audit is None

    class _Handler:
        def __init__(self) -> None:
            self.installer = None

        def set_guardrail(self, installer) -> None:  # noqa: ANN001
            self.installer = installer

    handler = _Handler()
    attach_guardrail(handler, wiring)
    assert handler.installer is None, "未启用时不该注入护栏"


def test_a_missing_section_means_disabled() -> None:
    """段缺省（`RuntimeConfig.guardrail` 为 `None`）＝未启用（§2.3.2 第 1124 行）。"""
    wiring = build_guardrail_wiring(RuntimeConfig())

    assert wiring.enabled is False, "没有护栏段却启用"
    assert wiring.installer is None
    assert wiring.audit is None


def test_the_real_config_whitelist_actually_rejects_an_outside_tool(tmp_path: Path) -> None:
    """真 YAML 的 `allowed-tools` 走到执行：清单外的工具经真 rail 的解析路径被拒。

    只断言「开关为真」或「钩子非空」不够——字段来源接错时开关照样为真、钩子照样在
    （空清单的钩子也存在，只是不限制任何工具），工具在清单外照样放行。所以这里跑行为。
    """
    config = _load(tmp_path, _ENABLED)
    wiring = build_guardrail_wiring(config)
    rail = wiring.installer.rail

    def _ctx(tool_call: Any) -> Any:
        return SimpleNamespace(
            inputs=SimpleNamespace(
                tool_call=tool_call,
                tool_name=tool_call.name,
                tool_args=tool_call.arguments,
            )
        )

    tool_call = SimpleNamespace(
        name="mcp_free_search", id="call-x", arguments={"q": "x"}, args={"q": "x"}
    )

    async def _run() -> Any:
        try:
            return await rail.resolve_interrupt(_ctx(tool_call), tool_call, None, None)
        finally:
            # 装配期建的审计分派器一并关掉：判据不留未关的后台资源。
            assert wiring.audit is not None
            await wiring.audit.close()

    decision = asyncio.run(_run())

    text = str(getattr(decision, "tool_result", ""))
    assert "is not in the allowed tools list" in text, (
        f"真配置里的白名单没有生效，清单外调用没被拒：{decision!r}"
    )


def test_the_switch_reads_the_guardrail_section_not_another_section() -> None:
    """属性名钉格：开关读的是 `config.guardrail`。

    反向赋值——`permissions` 段写「开」而 `guardrail` 段写「关」——必须判成未启用；
    反过来 `permissions` 写「关」而 `guardrail` 写「开」必须判成启用。两个方向都钉，
    因为只钉一个方向时「两段都读」也能蒙过去。
    """

    class _Other:
        enabled = True

    class _Host:
        permissions = _Other()  # 宿主侧另一个对象（DeepAgent 自己的权限段），与此开关无关
        guardrail = GuardrailConfig(enabled=False)

    assert build_guardrail_wiring(_Host()).enabled is False, (
        "读到了宿主侧 permissions 段：那一段不是本特性的开关"
    )

    class _Host2:
        permissions = type("_Off", (), {"enabled": False})()
        guardrail = GuardrailConfig(enabled=True)

    assert build_guardrail_wiring(_Host2()).enabled is True, (
        "config.guardrail.enabled 为真却没启用：开关没有读 guardrail 段"
    )


def test_a_real_config_reaches_a_real_entry(tmp_path: Path) -> None:
    """真入口一格：`create_rest_app` 收到开了护栏的真配置时，处理器被注入安装器。

    这一格是这个缺陷的漏因本身——没有任何东西从真入口走到装配，所以 wiring 读错属性
    也没人发现。只到 wiring 的判据重测不出这一类。
    """
    from agent_runtime.bootstrap.rest_app import create_rest_app  # noqa: PLC0415
    from agent_runtime.tests.doubles import ConformingHandler  # noqa: PLC0415

    class _Handler(ConformingHandler):
        agent_id = "stub"
        priority = 0

        def __init__(self) -> None:
            super().__init__()
            self.installer = None

        def set_guardrail(self, installer) -> None:  # noqa: ANN001
            self.installer = installer

        def is_healthy(self):  # noqa: ANN201
            return True

    config = _load(tmp_path, _ENABLED)
    handler = _Handler()

    # REST 入口在护栏启用而没有任务存储时抛 ConfigError（T65）；本判据只关心「走到装配」，
    # 所以显式给任务存储，让装配真的发生。
    app = create_rest_app(
        handler,
        config=config,
        task_store=object(),
    )

    assert app is not None
    assert handler.installer is not None, "真入口没有把护栏安装器注入处理器"
