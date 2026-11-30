# coding: utf-8

"""捕获型权限引擎判据（Feat-DFX-003b §4.5 / D5 / D11 / §12 的 T52 / T28）。

## 判什么

- **捕获（D5）**：`CapturingPermissionEngine.check_permission` 调父类后把
  `(归一工具名, PermissionResult)` 写进 ContextVar、原样返回；`captured_permission_result`
  读出、`clear_captured_permission_result` 清；并发双调用各自读各自记录（不串味）。
- **入口归一（D11）**：`execute_cmd` 归一为 `mcp_exec_command` 后命中引擎名规则（不归一
  则命令级规则对 execute_cmd 完全不生效）。
- **T52（属性判据）**：对一组 (config, tool, args)，捕获型引擎的 `permission` 与
  `matched_rule` 逐格等于父类对归一名判定（捕获不改判定）——「子类悄悄改判定」的唯一
  静态兜底。
- **T28（硬回执）**：转换器的产物喂真 `PermissionEngine`，断言 deny/ask/allow 与命中串、
  并断言 `validate_permission_product` 通过（启动期清单查作者配置、查不到产物，产物须
  自己过同一份校验）。

## 期望值来源

§4.5.5（失败关闭文本）、§4.5.7（命中串投影）、§4.3.4 转换映射、§4.3.5 shell 名展开；
T52/T28 出自 §12 判据表。父类判定真值由框架 `PermissionEngine` 直接给出（非我方断言）。
"""

from __future__ import annotations

import asyncio
from pathlib import Path

from openjiuwen.harness.security.core import PermissionEngine
from openjiuwen.harness.security.models import PermissionLevel

