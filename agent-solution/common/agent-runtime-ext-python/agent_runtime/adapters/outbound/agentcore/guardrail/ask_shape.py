# coding: utf-8

"""确认载荷成形与命中规则投影（Feat-DFX-003b，§4.5.7，纯函数、无框架类型）。

引擎把命中串（``|`` 分隔的各段）交给本模块投影成客户端能读的确认载荷：

- ``project_matched_rules`` 把命中串拆成「规则命中」与「文件护栏命中」两列，
  每格带标识、来源、原文；
- ``risk_hint_of`` 按命中来源分级（内置/命令规则/文件护栏任一为 ``high``，
  否则 ``medium``）；
- ``build_guardrail_ask`` 组装六字段确认载荷（``command_summary``、
  ``matched_rules``、``file_guard_hits``、``decision``、``risk_hint``、
  ``actions``）；
- ``ask_message`` 给不接 SDK 的通用客户端的兜底描述（只点名工具，不含风险
  等级与内部规则标识）。

本模块是纯函数，不 import agent-core 与协议库——投影规则与上游
（``GuardrailPermissionRail`` 的命中规则投影）逐项一致，期望值取自上游投影
表、不由实现推出（T54 钉住）。
"""
from __future__ import annotations

import json
import re
from typing import Any, Mapping, Tuple

from agent_runtime.ports.guardrail import GUARDRAIL_CONFIRM_ACTIONS

#: 命中段里的方括号组：``rules[a]+rules[b]`` 各出一格，标识取括号内文本整体
#: （不再按 ``+`` 拆，规则标识本身含 ``+`` 时才不会拆错，§4.5.7）。
_BRACKET_RE = re.compile(r"\[([^\]]+)\]")


def _is_blank(value: object) -> bool:
    """``None`` 或全空白视为「未给」（命令摘要的空白判断照上游，常规空白）。"""
    if value is None:
        return True
    if isinstance(value, str):
        return value.strip() == ""
    return False


def _source_of(segment: str) -> str:
    """一个非文件护栏命中段的来源（按前缀判，§4.5.7 的来源前缀表）。"""
    if segment.startswith("tools."):
        return "tool"
    if segment.startswith("tiered_policy:defaults") or segment.startswith(
        "tiered_policy:fallback"
    ):
        return "default"
    if segment.startswith("tiered_policy:builtin"):
        return "builtin"
    if segment.startswith("tiered_policy:rules"):
        return "command_rule"
    if segment.startswith("tiered_policy:shell_ast") or segment.startswith(
        "tiered_policy:shell_subcommands"
    ):
        return "shell_analysis"
    return "other"


def _tool_name_of(segment: str) -> str:
    """无方括号的 ``tools.<名>`` / ``tools.<名>.*`` 命中段取工具名（§4.5.7）。"""
    name = segment[len("tools."):]
    if name.endswith(".*"):
        name = name[: -len(".*")]
    return name


def project_matched_rules(
    matched: str,
) -> Tuple[list[dict[str, str]], list[dict[str, str]]]:
    """引擎命中串 →（规则命中 ``[{id, source, raw}]``、文件护栏命中 ``[{path, match, raw}]``）。

    规则（§4.5.7）：命中串以 ``|`` 分隔；以 ``file_guard`` 开头的段归文件护栏
    命中，其余归规则命中。规则命中的来源按前缀判；标识取方括号内文本（每个方
    括号组各出一格）；无方括号的 ``tools.<名>`` 与 ``tools.<名>.*`` 取工具名，
    其余无括号的命中串标识取空串（来源字段仍表明决策出处）。``raw`` 取该命中
    段原文。空命中串返回两个空列表。
    """
    rule_hits: list[dict[str, str]] = []
    file_guard_hits: list[dict[str, str]] = []
    if not matched:
        return rule_hits, file_guard_hits

    for raw_segment in matched.split("|"):
        segment = raw_segment.strip()
        if not segment:
            continue
        if segment.startswith("file_guard"):
            rest = segment[len("file_guard"):]
            if rest.startswith(":"):
                rest = rest[1:]
            match_name, _, path = rest.partition(":")
            file_guard_hits.append(
                {"path": path, "match": match_name, "raw": segment}
            )
            continue
        source = _source_of(segment)
        brackets = _BRACKET_RE.findall(segment)
        if brackets:
            for rule_id in brackets:
                rule_hits.append({"id": rule_id, "source": source, "raw": segment})
        elif segment.startswith("tools."):
            rule_hits.append(
                {"id": _tool_name_of(segment), "source": "tool", "raw": segment}
            )
        else:
            rule_hits.append({"id": "", "source": source, "raw": segment})
    return rule_hits, file_guard_hits


