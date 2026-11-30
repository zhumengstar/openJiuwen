# coding: utf-8

"""M3b-3 联合冒烟：真框架上 installer + dispatcher + rail 全链（进程内，不起容器、不调网关）。

## 判什么

1. **装配生效**（T37 全链）：installer 安装后，rail 在真 DeepAgent 上可枚举。
2. **放行全链**（§4.4/§4.5）：模型调 execute_cmd → rail 捕获 → 引擎判定 → 工具执行 →
   模型第二轮看到工具结果 → sink 收到一条 origin="evaluation" 的审计。
3. **拒绝全链**（§4.5.7）：规则 deny → 工具不执行 → 模型仍答完（不终止 Task）。

参考 test_remote_delegation_rail_real_framework.py 的模式：真 DeepAgent + _ScriptedModel
（set_llm 注入，不连网络）。
"""
from __future__ import annotations

import asyncio
import uuid

import pytest

pytest.importorskip("openjiuwen")


from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402


def _run_one_round(handler: AgentCoreHandler, text: str = "执行命令") -> list[QueryChunk]:
    async def _run() -> list[QueryChunk]:
        request = ServeRequest.of_text(text, conversation_id=f"conv-{uuid.uuid4().hex[:8]}")
        return [chunk async for chunk in handler.stream_query(request)]

    return asyncio.run(_run())


# ───────────────────────────── M3b-3a 探路 ─────────────────────────────


def test_m3b3b_pin_builtin_rules_yaml_missing() -> None:
    """钉格：框架 wheel 缺 harness/resources/builtin_rules.yaml（上游打包缺陷）。

    缺文件时 tiered policy 的内置规则为空，无法覆盖配置。安全后果：内置 deny 规则
    （如 rm 命令）全部失效，defaults.*: allow 下直接放行。
    框架补上文件后此测试转红，提醒重审 shell 工具的安全行为。

    强制 ask 的函数：evaluate_tiered_policy（openjiuwen/harness/security/tiered_policy.py:533）
    builtin rules 路径解析：_resolve_builtin_rules_yaml_path（同文件 :76）
    预期路径：openjiuwen/harness/resources/builtin_rules.yaml
    影响：缺文件时 shell 工具的内置规则（如 rm 命令 deny）不生效，安全降级。
    """
    import asyncio as _asyncio

    from openjiuwen.harness.security.core import PermissionEngine
    from openjiuwen.harness.security.tiered_policy import (
        _package_builtin_rules_path,
        get_builtin_security_rules,
    )

    # 用框架自身路径解析器（不硬编码 venv 路径）。
    resolved = _package_builtin_rules_path()
    assert not resolved.exists(), (
        f"builtin_rules.yaml 已存在（{resolved}），tiered policy 内置规则可能已变，"
        f"本钉格测试需重审 shell 工具安全行为"
    )

    # 内置规则应为空（文件缺失）。
    rules = get_builtin_security_rules()
    assert len(rules) == 0, (
        f"builtin_rules.yaml 缺失时内置规则应为空，实际 {len(rules)} 条"
    )

    # 安全后果：rm 命令在 defaults=allow 下直接放行（内置 deny 失效）。
    async def _check_rm() -> str:
        engine = PermissionEngine(config={"enabled": True, "defaults": {"*": "allow"}})
        result = await engine.check_permission(
            tool_name="mcp_exec_command", tool_args={"command": "rm -rf /tmp/x"},
        )
        return str(result.permission)

    permission = _asyncio.run(_check_rm())
    assert "ALLOW" in permission.upper(), (
        f"builtin_rules.yaml 缺失时 rm 命令应被 defaults.*: allow 放行（内置 deny 失效），"
        f"实际 {permission}——安全降级确认"
    )
