# coding: utf-8

"""护栏配置转换器判据（Feat-DFX-003b §4.3.4 转换映射 + §4.3.5 shell 名展开）。

## 判什么

`convert_guardrail_to_permission_config` 把作者面 `GuardrailConfig` 转成 agent-core
的权限配置结构。本组钉住转换映射的每一行：`defaults` 标量 → `{"*": 级别}`（不写
不放键）、`tools` 映射展开为引擎名（同引擎名多别名取最严）、`rules` 映射 → 列表
（保声明顺序、含 `id`）、`file-guard` 标签丢弃（`path` 随条目带走、缺 `read`／`write`
取作者 `defaults`）、`allowed-tools` 不进引擎、固定补齐 `schema`／`permission_mode`／
`approval_overrides`，以及产物自校验（残留引擎不认的 shell 别名须被查出）。

## 期望值来源

§4.3.4 转换映射表（逐行）；§4.3.5 shell 工具名展开（5 作者名 → 3 引擎名、取最严
`deny > ask > allow`）；F4「规则里引擎不认的名字整条被静默跳过」。
"""

from __future__ import annotations

from typing import Any, Mapping

import pytest

from agent_runtime.adapters.outbound.agentcore.guardrail.config_converter import (
    convert_guardrail_to_permission_config,
    expand_shell_names,
)
from agent_runtime.bootstrap.config.runtime_config import (
    GuardrailConfig,
    GuardrailFileEntry,
    GuardrailRule,
)
from agent_runtime.ports.guardrail import ENGINE_SHELL_NAMES, SHELL_TOOL_NAMES


def validate_permission_product(product: Mapping[str, Any]) -> None:
    """产物自校验：转换器产物须与作者配置过同一份校验（§4.3.5，T28 对产物跑真引擎）。

    启动期清单（F1–F9）查的是作者写的配置、查不到转换器产物；本件补查产物里
    `rules.*.tools` 与 `tools` 键不得残留引擎不认的 shell 别名（`exec_command`／
    `execute_cmd`）——一旦有，整条规则因「工具类别不一致」被静默跳过。
    完整判据是 T28（对产物跑真引擎）。**生产装配不调用它**：作者面 shell 名统一展开为引擎名、
    非 shell 名在加载期被 F4 拒掉，合法配置的产物按构造不会残留别名，本件只是用例里的不变量断言；
    DFX-003 与上游 `EngineConfigTranslator` 都不校验产物。2026-10-25 从 `config_converter.py` 移来。
    """
    engine_names = set(ENGINE_SHELL_NAMES)
    for name in (product.get("tools") or {}):
        if name in SHELL_TOOL_NAMES and name not in engine_names:
            raise ValueError(f"产物 tools 残留引擎不认的 shell 别名：{name!r}")
    for rule in product.get("rules") or []:
        for name in rule.get("tools") or []:
            if name in SHELL_TOOL_NAMES and name not in engine_names:
                raise ValueError(
                    f"产物规则 {rule.get('id')!r} 的 tools 残留引擎不认的 shell 别名：{name!r}"
                )


def _cfg(**kw) -> GuardrailConfig:
    return GuardrailConfig(**kw)


# ── T21：defaults 标量 → {"*": 级别}；不写不放键 ──────────────


def test_defaults_scalar_becomes_star_key():
    product = convert_guardrail_to_permission_config(_cfg(defaults="deny"))
    assert product["defaults"] == {"*": "deny"}


def test_defaults_absent_omits_key():
    product = convert_guardrail_to_permission_config(_cfg())
    assert "defaults" not in product  # 不写回落兜底请求确认，引擎不读 defaults 键


# ── T22/T23：tools 映射展开为引擎名、同引擎名取最严 ───────────


def test_tools_shell_alias_expanded_to_engine_name():
    # 任一 shell 名（含 runtime 别名 execute_cmd）展开为引擎认得的全部三个 shell 名（详设 §4.3.5）。
    product = convert_guardrail_to_permission_config(_cfg(tools={"execute_cmd": "deny"}))
    assert product["tools"] == {"bash": "deny", "create_terminal": "deny", "mcp_exec_command": "deny"}
    assert "execute_cmd" not in product["tools"]


def test_tools_same_engine_name_strictest_wins():
    # exec_command=allow 与 execute_cmd=deny 都展开到全部引擎 shell 名 → 各取最严 deny。
    product = convert_guardrail_to_permission_config(
        _cfg(tools={"exec_command": "allow", "execute_cmd": "deny"})
    )
    assert product["tools"] == {"bash": "deny", "create_terminal": "deny", "mcp_exec_command": "deny"}


def test_tools_bash_expands_to_all_engine_shell_names():
    # `tools.bash` 对 LLM 实际用的任何 shell 名都生效（检视 RD3-5：一对一时 execute_cmd 放行 rm -rf）。
    product = convert_guardrail_to_permission_config(_cfg(tools={"bash": "ask"}))
    assert product["tools"] == {"bash": "ask", "create_terminal": "ask", "mcp_exec_command": "ask"}


