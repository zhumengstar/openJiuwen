# coding: utf-8

"""工具参数归一：确认载荷成形不得因参数形态而抛（Feat-DFX-003b §4.5.7）。

## 它锁的是什么

框架给的工具参数是 **JSON 字符串**（`ToolCall.arguments` 在 agent-core 的模型输出里就是
文本），而上游 Java 的 `getArguments()` 恒是 Map。按映射直接取键在这里会抛
`AttributeError: 'str' object has no attribute 'get'`；抛出点在确认中断的成形处
（`GuardedPermissionRail.resolve_interrupt` → `build_guardrail_ask`），而它的调用方是
框架回调：`openjiuwen/core/runner/callback/framework.py` **吞掉回调异常、只记一条 ERROR**。
后果不是「这次确认失败」，而是 **ask 决策被静默丢弃、工具照常执行**——权限门 fail-open。

## 期望值从哪来

`command_summary` 的取值次序与空白判断照详设 §4.5.7：`command`、其次 `cmd`，非空白即其
`str()`；两者都没有取参数映射的文本表示（**该文本形不作契约、不钉逐字值**，Python 的
`str(dict)` 与上游 `{k=v}` 不同）。裸串参数是 Python 侧补形（上游不存在此形态）：整串当作
`command`，因为那是引擎实际匹配、用户实际同意的同一段文本。
"""

from __future__ import annotations

import json
from typing import Any

from agent_runtime.adapters.outbound.agentcore.guardrail.ask_shape import (
    build_guardrail_ask,
    tool_args_of,
)


def _summary(raw: Any) -> str:
    return build_guardrail_ask(tool_args_of(raw), "tools.bash")["command_summary"]


def test_a_json_string_argument_yields_the_command_it_names() -> None:
    """JSON 串里带 `command` → 摘要就是命令原文。

    怎样才会失败：不解析字符串、直接当映射取键——真循环里就是那条 AttributeError。
    """
    assert _summary(json.dumps({"command": "rm -rf /x"})) == "rm -rf /x"


def test_a_json_string_argument_without_command_falls_back_to_the_mapping_text() -> None:
    """JSON 串里没有 `command`/`cmd` → 取参数映射的文本表示（**不钉逐字形**）。

    判据只要求：不抛、且文本里含键与值。逐字形在设计里明写作非契约
    （Python `str(dict)` 与上游 `{k=v}` 不同），钉死它等于把实现细节升成契约。
    """
    summary = _summary(json.dumps({"query": "ls -l"}))
    assert "query" in summary and "ls -l" in summary, summary


def test_a_bare_string_argument_is_treated_as_the_command() -> None:
    """裸串参数（工具只有一个位置参数时框架给的形态）→ 整串就是命令。

    怎样才会失败：裸串被当成「解不出来的 JSON」丢成空映射——客户端看到的确认内容是空的，
    而它要同意的正是这一串。
    """
    assert _summary("ls -l") == "ls -l"
    assert _summary(b"id") == "id"


def test_non_mapping_non_string_arguments_do_not_raise() -> None:
    """数组、数字、None、空白串 → 摘要为空串，不抛。

    怎样才会失败：归一漏一种形态——这条路任何残留异常都会被框架吞成 fail-open。
    """
    for raw in ([1, 2], 5, True, None, "   ", b"\xff"):
        assert _summary(raw) == "", raw


def test_a_json_string_that_parses_to_a_non_mapping_yields_an_empty_summary() -> None:
    """能解析成 JSON、但结果不是映射（数组、数字、null）→ 摘要为空串。

    怎样才会失败：解析成功后不判类型、把整个串当命令——那么 `"[1,2]"` 会变成命令原文，
    客户端在确认框里读到一段谁也没执行过的 JSON。
    """
    for raw in ("[1, 2]", "5", "null", '"ls"'):
        assert _summary(raw) == "", raw
