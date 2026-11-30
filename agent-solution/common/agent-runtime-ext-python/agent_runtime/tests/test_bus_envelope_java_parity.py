# coding: utf-8

"""信封校验与上游 Java 逐条对齐的判据：每条规则的原因码、多处不合法时的先后、畸形输入不逸出裸异常。

**期望值来源**：上游 `agent-solution` `origin/common` 的 `agent-service-bus-consumer`：
`BusEnvelopeValidator.validate` 的十条判定与先后、`RuntimeBusEventConsumer.invalidEnvelope` 的投影分流、
`BrokerDeliveryLoop.tick`（确定性拒绝一律提交、不退回）；权威 Feat-Func-017 第 2.6.1 节错误表。
不取自被测代码。

**上游已删的三条不判**：请求侧 `schemaVersion` 校验（ISSUE-160）、metadata 大小上限（ISSUE-161）、
`payloadContentType` 校验（ISSUE-162）均于 2026-08-27 从上游校验器删除，信封记录随后也删了 metadata 字段；
权威 Feat-Func-017 同样写明请求信封不含 `schemaVersion`、模型不校验它。本侧对应输入照上游放行。
"""
from __future__ import annotations

import asyncio
import json
import time
from typing import Any, Optional, cast

import pytest

from agent_runtime.adapters.inbound.bus.consumer import BusEventConsumer
from agent_runtime.adapters.outbound.bus.in_process import InProcessBusPublisher
from agent_runtime.bootstrap.bus_wiring import BusSettings, build_bus_consumer
from agent_runtime.domain.bus.envelope import EnvelopeInvalid, parse_envelope

_NOW = 1_800_000_000.0
_SERVICE = "svc"
_TENANT = "t-1"
_REQUIRED = (
    "messageId", "tenantId", "sourceServiceId", "targetServiceId", "correlationId", "traceId", "idempotencyKey",
)


def _raw(**over: Any) -> dict[str, Any]:
    """一份合法信封（上游现行信封记录的字段，不带 metadata 与 payloadContentType）。值为 `_DROP` 即删掉该键。"""
    raw: dict[str, Any] = {
        "schemaVersion": "1.0",
        "eventType": "CLIENT_INVOCATION_REQUESTED",
        "messageId": "m-1",
        "tenantId": _TENANT,
        "sourceServiceId": "gw",
        "targetServiceId": _SERVICE,
        "correlationId": "c-1",
        "traceId": "tr-1",
        "idempotencyKey": "k-1",
        "deadline": _NOW + 60,
        "inlinePayload": '{"jsonrpc":"2.0","id":"r-1","method":"SendMessage"}',
    }
    raw.update(over)
    return {k: v for k, v in raw.items() if v is not _DROP}


_DROP = object()


def _code(raw: Any, **kw: Any) -> str:
    """解析并返回拒绝原因码。**只接 `EnvelopeInvalid`**：裸 `ValueError`、`TypeError` 会让本判据报错转红。"""
    kw.setdefault("now", _NOW)
    kw.setdefault("tenant_id", _TENANT)
    kw.setdefault("service_id", _SERVICE)
    with pytest.raises(EnvelopeInvalid) as exc:
        parse_envelope(raw, **kw)
    return exc.value.reason


def _accepts(raw: Any, **kw: Any) -> None:
    kw.setdefault("now", _NOW)
    kw.setdefault("tenant_id", _TENANT)
    kw.setdefault("service_id", _SERVICE)
    parse_envelope(raw, **kw)


# ── 上游十条规则，各一个单点缺陷 ─────────────────────────────────────────────


@pytest.mark.parametrize("raw", [None, [], "not-a-mapping", 7], ids=["none", "list", "str", "int"])
def test_rule_1_a_missing_envelope_is_envelope_null(raw):
    """规则 1：信封缺失 → `ENVELOPE_NULL`（上游 `envelope == null`；本侧原始映射不是映射即同类）。"""
    assert _code(raw) == "ENVELOPE_NULL"