from agent_runtime.adapters.outbound.agentcore.guardrail.config_converter import (
    convert_guardrail_to_permission_config,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (
    CapturingPermissionEngine,
    captured_permission_result,
    clear_captured_permission_result,
    normalize_shell_tool_name,
)
from agent_runtime.bootstrap.config.runtime_config import (
    GuardrailConfig,
    GuardrailFileEntry,
    GuardrailRule,
)
from agent_runtime.tests.test_guardrail_config_converter import validate_permission_product


def _run(coro):
    return asyncio.run(coro)


def _deny_tool_config() -> dict:
    return {
        "enabled": True,
        "schema": "tiered_policy",
        "permission_mode": "normal",
        "tools": {"bash": "deny"},
        "defaults": {"*": "allow"},
    }


def _exec_rule_config() -> dict:
    return {
        "enabled": True,
        "schema": "tiered_policy",
        "permission_mode": "normal",
        "tools": {"mcp_exec_command": "ask"},
        "rules": [
            {"id": "no_rm_rf", "pattern": "re:^rm\\s+-rf", "action": "deny", "tools": ["mcp_exec_command"]}
        ],
        "defaults": {"*": "allow"},
    }


# ── 捕获（D5）────────────────────────────────────────────────


def test_capture_writes_and_returns_parent_result():
    async def run():
        engine = CapturingPermissionEngine(config=_exec_rule_config())
        result = await engine.check_permission("bash", {"command": "ls"})
        captured = captured_permission_result()
        assert captured is not None
        assert captured[0] == "bash"  # 归一后（bash 无别名）
        assert captured[1] is result  # 原样返回父类结果（同一对象）
        clear_captured_permission_result()
        assert captured_permission_result() is None

    _run(run())


def test_capture_normalizes_tool_name():
    async def run():
        engine = CapturingPermissionEngine(config=_exec_rule_config())
        await engine.check_permission("execute_cmd", {"command": "ls"})
        captured = captured_permission_result()
        assert captured is not None
        assert captured[0] == "mcp_exec_command"  # execute_cmd 归一

    _run(run())


def test_concurrent_double_call_no_cross():
    async def run():
        engine = CapturingPermissionEngine(config=_exec_rule_config())

        async def call1():
            await engine.check_permission("bash", {})
            return captured_permission_result()

        async def call2():
            await engine.check_permission("read_file", {})
            return captured_permission_result()

        c1, c2 = await asyncio.gather(call1(), call2())
        # ContextVar 是 task-local：各自读各自记录，不串味。
        assert c1[0] == "bash"
        assert c2[0] == "read_file"

    _run(run())


# ── 入口归一（D11）───────────────────────────────────────────


def test_entry_normalization_hits_engine_name_rule():
    # execute_cmd 归一为 mcp_exec_command 后命中引擎名规则（ask）；不归一则落 defaults(allow)。
    async def run():
        engine = CapturingPermissionEngine(config=_exec_rule_config())
        normalized_res = await engine.check_permission("execute_cmd", {"command": "ls"})
        bare_parent = PermissionEngine(config=_exec_rule_config())
        bare_res = await bare_parent.check_permission("execute_cmd", {"command": "ls"})
        assert normalized_res.permission == PermissionLevel.ASK  # 归一后命中 tools.mcp_exec_command
        assert bare_res.permission == PermissionLevel.ALLOW  # 父类不认 execute_cmd，落 defaults

    _run(run())


# ── T52：捕获型引擎逐格等于父类（捕获不改判定）────────────────


def test_t52_capturing_engine_matches_parent_cell_by_cell():
    configs = [
        _deny_tool_config(),
        _exec_rule_config(),
        {"enabled": True, "schema": "tiered_policy", "permission_mode": "normal"},
        {"enabled": False, "schema": "tiered_policy"},
    ]
    tools = ["bash", "execute_cmd", "mcp_exec_command", "read_file", "create_terminal"]
    args_list = [{}, {"command": "ls"}, {"command": "rm -rf /x"}, {"path": "/etc/ssl"}]
    for config in configs:
        for tool in tools:
            for args in args_list:
                cap = CapturingPermissionEngine(config=config)
                parent = PermissionEngine(config=config)
                cap_res = _run(cap.check_permission(tool, dict(args)))
                parent_res = _run(parent.check_permission(normalize_shell_tool_name(tool), dict(args)))
                assert cap_res.permission == parent_res.permission, (
                    f"permission 不一致: config={config} tool={tool} args={args} "
                    f"cap={cap_res.permission} parent={parent_res.permission}"
                )
                assert cap_res.matched_rule == parent_res.matched_rule, (
                    f"matched_rule 不一致: config={config} tool={tool} args={args} "
                    f"cap={cap_res.matched_rule!r} parent={parent_res.matched_rule!r}"
                )


# ── T28：转换器产物喂真引擎（M3a 硬回执）──────────────────────


def test_t28_product_runs_on_real_engine():
    # 真实作者配置：一条 deny 规则、一条 ask 工具级、一条工作区外 read:deny 的文件护栏。
    author = GuardrailConfig(
        enabled=True,
        defaults="allow",
        tools={"mcp_exec_command": "ask"},
        rules={"no_rm_rf": GuardrailRule(pattern="re:^rm\\s+-rf", action="deny", tools=("mcp_exec_command",))},
        file_guard={"secrets": GuardrailFileEntry(path="/etc/ssl", read="deny", write="deny")},
        workspace_root="/workspace",
    )
    product = convert_guardrail_to_permission_config(author)
    # 产物自校验：无残留引擎不认的别名。
    validate_permission_product(product)

    engine = PermissionEngine(config=product, workspace_root=Path("/workspace"))

    async def check(tool, args):
        return await engine.check_permission(tool, args)

    # deny 规则：rm -rf 命中。
    rm = _run(check("mcp_exec_command", {"command": "rm -rf /x"}))
    assert rm.permission == PermissionLevel.DENY
    assert "no_rm_rf" in (rm.matched_rule or "")
    # ask 工具级：普通命令命中。
    ls = _run(check("mcp_exec_command", {"command": "ls"}))
    assert ls.permission == PermissionLevel.ASK
    # allow 默认：非 shell 工具落 defaults.*。
    lf = _run(check("read_file", {"path": "/etc/ssl"}))
    assert lf.permission == PermissionLevel.DENY  # 文件护栏 read:deny（工作区外 /etc/ssl）
    # 工作区内文件走 defaults(allow)。
    inner = _run(check("read_file", {"path": "/workspace/data.txt"}))
    assert inner.permission == PermissionLevel.ALLOW
