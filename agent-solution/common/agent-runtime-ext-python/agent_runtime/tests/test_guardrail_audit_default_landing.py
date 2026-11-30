# coding: utf-8

"""审计的缺省落地与记录组装（Feat-DFX-003b §2.3.1 第 345/353/993 行、§7.2、§12.2 的 T73 行）。

**期望值只从详设取**：
- §2.3.1 第 345 行：`on_decision` 同步、在回调任务内**读身份 → 组
  `RuntimeGuardrailAuditRecord` → 入队**；身份读不到则五个归属字段取空串、`degraded`
  列全部五个记录键名。
- 第 353 行：`LoggingGuardrailAuditSink`——一条记录一行 JSON（键驼峰），INFO 级，
  不含工具参数明文。
- 第 993 行：落地解析顺序 `audit_sink` 形参 > `extensions.guardrail_audit_sink.impl`
  > 缺省落地，且扩展点那一级经 `resolve_extension`。
- §7.2 第 1260 行：记录字段逐项与示例（该示例正是「请求不带租户头、不带 `clientRef`、
  全链路追踪未启用」的**全降级**情形，本文件按其结构断言）。
- §4.5.4 禁止项：缺省落地**不得**写出工具参数明文。

**这组判据必须能红**：把 `on_decision` 改回「直接把裸决策转给落地」（记录组装退化成转发）
时，字段集与降级两格转红；缺省落地回退成 `None` 时缺省两格转红；驼峰转换去掉时字段名格转红。
"""
from __future__ import annotations

import asyncio
import json
import logging
from typing import Any

import pytest

from agent_runtime.adapters.guardrail_identity import (
    GuardrailIdentity,
    guardrail_identity_of,
    open_guardrail_identity_scope,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.audit_dispatcher import (
    LOGGING_SINK_LOGGER_NAME,
    GuardrailAuditDispatcher,
    LoggingGuardrailAuditSink,
)
from agent_runtime.ports.guardrail import GuardrailDecision, GuardrailDecisionKind


def _decision(
    kind: GuardrailDecisionKind = GuardrailDecisionKind.ASK,
    *,
    tool_name: str = "bash",
    call_id: str = "call-1",
    matched_rule: str = "tools.bash",
    origin: str = "evaluation",
) -> GuardrailDecision:
    return GuardrailDecision(
        kind=kind,
        tool_name=tool_name,
        tool_call_id=call_id,
        matched_rule=matched_rule,
        timestamp_ms=1729500000000,
        origin=origin,
    )


class _CollectingSink:
    """落地替身：收记录，不做别的事。"""

    def __init__(self) -> None:
        self.records: list = []

    async def write(self, record) -> None:
        self.records.append(record)


def _drive(dispatcher: GuardrailAuditDispatcher, decisions: list[GuardrailDecision]) -> None:
    """在**有事件环**的上下文里驱动：身份载体是 per-task 的 contextvar，须在同一任务内绑定。"""

    async def _run() -> None:
        for decision in decisions:
            dispatcher.on_decision(decision)
        await dispatcher.close()

    asyncio.run(_run())


# ── 记录组装（§2.3.1 第 345 行） ─────────────────────────────────────────


def test_record_carries_the_bound_identity() -> None:
    """入口绑定了身份 → 记录带这六个字段，降级标记取身份自己的。"""
    identity = GuardrailIdentity(
        tenant_id="tenant-1",
        trace_id="trace-1",
        task_id="task-1",
        runtime_id="runtime-1",
        client_ref="client-1",
        conversation_id="conv-1",
        degraded=(),
    )
    sink = _CollectingSink()
    dispatcher = GuardrailAuditDispatcher(
        sink=sink, identity_provider=lambda: identity
    )

    _drive(dispatcher, [_decision()])

    assert len(sink.records) == 1, f"一条决策应落地一条记录，实际 {len(sink.records)}"
    record = sink.records[0]
    assert record.decision.kind is GuardrailDecisionKind.ASK
    assert (record.tenant_id, record.trace_id, record.task_id) == ("tenant-1", "trace-1", "task-1")
    assert (record.runtime_id, record.client_ref, record.conversation_id) == (
        "runtime-1",
        "client-1",
        "conv-1",
    )
    assert record.degraded == ()


def test_record_degrades_instead_of_being_dropped_when_identity_is_unreadable() -> None:
    """读不到身份 → 记录照旧产生，五个归属字段为空串、`degraded` 列全部五个记录键名。

    「没有身份就没有证据链」：整条丢弃比留一条降级记录更糟——丢了就查不到「哪个请求
    的审计缺身份」。
    """
    sink = _CollectingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, identity_provider=lambda: None)

    _drive(dispatcher, [_decision()])

    assert len(sink.records) == 1, "身份读不到也不该丢记录"
    record = sink.records[0]
    assert (record.tenant_id, record.trace_id, record.task_id) == ("", "", "")
    assert (record.runtime_id, record.client_ref, record.conversation_id) == ("", "", "")
    assert record.degraded == (
        "tenant_id",
        "trace_id",
        "task_id",
        "runtime_id",
        "client_ref",
    ), f"降级标记不对：{record.degraded}"