@pytest.mark.parametrize(
    "event_type", ["NOPE", "", " CLIENT_INVOCATION_REQUESTED", "A2A_CALL_CANCEL_REQUESTED", _DROP],
    ids=["unknown", "blank", "leading-space", "cancel", "missing"],
)
def test_rule_3_an_event_type_outside_the_six_is_unsupported(event_type):
    """规则 3：事件类型不在六类之内 → `UNSUPPORTED_EVENT_TYPE`。"""
    assert _code(_raw(eventType=event_type)) == "UNSUPPORTED_EVENT_TYPE"


@pytest.mark.parametrize("field", _REQUIRED)
@pytest.mark.parametrize("value", [_DROP, "", "   ", "x" * 1025], ids=["missing", "empty", "blank", "1025-chars"])
def test_rule_4_a_blank_or_oversized_required_field_is_invalid(field, value):
    """规则 4：七个必填字段缺失、`isBlank` 或超过 1024 个字符 → `INVALID_ENVELOPE`。

    租户与目标两字段同值配给本 runtime，免得被规则 5、6 先判。
    """
    kw: dict[str, Any] = {}
    if field == "tenantId" and isinstance(value, str) and value.strip():
        kw["tenant_id"] = value
    if field == "targetServiceId" and isinstance(value, str) and value.strip():
        kw["service_id"] = value
    assert _code(_raw(**{field: value}), **kw) == "INVALID_ENVELOPE"


def test_rule_4_exactly_1024_chars_is_accepted():
    """恰好 1024 个字符照常受理（上游 `length() > MAX_FIELD_CHARS`）。"""
    _accepts(_raw(traceId="x" * 1024))


@pytest.mark.parametrize("configured", ["t-other", "", "   "], ids=["other", "empty", "blank"])
def test_rule_5_a_tenant_not_configured_here_is_a_scope_violation(configured):
    """规则 5：配置租户空白或与信封租户不等 → `TENANT_SCOPE_VIOLATION`（上游 `blank(tenantId) || !equals`）。"""
    assert _code(_raw(), tenant_id=configured) == "TENANT_SCOPE_VIOLATION"


@pytest.mark.parametrize("configured", ["other-svc", "", "   "], ids=["other", "empty", "blank"])
def test_rule_6_a_target_that_is_not_this_runtime_is_a_mismatch(configured):
    """规则 6：本 runtime 身份空白或与信封目标不等 → `TARGET_MISMATCH`（上游 `blank(targetServiceId) || !equals`）。

    此前本侧身份不给（`None`）即整步跳过；现在身份必传，空白即拒。
    """
    assert _code(_raw(), service_id=configured) == "TARGET_MISMATCH"


@pytest.mark.parametrize("deadline", [_DROP, None, _NOW, _NOW - 1], ids=["missing", "null", "equal-now", "past"])
def test_rule_7_a_missing_or_passed_deadline_is_exceeded(deadline):
    """规则 7：截止时刻缺失或不晚于当前 → `DEADLINE_EXCEEDED`（上游 `deadline() == null || !isAfter(now)`）。

    此前本侧缺失归 `INVALID_ENVELOPE`。
    """
    assert _code(_raw(deadline=deadline)) == "DEADLINE_EXCEEDED"


def test_rule_8_a_deadline_beyond_the_lookahead_is_invalid():
    """规则 8：截止时刻晚于当前加 86400 秒 → `INVALID_ENVELOPE`；恰好 86400 秒照常受理。"""
    assert _code(_raw(deadline=_NOW + 86_400 + 1)) == "INVALID_ENVELOPE"
    _accepts(_raw(deadline=_NOW + 86_400))


@pytest.mark.parametrize(
    "over",
    [{"inlinePayload": _DROP}, {"inlinePayload": _DROP, "payloadRef": "   "}, {"payloadRef": "ref-1"}],
    ids=["neither", "neither-blank-ref", "both"],
)
def test_rules_9_and_10_payload_must_be_exactly_one(over):
    """规则 9、10：内联载荷与引用同时缺失或同时存在 → `PAYLOAD_REFERENCE_INVALID`（引用按 `isBlank` 判）。"""
    assert _code(_raw(**over)) == "PAYLOAD_REFERENCE_INVALID"


