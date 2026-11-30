# coding: utf-8

"""两层配置文件的合并语义（Feat-DFX-003b §6 / §12.2 的 T29 行）。

**期望值只从详设取**（T29 行）：「两层配置文件 → 映射逐键合并，`allowed-tools` 整体替换；
高层把低层的拒绝改为放行时按合并结果放行、不告警；低层 `ask` 高层 `deny` 合并为 `deny`」；
§6.2 的合并口径是「映射逐键合并，**列表整体替换**」。

**为什么要把警告也算进来**：启动警告（T30）读的是**合并后**的规则集，不是任何单层。
只断言合并产物会漏掉一整类缺陷——「合并对了、但警告按低层算」，那会让部署方为一条已经
被高层放行的规则收到告警，或反过来漏掉真正生效的宽拒绝。故本文件后两组判据用合并结果
驱动 `build_guardrail_wiring`，断言告警按合并结果产生（两个方向各一格）。

**这组判据必须能红**：把映射合并改成列表整体替换（或反过来），前两组转红；警告改用低层
规则计算，后两组转红。
"""
from __future__ import annotations

import logging
import os
from pathlib import Path

import pytest

from agent_runtime.bootstrap.config import guardrail_wiring
from agent_runtime.bootstrap.config.loader import (
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.tests.doubles import RecordingAuditSink

PREFIX = "护栏启动警告："


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    """加载器始终读环境变量：清掉同名前缀，判据只认本条写下的两个文件来源。"""
    for name in list(os.environ):
        if name.startswith(("OPENJIUWEN__", "RUNTIME__")):
            monkeypatch.delenv(name)


def _write(tmp_path: Path, name: str, body: str) -> str:
    path = tmp_path / name
    path.write_text("openjiuwen:\n  service:\n    guardrail:\n" + body, encoding="utf-8")
    return str(path)


def _load(tmp_path: Path, low: str, high: str) -> RuntimeConfig:
    """低优先级在先、高优先级在后（加载器按 sources 顺序合并，后者覆盖前者）。"""
    return ConfigLoader().load(
        RuntimeConfig,
        sources=(
            ConfigSource(SourceKind.FILE, _write(tmp_path, "low.yaml", low)),
            ConfigSource(SourceKind.FILE, _write(tmp_path, "high.yaml", high)),
        ),
    )


class _HostConfig:
    """宿主侧配置壳：`build_guardrail_wiring` 只读它的 `guardrail` 段（真字段名）。"""

    def __init__(self, guardrail) -> None:  # noqa: ANN001
        self.guardrail = guardrail


def _wiring(guardrail, monkeypatch):  # noqa: ANN001, ANN202
    """用合并结果驱动装配，返回告警记录（两条框架探测桩成「正常」以隔离旁证）。"""
    from agent_runtime.adapters.outbound.agentcore.guardrail import startup_warnings

    monkeypatch.setattr(startup_warnings, "builtin_rule_count", lambda: 5)
    monkeypatch.setattr(startup_warnings, "parse_backend_available", lambda: True)
    guardrail_wiring.build_guardrail_wiring(_HostConfig(guardrail), audit_sink=RecordingAuditSink())


def _wildcard_warnings(caplog) -> list[str]:  # noqa: ANN001
    return [
        r.getMessage()
        for r in caplog.records
        if r.levelno == logging.WARNING and "deny 规则含通配符" in r.getMessage()
    ]


# ── 合并语义 ────────────────────────────────────────────────────────────────


def test_rules_merge_key_by_key(tmp_path: Path) -> None:
    """映射逐键合并：两层各写一条规则，合并后两条都在。"""
    low = (
        "      rules:\n"
        "        no_rm:\n"
        "          pattern: rm -rf\n"
        "          action: deny\n"
        "          tools: [execute_cmd]\n"
    )
    high = (
        "      rules:\n"
        "        no_touch:\n"
        "          pattern: touch *\n"
        "          action: ask\n"
        "          tools: [execute_cmd]\n"
    )

    config = _load(tmp_path, low, high)

    assert config.guardrail is not None
    assert set(config.guardrail.rules) == {"no_rm", "no_touch"}, (
        f"映射没有逐键合并：{sorted(config.guardrail.rules)}"
    )


def test_allowed_tools_is_replaced_wholesale(tmp_path: Path) -> None:
    """列表整体替换：高层写白名单即整体替换低层的清单（不是逐项叠加）。"""
    low = "      allowed-tools: [read_file, write_file]\n"
    high = "      allowed-tools: [read_file]\n"

    config = _load(tmp_path, low, high)

    assert config.guardrail is not None
    assert tuple(config.guardrail.allowed_tools) == ("read_file",), (
        f"白名单没有被整体替换：{config.guardrail.allowed_tools}"
    )


def test_high_layer_turning_deny_into_allow_takes_effect(tmp_path: Path) -> None:
    """高层把低层的拒绝改为放行：按合并结果放行（同一规则的其它字段由低层带下来）。"""
    low = (
        "      rules:\n"
        "        no_rm:\n"
        "          pattern: rm -rf\n"
        "          action: deny\n"
        "          tools: [execute_cmd]\n"
    )
    high = (
        "      rules:\n"
        "        no_rm:\n"
        "          action: allow\n"
    )

    config = _load(tmp_path, low, high)

    assert config.guardrail is not None
    rule = config.guardrail.rules["no_rm"]
    assert rule.action == "allow", f"高层没能把拒绝改成放行：{rule.action}"
    assert rule.pattern == "rm -rf", f"低层带来的模式串丢了：{rule.pattern}"
    assert tuple(rule.tools) == ("execute_cmd",), f"低层带来的工具清单丢了：{rule.tools}"


def test_low_ask_and_high_deny_merge_to_deny(tmp_path: Path) -> None:
    """低层 `ask`、高层 `deny` → 合并为 `deny`（高层胜出）。"""
    low = (
        "      rules:\n"
        "        shell_write:\n"
        "          pattern: echo *\n"
        "          action: ask\n"
        "          tools: [execute_cmd]\n"
    )
    high = (
        "      rules:\n"
        "        shell_write:\n"
        "          action: deny\n"
    )

    config = _load(tmp_path, low, high)

    assert config.guardrail is not None
    assert config.guardrail.rules["shell_write"].action == "deny"


# ── 跨层：启动警告按合并后的规则集计算 ─────────────────────────────────────


def test_a_wildcard_deny_relaxed_by_the_high_layer_is_not_warned(
    tmp_path: Path, monkeypatch, caplog
) -> None:
    """低层 `deny` 含通配符、高层改 `allow` → 按合并结果放行，**不告警**。

    若告警按低层规则计算，部署方会为一条已被放行的规则收到告警——这正是「合并对了、
    警告算错层」的形态。
    """
    low = (
        "      enabled: true\n"
        "      rules:\n"
        "        no_rm:\n"
        "          pattern: rm *\n"
        "          action: deny\n"
        "          tools: [execute_cmd]\n"
    )
    high = (
        "      rules:\n"
        "        no_rm:\n"
        "          action: allow\n"
    )
    caplog.set_level(logging.INFO)
    config = _load(tmp_path, low, high)

    _wiring(config.guardrail, monkeypatch)

    assert _wildcard_warnings(caplog) == [], (
        f"已被高层放行的规则仍被告警：{_wildcard_warnings(caplog)}"
    )


def test_a_wildcard_deny_that_survives_the_merge_is_still_warned(
    tmp_path: Path, monkeypatch, caplog
) -> None:
    """对照格：合并后仍是含通配符的 `deny` → 照旧告警，并且点名规则标识。"""
    low = (
        "      enabled: true\n"
        "      rules:\n"
        "        no_rm:\n"
        "          pattern: rm *\n"
        "          action: deny\n"
        "          tools: [execute_cmd]\n"
    )
    high = (
        "      rules:\n"
        "        no_rm:\n"
        "          pattern: rm -f *\n"
    )
    caplog.set_level(logging.INFO)
    config = _load(tmp_path, low, high)

    _wiring(config.guardrail, monkeypatch)

    warnings = _wildcard_warnings(caplog)
    assert len(warnings) == 1, f"合并后仍生效的通配符 deny 应告警一次：{warnings}"
    assert "no_rm" in warnings[0], warnings[0]
    assert warnings[0].startswith(PREFIX), warnings[0]