def risk_hint_of(matched: str) -> str:
    """``"high"`` 或 ``"medium"``（§4.5.7）。

    命中串里有内置规则、命令规则或文件护栏任一时为 ``high``，否则 ``medium``。
    """
    if not matched:
        return "medium"
    for raw_segment in matched.split("|"):
        segment = raw_segment.strip()
        if not segment:
            continue
        if segment.startswith("file_guard"):
            return "high"
        if _source_of(segment) in ("builtin", "command_rule"):
            return "high"
    return "medium"


def tool_args_of(raw_arguments: Any) -> dict[str, Any]:
    """把框架给的「工具调用参数」归一成映射（§4.5.7 的归一步骤）。**任何输入都不抛**。

    形参收的是**参数值本身**（`ToolCall.arguments` 的值），不是 `ToolCall` 对象；
    调用方自己取属性再交给它。

    框架的 `ToolCall.arguments` 是**JSON 字符串**，而上游 Java 的 `toolCall.getArguments()`
    恒是 Map。不归一就在这里抛出，而抛出的位置最坏：`resolve_interrupt` 的调用方是框架回调，
    `callback/framework.py` **吞掉回调异常、只记一条 ERROR 日志**，于是确认中断不成立、
    ask 决策被静默丢弃，工具照常执行（权限门 fail-open）。形态与栈见 §4.5.7 与 T44。

    归一规则（全函数，逐条都有落点）：
    - 映射：原样返回（拷贝一份，调用方改写不外溢）；
    - 字符串或字节：先按 JSON 解析，得映射即用；解不出映射时**把整串当作 `command`**
      ——工具只有一个位置参数时框架给的就是裸串，而那正是引擎匹配、用户点头的同一段文本；
    - 其余（列表、数字、布尔、None）：空映射（摘要为空串）。

    **兜底的字典文本形不作契约**：`_command_summary` 对非空映射取 `str(dict)`，
    Python 与上游 Java 的 `toString()`（`{k=v}`）不同，详设明写不钉逐字值。沿革见台账 NAR-0226。
    """
    if isinstance(raw_arguments, Mapping):
        return dict(raw_arguments)
    raw: Any = None
    if isinstance(raw_arguments, (bytes, bytearray)):
        try:
            raw = bytes(raw_arguments).decode("utf-8")
        except UnicodeDecodeError:
            return {}
    elif isinstance(raw_arguments, str):
        raw = raw_arguments
    if raw is None:
        return {}
    try:
        parsed = json.loads(raw)
    except (ValueError, TypeError):
        # 不是 JSON：裸串当命令原文（详见上面第二条）。
        return {"command": raw} if raw.strip() else {}
    if isinstance(parsed, Mapping):
        return dict(parsed)
    # 解析成功但不是映射（数组、标量）：摘要无从取，按「参数为空」处理。
    return {}


def _command_summary(tool_args: Mapping[str, Any]) -> str:
    """``command``（其次 ``cmd``）非空白即用其 ``str()`` 原样；都没有取参数映射
    的文本表示；参数为空则空串（§4.5.7，取键次序与空白判断照上游）。"""
    command = tool_args.get("command")
    if not _is_blank(command):
        return str(command)
    cmd = tool_args.get("cmd")
    if not _is_blank(cmd):
        return str(cmd)
    if not tool_args:
        return ""
    return str(tool_args)


def build_guardrail_ask(tool_args: Mapping[str, Any], matched: str) -> dict[str, Any]:
    """六字段确认载荷（§4.5.7）：构造期齐全，不存在缺失。

    ``decision`` 恒 ``"ask"``（确认只在请求确认时产生）；``risk_hint`` 按命中
    来源分级；``actions`` 恒为确认动作集合（与受理件校验同一常量）；命中串为
    空时两个列表为空、``risk_hint`` 为 ``medium``。
    """
    rule_hits, file_guard_hits = project_matched_rules(matched)
    return {
        "command_summary": _command_summary(tool_args),
        "matched_rules": rule_hits,
        "file_guard_hits": file_guard_hits,
        "decision": "ask",
        "risk_hint": risk_hint_of(matched),
        "actions": list(GUARDRAIL_CONFIRM_ACTIONS),
    }


def ask_message(tool_name: str) -> str:
    """
    给不接 SDK 的通用客户端的兜底描述（§4.5.7）：只点名工具，不含风险等级与内部规则标识。
    """
    return f"工具 {tool_name} 请求确认"


__all__ = [
    "tool_args_of",
    "ask_message",
    "build_guardrail_ask",
    "project_matched_rules",
    "risk_hint_of",
]