def test_rule_11_an_inline_payload_over_65536_bytes_is_too_large():
    """规则 11：内联载荷超过 65536 字节（UTF-8）→ `PAYLOAD_TOO_LARGE`；恰好 65536 字节照常受理。

    用三字节汉字凑：21845 个汉字是 65535 字节，补一个 ASCII 字节恰好 65536。
    """
    _accepts(_raw(inlinePayload="汉" * 21_845 + "x"))
    assert _code(_raw(inlinePayload="汉" * 21_845 + "xy")) == "PAYLOAD_TOO_LARGE"


# ── 多处不合法：上游先判的那一处决定原因码 ─────────────────────────────────────


@pytest.mark.parametrize(
    "over,kw,reason",
    [
        ({"eventType": "NOPE", "tenantId": "t-2"}, {}, "UNSUPPORTED_EVENT_TYPE"),
        ({"traceId": _DROP, "tenantId": "t-2"}, {}, "INVALID_ENVELOPE"),
        ({"tenantId": "t-2", "targetServiceId": "other"}, {}, "TENANT_SCOPE_VIOLATION"),
        ({"targetServiceId": "other", "deadline": _NOW - 1}, {}, "TARGET_MISMATCH"),
        ({"deadline": _DROP, "payloadRef": "ref-1"}, {}, "DEADLINE_EXCEEDED"),
        ({"deadline": _NOW + 86_401, "inlinePayload": _DROP}, {}, "INVALID_ENVELOPE"),
        ({"payloadRef": "ref-1", "inlinePayload": "x" * 65_537}, {}, "PAYLOAD_REFERENCE_INVALID"),
    ],
    ids=[
        "type-before-tenant", "required-before-tenant", "tenant-before-target", "target-before-deadline",
        "missing-deadline-before-payload", "lookahead-before-payload", "both-payloads-before-size",
    ],
)
def test_the_earliest_upstream_rule_decides_the_reason(over, kw, reason):
    """先后照上游：事件类型 → 必填与超长 → 租户 → 目标 → 截止 → 前视 → 载荷二选一 → 载荷大小。

    前两例此前本侧判租户越界（租户比对提前）。
    """
    assert _code(_raw(**over), **kw) == reason


# ── 请求侧 schemaVersion：上游已删，带什么值都不看 ─────────────────────────────


@pytest.mark.parametrize(
    "version",
    ["1.0", "2.0", "².0", "x.0", "9" * 5000 + ".0", _DROP],
    ids=["1.0", "major-2", "superscript", "letter", "5000-digits", "missing"],
)
def test_schema_version_is_not_validated(version):
    """上游请求信封 `AgentBusEventEnvelope` 没有 `schemaVersion`（ISSUE-160），任何取值照常受理。"""
    _accepts(_raw(schemaVersion=version))


# ── 上游已删的字段：照上游放行，不逸出裸异常 ─────────────────────────────────


@pytest.mark.parametrize(
    "metadata",
    ["not-a-mapping", 7, ["a", "b"], {"context": "x" * 16_385}, {"k": "汉" * 5_462}],
    ids=["str", "int", "list", "upstream-value-16385", "multibyte-over-16384"],
)
def test_envelope_metadata_is_not_read(metadata):
    """信封 metadata 不读、不限长（上游 ISSUE-161 删大小上限，随后删字段）。

    此前本侧 `dict(raw.get("metadata") or {})` 对非映射抛裸 `ValueError`／`TypeError`。
    """
    _accepts(_raw(metadata=metadata))


@pytest.mark.parametrize("content_type", ["text/plain", "", None, _DROP], ids=["text", "empty", "null", "missing"])
def test_payload_content_type_is_not_checked(content_type):
    """`payloadContentType` 不校验（上游 ISSUE-162 删该校验与字段）。"""
    _accepts(_raw(payloadContentType=content_type))


@pytest.mark.parametrize(
    "deadline", ["abc", "NaN", {}, [], 10**400, -(10**400), 10**5000],
    ids=["text", "nan", "object", "array", "huge", "huge-negative", "5001-digits"],
)
def test_a_non_instant_deadline_is_invalid_not_a_bare_exception(deadline):
    """截止时刻不是时刻值 → `INVALID_ENVELOPE`。

    JSON 能解出超过浮点范围的整数，`float()` 抛 `OverflowError`；此前未捕获。
    """
    assert _code(_raw(deadline=deadline)) == "INVALID_ENVELOPE"