# ── T26：固定补齐字段 ─────────────────────────────────────────


def test_fixed_engine_fields_present():
    product = convert_guardrail_to_permission_config(_cfg())
    assert product["enabled"] is True
    assert product["schema"] == "tiered_policy"
    assert product["permission_mode"] == "normal"
    assert product["approval_overrides"] == []


# ── T25：allowed-tools 不进引擎（走场景钩子）──────────────────


def test_allowed_tools_not_in_engine_product():
    product = convert_guardrail_to_permission_config(_cfg(allowed_tools=("bash",)))
    assert "allowed_tools" not in product and "allowed-tools" not in product
    assert "allowedTools" not in product


# ── T27：rules 映射 → 列表（保声明顺序、含 id）────────────────


def test_rules_mapping_to_list_preserves_declaration_order():
    rules = {
        "first": GuardrailRule(pattern="re:^rm", action="deny", tools=("bash",)),
        "second": GuardrailRule(pattern="re:^sudo", action="ask", tools=("execute_cmd",)),
    }
    product = convert_guardrail_to_permission_config(_cfg(rules=rules))
    # 映射插入序 = 声明序；元素含 id、pattern、action、展开后的 tools。
    assert [r["id"] for r in product["rules"]] == ["first", "second"]
    # 任一 shell 名展开为引擎全部 shell 名（次序固定）。
    assert product["rules"][0]["tools"] == ["bash", "create_terminal", "mcp_exec_command"]
    assert product["rules"][1]["tools"] == ["bash", "create_terminal", "mcp_exec_command"]


def test_rules_empty_omits_key():
    product = convert_guardrail_to_permission_config(_cfg())
    assert "rules" not in product


# ── T24：file-guard 标签丢弃、path 带走、缺 read/write 取 defaults ──


def test_file_guard_label_dropped_path_carried():
    fg = {"secrets": GuardrailFileEntry(path="/etc/ssl", read="deny", write="deny")}
    product = convert_guardrail_to_permission_config(_cfg(file_guard=fg, workspace_root="/w"))
    paths = product["file_guard"]["paths"]
    assert paths == [{"path": "/etc/ssl", "read": "deny", "write": "deny"}]
    # 标签 "secrets" 不进产物。
    assert "secrets" not in str(paths)


def test_file_guard_missing_axes_fill_author_defaults():
    fg = {"s": GuardrailFileEntry(path="/data")}  # read/write 留空
    product = convert_guardrail_to_permission_config(
        _cfg(file_guard=fg, workspace_root="/w", defaults="deny")
    )
    path = product["file_guard"]["paths"][0]
    assert path["read"] == "deny" and path["write"] == "deny"  # 取作者 defaults
    # exec 轴不暴露为作者面字段，取作者 defaults。
    assert product["file_guard"]["defaults"] == {"read": "deny", "write": "deny", "exec": "deny"}


def test_file_guard_missing_axes_fill_ask_when_no_defaults():
    fg = {"s": GuardrailFileEntry(path="/data")}
    product = convert_guardrail_to_permission_config(_cfg(file_guard=fg, workspace_root="/w"))
    assert product["file_guard"]["paths"][0]["read"] == "ask"
    assert product["file_guard"]["defaults"] == {"read": "ask", "write": "ask", "exec": "ask"}


def test_file_guard_absent_omits_key():
    product = convert_guardrail_to_permission_config(_cfg())
    assert "file_guard" not in product


# ── shell 名展开函数（§4.3.5）────────────────────────────────


def test_expand_shell_names_dedup_and_order():
    # 任一 shell 名展开为引擎全部 shell 名；去重；非 shell 名原样保留在原位。
    assert expand_shell_names(("execute_cmd", "bash", "exec_command")) == (
        "bash",
        "create_terminal",
        "mcp_exec_command",
    )
    assert expand_shell_names(("read_file", "bash")) == (
        "read_file",
        "bash",
        "create_terminal",
        "mcp_exec_command",
    )


# ── 产物自校验（§4.3.5；T28 对产物跑真引擎的前置静态查）────────


def test_validate_product_catches_residual_alias_in_tools():
    with pytest.raises(ValueError, match="tools 残留"):
        validate_permission_product({"tools": {"execute_cmd": "deny"}})


def test_validate_product_catches_residual_alias_in_rules():
    with pytest.raises(ValueError, match="tools 残留"):
        validate_permission_product(
            {"rules": [{"id": "r", "tools": ["exec_command"]}]}
        )


def test_validate_product_passes_on_clean_product():
    # 真实转换器产物应通过自校验（无残留别名）。
    rules = {"r": GuardrailRule(pattern="re:^rm", action="deny", tools=("bash", "execute_cmd"))}
    product = convert_guardrail_to_permission_config(_cfg(tools={"execute_cmd": "deny"}, rules=rules))
    validate_permission_product(product)  # 不抛即通过