def test_identity_provider_failure_degrades_the_same_way() -> None:
    """身份读取**抛异常**按「读不到」处置：记录降级、不丢，也不拖住工具调用。"""

    def _explode() -> GuardrailIdentity:
        raise RuntimeError("context lost")

    sink = _CollectingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, identity_provider=_explode)

    _drive(dispatcher, [_decision()])

    assert len(sink.records) == 1
    assert sink.records[0].degraded == (
        "tenant_id",
        "trace_id",
        "task_id",
        "runtime_id",
        "client_ref",
    )


@pytest.fixture
def _session_is_conv_9(monkeypatch):
    """把「当前回调所在会话」钉到 conv-9（真实会话要在框架循环里才有）。

    只替换会话标识的取法这一处接缝：缺省身份口「按会话查登记表」这条链路其余部分
    全是真的（登记表、查表、降级），不是拿一个假身份喂进去。
    """
    from agent_runtime.adapters import guardrail_identity as module

    monkeypatch.setattr(module, "_session_id_of_current_task", lambda: "conv-9")


def test_default_identity_provider_reads_the_entry_binding(_session_is_conv_9) -> None:
    """缺省身份口读的就是入口按会话登记的那份身份（§4.8.1）：登记了就带上，不另接一套。"""
    identity = GuardrailIdentity(
        tenant_id="t-entry",
        trace_id="",
        task_id="task-9",
        runtime_id="rt-entry",
        client_ref="unknown",
        conversation_id="conv-9",
        degraded=("trace_id", "client_ref"),
    )
    sink = _CollectingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink)

    async def _run() -> None:
        # 身份按会话标识登记（§4.8.1）：`identity_provider` 缺省取的就是这张表。
        scope = open_guardrail_identity_scope(identity)
        try:
            dispatcher.on_decision(_decision())
            await dispatcher.close()
            assert guardrail_identity_of("conv-9") is identity
        finally:
            scope.close()

    asyncio.run(_run())

    assert len(sink.records) == 1
    record = sink.records[0]
    assert record.task_id == "task-9", f"缺省身份口没读入口绑定：{record}"
    assert record.degraded == ("trace_id", "client_ref")


# ── 缺省落地（§2.3.1 第 353 行、§7.2） ────────────────────────────────


def _one_line(caplog, decision: GuardrailDecision, *, identity=None) -> dict[str, Any]:  # noqa: ANN001
    """跑一条决策并取回落地的日志行，解成 JSON 返回。"""
    sink = LoggingGuardrailAuditSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, identity_provider=lambda: identity)
    caplog.set_level(logging.INFO, logger=LOGGING_SINK_LOGGER_NAME)
    _drive(dispatcher, [decision])
    lines = [
        r.getMessage() for r in caplog.records if r.name == LOGGING_SINK_LOGGER_NAME
    ]
    assert len(lines) == 1, f"一条记录应落一行，实际 {len(lines)} 行：{lines}"
    return json.loads(lines[0])