# ── 端到端：生产装配加真消费循环，畸形信封被确认、不退回、不进处理器 ─────────


class _Handler:
    """标准入口替身：记下每次发消息调用，答完成态 Task。"""

    def __init__(self) -> None:
        self.calls: list[Any] = []

    async def on_get_task(self, params, context=None):
        from a2a.types import a2a_pb2

        task = a2a_pb2.Task(id=params.id)
        task.status.state = a2a_pb2.TASK_STATE_WORKING
        return task

    async def on_message_send(self, params, context=None):
        from a2a.types import a2a_pb2

        self.calls.append(params)
        task = a2a_pb2.Task(id="task-x")
        task.status.state = a2a_pb2.TASK_STATE_COMPLETED
        return task


class _Delivery:
    def __init__(self, raws: list[Any]) -> None:
        self.raws = list(raws)
        self.acks: list[str] = []
        self.rejects: list[tuple[str, bool]] = []

    async def poll(self, *, max_items: int):
        while self.raws:
            yield self.raws.pop(0)

    async def acknowledge(self, message_id: str, *, tenant_id: str) -> None:
        self.acks.append(message_id)

    async def reject(self, message_id: str, *, tenant_id: str, requeue: bool) -> None:
        self.rejects.append((message_id, requeue))


def _wire_raw(**over: Any) -> dict[str, Any]:
    """线上形态：经 JSON 往返，截止时刻取真时钟（生产装配读 `time.time`）。"""
    payload = {
        "jsonrpc": "2.0", "id": "r-1", "method": "SendMessage",
        "params": {"message": {"parts": [{"text": "hi"}]}},
    }
    return json.loads(json.dumps(_raw(deadline=time.time() + 60, inlinePayload=json.dumps(payload), **over)))


def _consume(raw: Any) -> tuple[_Delivery, InProcessBusPublisher, _Handler]:
    handler = _Handler()
    publisher = InProcessBusPublisher()
    runtime = build_bus_consumer(
        BusSettings(enabled=True, service_id=_SERVICE, tenant_id=_TENANT, relay_backoff_s=0.01),
        request_handler=handler, delivery=_Delivery([]), publisher=publisher,
    )
    assert runtime is not None
    delivery = _Delivery([raw])
    asyncio.run(BusEventConsumer(delivery=delivery, use_case=runtime.use_case).run_once())
    return delivery, publisher, handler


@pytest.mark.parametrize(
    "over,code,kind",
    [
        ({"deadline": 10**400}, "INVALID_ENVELOPE", "REJECTED"),
        ({"deadline": _DROP}, "DEADLINE_EXCEEDED", "FAILED"),
    ],
    ids=["huge-deadline", "missing-deadline"],
)
def test_a_malformed_envelope_is_acknowledged_and_never_reaches_the_handler(over, code, kind):
    """畸形信封经真消费循环：确认、不退回、处理器未被调用，发一条带原因码的投影。

    上游 `BrokerDeliveryLoop.tick` 对 `ACK_REJECTED` 一律提交；`invalidEnvelope` 对 `DEADLINE_EXCEEDED`
    走 `failed`、其余走 `rejected`。此前第一例在信封校验里抛裸异常，消费循环退回重投，同一条消息反复失败。
    """
    raw = _wire_raw()
    for key, value in over.items():
        if value is _DROP:
            raw.pop(key)
        else:
            raw[key] = value
    delivery, publisher, handler = _consume(raw)
    assert delivery.rejects == [], f"畸形信封被退回重投：{delivery.rejects}"
    assert delivery.acks == ["m-1"], delivery.acks
    assert handler.calls == [], "畸形信封进了处理器"
    assert [(p.kind.value, p.error_code) for p in publisher.sent] == [(kind, code)]


def test_a_non_mapping_metadata_envelope_is_consumed_like_upstream():
    """metadata 非映射的信封经真消费循环照常受理（上游信封不带 metadata）：确认一次、不退回、处理器调用一次。

    此前 `dict("not-a-mapping")` 抛裸 `ValueError`，消费循环退回重投。
    """
    delivery, publisher, handler = _consume(_wire_raw(metadata="not-a-mapping"))
    assert delivery.rejects == [], f"被退回重投：{delivery.rejects}"
    assert delivery.acks == ["m-1"], delivery.acks
    assert len(handler.calls) == 1
    assert [p.kind.value for p in publisher.sent][:1] == ["ACCEPTED"]


