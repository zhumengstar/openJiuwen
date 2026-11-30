# coding: utf-8

"""``ports/guardrail.py`` 的护栏端口与纯常量（Feat-DFX-003b，M1）。

覆盖：决策/审计数据型字段齐全、决策种类枚举取值、shell 名常量集合、确认动作
常量、中断种类常量。期望值取自详设 §2.3/§4.3.5/§4.5.6，不由实现推出。
"""
from __future__ import annotations

import dataclasses

import pytest

from agent_runtime.ports.guardrail import (
    ENGINE_SHELL_NAMES,
    GUARDRAIL_CONFIRM_ACTIONS,
    INTERRUPT_KIND_TOOL_PERMISSION_ASK,
    SHELL_TOOL_NAMES,
    GuardrailAuditListener,
    GuardrailAuditSink,
    GuardrailDecision,
    GuardrailDecisionKind,
    ResumeConfirmation,
    RuntimeGuardrailAuditRecord,
)


def test_decision_kind_values_are_contract_strings():
    # §4.5.6：决策种类取值（error_deny 是 Python 独有）。
    assert GuardrailDecisionKind.ALLOW.value == "allow"
    assert GuardrailDecisionKind.DENY.value == "deny"
    assert GuardrailDecisionKind.SHORT_CIRCUIT_DENY.value == "short_circuit_deny"
    assert GuardrailDecisionKind.ASK.value == "ask"
    assert GuardrailDecisionKind.ERROR_DENY.value == "error_deny"
    # 上游 Java 没有 error_deny 这一格（上游异常留到回调框架吞掉）。
    assert "error_deny" not in {
        "allow",
        "deny",
        "short_circuit_deny",
        "ask",
    }


def test_decision_record_fields_are_complete():
    # §4.5.6：决策摘要六字段（tool_call_id 是同一次调用的关联键）。
    decision = GuardrailDecision(
        kind=GuardrailDecisionKind.ASK,
        tool_name="bash",
        tool_call_id="call-1",
        matched_rule="tiered_policy:rules:deny:rules[no_rm]",
        timestamp_ms=1_700_000_000_000,
        origin="evaluation",
    )
    assert decision.kind is GuardrailDecisionKind.ASK
    assert decision.tool_name == "bash"
    assert decision.tool_call_id == "call-1"
    assert decision.matched_rule.endswith("rules[no_rm]")
    assert decision.timestamp_ms > 0
    assert decision.origin == "evaluation"
    # 冻结：字段不可变。
    # 此前写成 try/assert False/except Exception：AssertionError 也被 except 吞掉，恒过。
    with pytest.raises(dataclasses.FrozenInstanceError):
        decision.tool_name = "other"  # type: ignore[misc]


def test_audit_record_fields_are_complete():
    # §4.8.1：审计记录 = 决策 + 五归属字段 + 会话标识 + 降级标记。
    decision = GuardrailDecision(
        kind=GuardrailDecisionKind.ERROR_DENY,
        tool_name="bash",
        tool_call_id="call-2",
        matched_rule="",
        timestamp_ms=1,
        origin="evaluation",
    )
    record = RuntimeGuardrailAuditRecord(
        decision=decision,
        tenant_id="default",
        trace_id="",
        task_id="task-1",
        runtime_id="rt-1",
        client_ref="unknown",
        conversation_id="conv-1",
        degraded=("tenant_id", "trace_id", "client_ref"),
    )
    assert record.decision.kind is GuardrailDecisionKind.ERROR_DENY
    assert record.tenant_id == "default"
    assert record.trace_id == ""
    assert record.task_id == "task-1"
    assert record.runtime_id == "rt-1"
    assert record.client_ref == "unknown"
    assert record.conversation_id == "conv-1"
    assert record.degraded == ("tenant_id", "trace_id", "client_ref")


def test_listener_and_sink_are_protocols():
    # 监听/落地是 Protocol（运行时可查），字段缺失不报错。
    assert isinstance(GuardrailAuditListener, type)
    assert isinstance(GuardrailAuditSink, type)
    # ResumeConfirmation 三字段（归一后只含这三项，§4.6.3）。
    conf = ResumeConfirmation(approved=True, feedback="", cancel=False)
    assert conf.approved is True
    assert conf.feedback == ""
    assert conf.cancel is False


def test_shell_tool_names_are_the_five_author_facing_names():
    # §4.3.5：作者面五个 shell 名的单一归属；引擎只认三个。
    assert SHELL_TOOL_NAMES == {
        "bash",
        "exec_command",
        "execute_cmd",
        "mcp_exec_command",
        "create_terminal",
    }
    assert ENGINE_SHELL_NAMES == {"bash", "mcp_exec_command", "create_terminal"}
    # 引擎的三个名字是作者面五个的真子集（展开目标）。
    assert ENGINE_SHELL_NAMES.issubset(SHELL_TOOL_NAMES)


def test_confirm_actions_are_the_three_and_are_stable():
    # §4.5.7/§4.6.3：确认动作集合（allow/reject/cancel），单一常量。
    assert GUARDRAIL_CONFIRM_ACTIONS == ("allow", "reject", "cancel")
    assert INTERRUPT_KIND_TOOL_PERMISSION_ASK == "tool_permission_ask"