def test_default_landing_writes_one_json_object_per_record(caplog) -> None:
    """字段集逐项：§7.2 示例的键全在、值为驼峰键名、`degraded` 元素也转驼峰。"""
    payload = _one_line(caplog, _decision(), identity=None)

    assert payload["decision"] == "ask"
    assert payload["origin"] == "evaluation"
    assert payload["toolName"] == "bash"
    assert payload["toolCallId"] == "call-1"
    assert payload["matchedRule"] == "tools.bash"
    assert payload["timestampMs"] == 1729500000000
    # 全降级情形（§1260 示例）：三个带默认值的字段 + 空 traceId。
    assert payload["degraded"] == ["tenantId", "traceId", "taskId", "runtimeId", "clientRef"], (
        f"degraded 元素没转驼峰：{payload['degraded']}"
    )
    assert set(payload) == {
        "decision",
        "origin",
        "toolName",
        "toolCallId",
        "matchedRule",
        "timestampMs",
        "tenantId",
        "traceId",
        "taskId",
        "runtimeId",
        "clientRef",
        "conversationId",
        "degraded",
    }, f"字段集与 §1260 示例不一致：{sorted(payload)}"


def test_default_landing_uses_the_design_logger_name(caplog) -> None:
    """日志器名是设计字面 `agent_runtime.guardrail.audit`，不是模块名。

    部署方按这个名字配级别与去向；改成 `__name__` 等于让既有配置失效。

    **看落地那一行真正出在哪个日志器上**（缺省构造、不传日志器名），不读落地件的内部
    字段：只把设计字面那个日志器调到 INFO，落地若改用别的日志器名，那个日志器仍是缺省
    WARNING 级，INFO 行根本不会产生，本例转红。
    """
    assert LOGGING_SINK_LOGGER_NAME == "agent_runtime.guardrail.audit"
    caplog.set_level(logging.INFO, logger="agent_runtime.guardrail.audit")
    dispatcher = GuardrailAuditDispatcher(
        sink=LoggingGuardrailAuditSink(), identity_provider=lambda: None
    )

    _drive(dispatcher, [_decision()])

    landed = [
        (r.name, r.levelno)
        for r in caplog.records
        if '"toolCallId": "call-1"' in r.getMessage()
    ]
    assert landed == [("agent_runtime.guardrail.audit", logging.INFO)], (
        f"缺省落地那一行不在设计字面的日志器上（或不是 INFO 级）：{landed}"
    )


def test_default_landing_never_writes_tool_arguments(caplog) -> None:
    """§4.5.4 禁止项：那一行不含工具参数明文。

    决策对象里本来就没有参数；这条判据防的是「为了让记录更详细，把工具入参也拼进来」。
    """
    payload = _one_line(caplog, _decision(), identity=None)
    rendered = json.dumps(payload, ensure_ascii=False)
    for forbidden in ("command", "arguments", "args", "query", "input"):
        assert forbidden not in payload, f"落地行出现了参数类字段 {forbidden}：{rendered}"


@pytest.mark.parametrize(
    ("kind", "expected"),
    [
        (GuardrailDecisionKind.ALLOW, "allow"),
        (GuardrailDecisionKind.DENY, "deny"),
        (GuardrailDecisionKind.SHORT_CIRCUIT_DENY, "short_circuit_deny"),
        (GuardrailDecisionKind.ASK, "ask"),
        (GuardrailDecisionKind.ERROR_DENY, "error_deny"),
    ],
)
def test_default_landing_covers_all_five_decision_kinds(caplog, kind, expected) -> None:
    """五类决策各落一行、`decision` 取枚举值（§4.5.5 的 `error_deny` 也在内）。"""
    payload = _one_line(caplog, _decision(kind), identity=None)
    assert payload["decision"] == expected, payload

# ── T55：消费侧身份三级降级（§4.8.1，照上游 Java 降级不拒绝）────────────────