@pytest.mark.parametrize("raw", [None, []], ids=["none", "list"])
def test_a_missing_envelope_is_acknowledged_without_projection(raw: Optional[Any]):
    """信封缺失经用例：确认、原因 `ENVELOPE_NULL`、不发投影（权威错误表：无投影，直接 `ACK_REJECTED`）。"""
    publisher = InProcessBusPublisher()
    handler = _Handler()
    runtime = build_bus_consumer(
        BusSettings(enabled=True, service_id=_SERVICE, tenant_id=_TENANT, relay_backoff_s=0.01),
        request_handler=handler, delivery=_Delivery([]), publisher=publisher,
    )
    assert runtime is not None
    outcome = asyncio.run(runtime.use_case.consume_once(cast(Any, raw)))
    assert (outcome.acknowledge, outcome.reason) == (True, "ENVELOPE_NULL")
    assert publisher.sent == []
    assert handler.calls == []


@pytest.mark.parametrize("raw", [None, ["not", "a", "mapping"]], ids=["none", "list"])
def test_a_non_mapping_delivery_is_acknowledged_by_the_real_consumer_loop(raw: Any) -> None:
    """信封不是映射时经真消费循环同样确认、不发投影、不停掉消费（上游 `BrokerDeliveryLoop.tick` 对 `ACK_REJECTED` 提交）。

    镜像检视 2026-10-27 实测：消费循环在进用例之前取关联字段时就抛出，本轮消费中断，升级指南的承诺没接通。
    """
    publisher = InProcessBusPublisher()
    handler = _Handler()
    runtime = build_bus_consumer(
        BusSettings(enabled=True, service_id=_SERVICE, tenant_id=_TENANT, relay_backoff_s=0.01),
        request_handler=handler, delivery=_Delivery([]), publisher=publisher,
    )
    assert runtime is not None
    delivery = _Delivery([raw, _wire_raw()])
    asyncio.run(BusEventConsumer(delivery=delivery, use_case=runtime.use_case).run_once())
    assert delivery.rejects == [], f"不是映射的信封不该退回重投：{delivery.rejects}"
    assert len(delivery.acks) == 2, f"两条都要确认（第二条是合法信封，消费没被中断）：{delivery.acks}"
    assert len(handler.calls) == 1, "合法的那条应照常交给处理器"


@pytest.mark.parametrize(
    ("over", "expected"),
    [
        ({"eventType": "NOPE"}, [("REJECTED", "foreign-tenant", "UNSUPPORTED_EVENT_TYPE")]),
        ({"traceId": ""}, [("REJECTED", "foreign-tenant", "INVALID_ENVELOPE")]),
        ({"correlationId": ""}, []),
        ({}, []),
    ],
    ids=["bad-event-type", "blank-trace-id", "blank-correlation-id", "otherwise-valid"],
)
def test_a_foreign_tenant_envelope_is_answered_exactly_as_upstream(over: dict, expected: list) -> None:
    """外租户信封的回投与上游一致（镜像检视 2026-10-27 指出与上游 Func-017 §12「不向信封指定租户回投」不符）。

    期望值取自上游 Java 扩展 `RuntimeBusEventConsumer.invalidEnvelope` 与 `trustedForResponse`：校验先于租户判出的
    原因（事件类型不支持、信封不合法）只要回应所需的六项标识（租户、源、目标、关联、消息、事件类型）都不为空就回投
    REJECTED 到信封里的租户；六项缺一不回投；只有租户越界一项时按 `TENANT_SCOPE_VIOLATION` 直接拒收、不回投。
    与 Func-017 §12 的出入登记在台账、报文档作者，本体照 Java（设计原则：有 Java 实现就照 Java）。
    """
    delivery, publisher, handler = _consume(_wire_raw(tenantId="foreign-tenant", **over))
    assert handler.calls == [], "外租户信封不该交给处理器执行"
    assert [(p.kind, p.tenant_id, p.error_code) for p in publisher.sent] == expected
    assert delivery.rejects == [], f"不合法信封确认后丢弃，不退回重投：{delivery.rejects}"
