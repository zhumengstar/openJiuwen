# coding: utf-8

"""``guardrail/ask_shape.py`` 的命中规则投影与确认载荷成形（Feat-DFX-003b，M1，§4.5.7）。

覆盖 T54（投影规则、来源前缀、风险分级、动作集合）与 T48 的「确认载荷成形」
纯产物（六字段、风险分级、动作集合、命中规则投影）；路由时序（引擎触发时机）
留给 M3a 的 rail。期望值取自上游投影表与详设 §4.5.7，不由实现推出。
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.agentcore.guardrail.ask_shape import (
    ask_message,
    build_guardrail_ask,
    project_matched_rules,
    risk_hint_of,
)


def test_rule_hit_projects_bracket_group_ids():
    # §4.5.7：方括号内文本整体作标识；rules[a]+rules[b] 得 a、b 两条。
    rule_hits, file_hits = project_matched_rules(
        "tiered_policy:rules:deny:rules[no_rm]"
    )
    assert file_hits == []
    assert rule_hits == [
        {"id": "no_rm", "source": "command_rule", "raw": "tiered_policy:rules:deny:rules[no_rm]"}
    ]
    rule_hits, _ = project_matched_rules("tiered_policy:rules:deny:rules[a]+rules[b]")
    assert [h["id"] for h in rule_hits] == ["a", "b"]
    assert all(h["source"] == "command_rule" for h in rule_hits)
    # raw 取命中段原文（两格同一段原文）。
    assert rule_hits[0]["raw"] == rule_hits[1]["raw"] == "tiered_policy:rules:deny:rules[a]+rules[b]"


def test_tool_name_hit_uses_tool_name_as_id():
    # §4.5.7：无方括号的 tools.<名> 与 tools.<名>.* 取工具名。
    rule_hits, _ = project_matched_rules("tools.bash")
    assert rule_hits == [{"id": "bash", "source": "tool", "raw": "tools.bash"}]
    rule_hits, _ = project_matched_rules("tools.mcp_exec_command.*")
    assert rule_hits == [
        {"id": "mcp_exec_command", "source": "tool", "raw": "tools.mcp_exec_command.*"}
    ]


def test_file_guard_hit_is_split_by_match_and_path():
    # §4.5.7：file_guard:<匹配方式>:<路径>，路径含冒号时取首冒号后的整段。
    _, file_hits = project_matched_rules("file_guard:prefix:/etc/shadow")
    assert file_hits == [{"path": "/etc/shadow", "match": "prefix", "raw": "file_guard:prefix:/etc/shadow"}]
    _, file_hits = project_matched_rules("file_guard:exact:/a/b:c/x")
    assert file_hits[0]["path"] == "/a/b:c/x"
    assert file_hits[0]["match"] == "exact"


def test_source_prefix_mapping():
    # §4.5.7：来源前缀表逐项。
    def source_of(matched):
        rule_hits, _ = project_matched_rules(matched)
        return rule_hits[0]["source"] if rule_hits else None

    assert source_of("tools.bash") == "tool"
    assert source_of("tiered_policy:defaults:deny") == "default"
    assert source_of("tiered_policy:fallback:deny") == "default"
    assert source_of("tiered_policy:builtin:deny:br") == "builtin"
    assert source_of("tiered_policy:rules:deny:rules[x]") == "command_rule"
    assert source_of("tiered_policy:shell_ast:deny:s") == "shell_analysis"
    assert source_of("tiered_policy:shell_subcommands:deny:s") == "shell_analysis"
    # 未知前缀 → other（来源字段仍表明出处，标识空串）。
    rule_hits, _ = project_matched_rules("some_unknown_prefix:hit")
    assert rule_hits == [{"id": "", "source": "other", "raw": "some_unknown_prefix:hit"}]


def test_multi_segment_split_by_pipe():
    # 命中串以 | 分隔：文件护栏段归文件护栏，其余归规则命中。
    # 设计依据（详设 §4.5.7 L879）：「无方括号的 tools.<名> 与 tools.<名>.* 取工具名；
    # 其余无括号的命中串标识取空串」——builtin 段无方括号且非 tools. → 标识空串
    # （来源字段 builtin 仍表明出处）；「其余 other」为来源前缀表最后一档。
    rule_hits, file_hits = project_matched_rules(
        "tiered_policy:builtin:deny:br|file_guard:prefix:/etc/passwd|tools.bash"
    )
    assert [h["id"] for h in rule_hits] == ["", "bash"]
    assert [h["source"] for h in rule_hits] == ["builtin", "tool"]
    assert file_hits == [
        {"path": "/etc/passwd", "match": "prefix", "raw": "file_guard:prefix:/etc/passwd"}
    ]


def test_file_guard_startswith_edge_cases():
    # 详设 §4.5.7「以 file_guard 开头的段归文件护栏命中」：startswith("file_guard")
    # 会吃进非标准段（file_guard_x、裸 file_guard），按设计归文件护栏命中并优雅拆
    # （字段空）。标准段照常。
    _, file_hits = project_matched_rules("file_guard_x")
    assert file_hits == [{"path": "", "match": "_x", "raw": "file_guard_x"}]
    _, file_hits = project_matched_rules("file_guard")
    assert file_hits == [{"path": "", "match": "", "raw": "file_guard"}]
    _, file_hits = project_matched_rules("file_guard:exact:/a")
    assert file_hits == [{"path": "/a", "match": "exact", "raw": "file_guard:exact:/a"}]


def test_empty_matched_returns_two_empty_lists():
    rule_hits, file_hits = project_matched_rules("")
    assert rule_hits == [] and file_hits == []


def test_risk_hint_is_high_for_builtin_command_rule_or_file_guard():
    assert risk_hint_of("tiered_policy:rules:deny:rules[x]") == "high"
    assert risk_hint_of("tiered_policy:builtin:deny:br") == "high"
    assert risk_hint_of("file_guard:prefix:/etc/shadow") == "high"
    # 只含 tool/default/shell_analysis/other → medium。
    assert risk_hint_of("tools.bash") == "medium"
    assert risk_hint_of("tiered_policy:defaults:deny") == "medium"
    assert risk_hint_of("tiered_policy:shell_ast:deny:s") == "medium"
    assert risk_hint_of("some_unknown_prefix:hit") == "medium"
    assert risk_hint_of("") == "medium"
    # 多段里有一个 high 源即 high。
    assert risk_hint_of("tools.bash|file_guard:prefix:/x") == "high"


def test_build_guardrail_ask_is_six_fields_always_complete():
    # §4.5.7：构造期齐全；decision 恒 ask；actions 恒三动作；risk 按来源分级。
    payload = build_guardrail_ask(
        {"command": "rm -rf /tmp/x"},
        "tiered_policy:rules:deny:rules[no_rm]|file_guard:prefix:/etc/shadow",
    )
    assert set(payload) == {
        "command_summary",
        "matched_rules",
        "file_guard_hits",
        "decision",
        "risk_hint",
        "actions",
    }
    assert payload["decision"] == "ask"
    assert payload["actions"] == ["allow", "reject", "cancel"]
    assert payload["risk_hint"] == "high"
    assert payload["command_summary"] == "rm -rf /tmp/x"
    assert payload["matched_rules"] == [
        {"id": "no_rm", "source": "command_rule", "raw": "tiered_policy:rules:deny:rules[no_rm]"}
    ]
    assert payload["file_guard_hits"] == [
        {"path": "/etc/shadow", "match": "prefix", "raw": "file_guard:prefix:/etc/shadow"}
    ]


def test_build_guardrail_ask_empty_matched_is_medium_with_empty_lists():
    payload = build_guardrail_ask({"command": "ls"}, "")
    assert payload["matched_rules"] == []
    assert payload["file_guard_hits"] == []
    assert payload["risk_hint"] == "medium"


def test_command_summary_key_order_command_then_cmd():
    # §4.5.7：command 优先，其次 cmd，取值非空白即用 str() 原样。
    payload = build_guardrail_ask({"command": "echo hi", "cmd": "ignored"}, "tools.bash")
    assert payload["command_summary"] == "echo hi"
    payload = build_guardrail_ask({"command": "  ", "cmd": "echo cmd"}, "tools.bash")
    assert payload["command_summary"] == "echo cmd"
    # command 是非字符串（数字）→ 取 str()。
    payload = build_guardrail_ask({"command": 42}, "tools.bash")
    assert payload["command_summary"] == "42"


def test_command_summary_falls_back_to_args_repr_then_empty():
    # 两者都没有 → 参数映射的文本表示；参数为空 → 空串。
    payload = build_guardrail_ask({"other": "x"}, "tools.bash")
    assert "other" in payload["command_summary"]  # str(dict) 形 {'other': 'x'}
    payload = build_guardrail_ask({}, "tools.bash")
    assert payload["command_summary"] == ""


def test_ask_message_names_tool_only():
    # §4.5.7：只点名工具，不含风险等级与内部规则标识。
    message = ask_message("bash")
    assert "bash" in message
    assert "high" not in message and "medium" not in message
    assert "tiered_policy" not in message and "file_guard" not in message