def _identity_with(**overrides):
    """直接构造身份（不走 `build_guardrail_identity`，它会把空租户降成 default）。

    T55 第二格要的正是「载体在、租户空」这种入口漏绑形态，构造函数造不出来。
    """
    fields = {
        "tenant_id": "tenant-t55",
        "trace_id": "trace-t55",
        "task_id": "task-t55",
        "runtime_id": "runtime-t55",
        "client_ref": "client-t55",
        "conversation_id": "conv-t55",
        "degraded": (),
    }
    fields.update(overrides)
    return GuardrailIdentity(**fields)


def _record_of(identity) -> tuple:
    """跑一条决策取回落地记录（返回 (记录, 决策类别)）。"""
    sink = _CollectingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, identity_provider=lambda: identity)
    _drive(dispatcher, [_decision(GuardrailDecisionKind.DENY)])
    assert len(sink.records) == 1, f"期望一条记录，实得 {len(sink.records)}"
    return sink.records[0]


def test_t55_missing_carrier_degrades_all_five_and_keeps_the_decision() -> None:
    """载体缺失：五字段取空串、`degraded` 列全部五个记录键名，判定照常（不拒绝）。"""
    record = _record_of(None)

    assert record.tenant_id == ""
    assert record.trace_id == ""
    assert record.task_id == ""
    assert record.runtime_id == ""
    assert record.client_ref == ""
    assert set(record.degraded) == {
        "tenant_id",
        "trace_id",
        "task_id",
        "runtime_id",
        "client_ref",
    }
    # 判定照常：记录里仍是那条决策本身（降级只影响归属字段）。
    assert record.decision.kind is GuardrailDecisionKind.DENY
    assert record.decision.tool_name == "bash"


def test_t55_blank_tenant_is_recorded_blank_and_marked() -> None:
    """载体在、租户空（入口漏绑）：该字段取空串并列入 `degraded`，其余字段照旧。"""
    record = _record_of(_identity_with(tenant_id=""))

    assert record.tenant_id == ""
    assert "tenant_id" in record.degraded
    assert record.task_id == "task-t55"
    assert record.runtime_id == "runtime-t55"
    assert "task_id" not in record.degraded
    assert record.decision.kind is GuardrailDecisionKind.DENY


def test_t55_entry_missing_tenant_is_visible_in_the_record() -> None:
    """入口漏绑租户的可达形态：身份构造把它降成 `default` 并把键名记进降级清单。

    这一格与上面「直接构造空租户身份」不同：那是造不出来的态（构造器不会留空），
    而真实漏绑走的就是这条路。要求的是**看得出来**——静默落成 `default` 而不标记，
    就等于把不同租户的审计串到同一处。
    """
    from agent_runtime.adapters.guardrail_identity import build_guardrail_identity

    identity = build_guardrail_identity(
        tenant_id="", task_id="task-t55-3", conversation_id="conv-t55-3"
    )
    assert identity.tenant_id == "default", (
        f"漏绑租户的既定形态变了：{identity.tenant_id!r}（本判据按构造器现状钉住）"
    )
    assert "tenant_id" in identity.degraded, "漏绑租户没有被标记，记录里看不出来"

    record = _record_of(identity)
    assert record.tenant_id == "default"
    assert "tenant_id" in record.degraded


def test_t55_blank_trace_only_does_not_fail() -> None:
    """仅 `trace_id` 为空：判定照常、记录里 `trace_id` 为空（E7、E10）。"""
    record = _record_of(_identity_with(trace_id=""))

    assert record.trace_id == ""
    assert record.tenant_id == "tenant-t55"
    assert record.task_id == "task-t55"
    # `trace_id` 允许为空，这是设计的常态而非入口漏绑：它仍按「该键留空」进 `degraded`
    # （既有契约：留空的记录键名列进 `degraded`），但判定与其余字段不受影响。
    assert "trace_id" in record.degraded
    assert record.decision.kind is GuardrailDecisionKind.DENY
