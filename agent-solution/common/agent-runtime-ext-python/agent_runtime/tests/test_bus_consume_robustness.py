# coding: utf-8
# 判据按需读适配器的内部成员与替身的私有属性（受保护成员、类外属性），与仓内其它判据文件同惯例。
# pylint: disable=protected-access,no-self-use,attribute-defined-outside-init

"""总线消费经生产装配（`build_bus_consumer` 加真消费循环 `BusEventConsumer`）的健壮性判据，
进程内与 Redis 两版存储都跑。

**判到消费循环的对外结论**：投递端口收到的确认与退回、发布端收到的投影。期望值取自上游 Java
（`agent-solution` `origin/common` 的 `agent-service-bus-consumer`）与权威 Feat-Func-017 第 7.2 节，不取自被测代码。
"""
from __future__ import annotations

import asyncio
import decimal
import json
import time
from typing import Any, Optional, cast

import pytest

from agent_runtime.adapters.inbound.bus.consumer import BusEventConsumer
from agent_runtime.adapters.outbound.bus.in_process import InProcessBusPublisher
from agent_runtime.bootstrap.bus_wiring import BusSettings, build_bus_consumer

fakeredis = pytest.importorskip("fakeredis", reason="裸环境无 fakeredis")
import fakeredis.aioredis  # noqa: E402

pytestmark = pytest.mark.anyio

_SERVICE = "svc"
_TENANT = "t-1"


@pytest.fixture
def anyio_backend():
    return "asyncio"


class _Handler:
    """标准入口替身：发消息答完成态 Task，查询答执行中；`fail` 给了即两者都抛它。"""

    def __init__(self, fail: Optional[Exception] = None) -> None:
        self.fail = fail

    async def on_get_task(self, params, context=None):
        from a2a.types import a2a_pb2

        if self.fail is not None:
            raise self.fail
        task = a2a_pb2.Task(id=params.id)
        task.status.state = a2a_pb2.TASK_STATE_WORKING
        return task

    async def on_message_send(self, params, context=None):
        from a2a.types import a2a_pb2

        if self.fail is not None:
            raise self.fail
        task = a2a_pb2.Task(id="task-x")
        task.status.state = a2a_pb2.TASK_STATE_COMPLETED
        return task


class _Delivery:
    def __init__(self, raws: list[dict[str, Any]]) -> None:
        self.raws = list(raws)
        self.acks: list[str] = []
        self.ack_tenants: list[str] = []
        self.rejects: list[str] = []

    async def poll(self, *, max_items: int):
        while self.raws:
            yield self.raws.pop(0)

    async def acknowledge(self, message_id: str, *, tenant_id: str) -> None:
        self.acks.append(message_id)
        self.ack_tenants.append(tenant_id)

    async def reject(self, message_id: str, *, tenant_id: str, requeue: bool) -> None:
        self.rejects.append(message_id)


def _redis() -> Any:
    from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient

    return StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())


@pytest.fixture(params=["memory", "redis"])
def store(request) -> str:
    return request.param


def _wired(
    store: str, handler: Any = None, *, tenant_id: str = _TENANT, publisher: Any = None, wrap: Any = None,
    delivery: Any = None, redis: Any = None, **settings: Any,
) -> tuple[Any, Any]:
    """生产装配。`wrap` 给了即把装配期会建的那份投影存储交给它包一层（注入故障用）。"""
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore
    from agent_runtime.adapters.outbound.bus.redis_admission import RedisProjectionStore

    publisher = publisher or InProcessBusPublisher()
    redis = (redis or _redis()) if store == "redis" else None
    projections = None
    if wrap is not None:
        projections = wrap(RedisProjectionStore(redis, ttl_s=600) if redis else InMemoryProjectionStore())
    runtime = build_bus_consumer(
        BusSettings(enabled=True, service_id=_SERVICE, tenant_id=tenant_id, relay_backoff_s=0.01, **settings),
        request_handler=handler or _Handler(), delivery=delivery or _Delivery([]), publisher=publisher, redis=redis,
        projections=projections,
    )
    assert runtime is not None
    return runtime, publisher


def _raw(**over: Any) -> dict[str, Any]:
    """线上形态的事件：经 JSON 往返，`\\ud800` 这类转义原样成孤立代理字符。"""
    raw = {
        "schemaVersion": "1.0", "eventType": "CLIENT_INVOCATION_REQUESTED", "messageId": "m-1",
        "tenantId": _TENANT, "sourceServiceId": "gw", "targetServiceId": _SERVICE, "correlationId": "c-1",
        "traceId": "tr-1", "idempotencyKey": "k-1", "deadline": time.time() + 60,
        "inlinePayload": json.dumps(
            {"jsonrpc": "2.0", "id": "r-1", "method": "SendMessage", "params": {"message": {"parts": [{"text": "hi"}]}}}
        ),
    }
    raw.update(over)
    return json.loads(json.dumps(raw))


async def _consume(runtime: Any, *raws: dict[str, Any]) -> _Delivery:
    delivery = _Delivery(list(raws))
    await BusEventConsumer(delivery=delivery, use_case=runtime.use_case).run_once()
    return delivery


# ── 孤立代理字符：信封七个必填字段 ─────────────────────────────────────────────


@pytest.mark.parametrize(
    "field", ["messageId", "tenantId", "sourceServiceId", "correlationId", "traceId", "idempotencyKey"]
)
async def test_a_lone_surrogate_in_an_envelope_field_is_acknowledged_not_requeued(store, field):
    """信封字段是孤立代理字符 → 消息被确认、不退回。

    上游 `BusEnvelopeValidator.tooLong` 以 `String.length()` 计长，孤立代理字符算一个码元、不抛；
    摘要与标识的字节按 `getBytes(UTF_8)` 取，孤立代理字符编成 `?`。此前本侧计长、摘要、Redis 键与值、
    协议库字段赋值都以严格 UTF-8 编码，抛 `UnicodeEncodeError`，消费循环退回重投，每次同样失败。
    租户那一例把本 runtime 的租户配成同一个值（配成别的即判租户越界，走不到编码；租户必填，待修清单 N121）。
    """
    runtime, _ = _wired(store, tenant_id="\ud800" if field == "tenantId" else _TENANT)
    delivery = await _consume(runtime, _raw(**{field: "\ud800"}))
    assert delivery.rejects == [], f"{field} 含孤立代理字符的消息被退回重投"
    assert len(delivery.acks) == 1, delivery.acks


# ── 信封校验先后照上游 `BusEnvelopeValidator.validate` ───────────────────────


@pytest.mark.parametrize(
    "over,reason",
    [
        ({"targetServiceId": "other", "traceId": None}, "INVALID_ENVELOPE"),
        ({"eventType": "A2A_CALL_CANCEL_REQUESTED", "traceId": None}, "UNSUPPORTED_EVENT_TYPE"),
        ({"eventType": "NOPE", "targetServiceId": "other"}, "UNSUPPORTED_EVENT_TYPE"),
        ({"targetServiceId": "other", "deadline": 1.0}, "TARGET_MISMATCH"),
        ({"deadline": "NaN"}, "INVALID_ENVELOPE"),
        ({"tenantId": "t-2", "eventType": "NOPE"}, "UNSUPPORTED_EVENT_TYPE"),
    ],
    ids=["target+no-trace", "cancel+no-trace", "type+target", "target+expired", "deadline-nan", "type-before-tenant"],
)
async def test_the_first_envelope_defect_decides_the_reason_as_upstream_orders_them(store, over, reason):
    """同一信封多处不合法时，确认原因按上游判定先后：事件类型 → 必填与超长 → 租户 → 目标 → 截止 → 载荷。
    此前本侧租户比对提前，外租户加未知事件类型判租户越界。截止时刻为非数判 `INVALID_ENVELOPE`
    （上游截止时刻是毫秒整数，不可能是非数；此前非数两支比较都为假，照常派发）。
    """
    runtime, publisher = _wired(store)
    delivery = await _consume(runtime, _raw(**over))
    assert delivery.acks == ["m-1"], (delivery.acks, delivery.rejects)
    codes = [p.error_code for p in publisher.sent]
    assert codes in ([reason], []), codes
    outcome = await runtime.use_case.consume_once(_raw(**over, messageId="m-2"))
    assert outcome.reason == reason


# ── 载荷首个 JSON 值之后的内容不看（上游 Jackson `readTree` 缺省） ─────────────


_QUERY = {"jsonrpc": "2.0", "id": 9, "method": "GetTask", "params": {"id": "t-9"}}


@pytest.mark.parametrize(
    "tail,expected",
    [(" xyz", ("RESPONSE", None)), ("{}", ("RESPONSE", None)), ("", ("RESPONSE", None))],
    ids=["garbage", "second-object", "none"],
)
async def test_content_after_the_first_json_value_is_ignored(store, tail, expected):
    """查询载荷在首个对象之后接任意内容 → 照常查询、发响应投影。

    期望值取上游：`BusA2AJsonRpcSupport.parseRoot` 以 Jackson 2 缺省配置 `readTree`，`FAIL_ON_TRAILING_TOKENS`
    关闭，JDK 17 加 jackson-databind 2.21.5 实测 `{"id":1} xyz`、`{"id":1}{}` 均解析出首个对象。
    此前本侧用例层与桥两处都按 `json.loads` 报「多余内容」，投 `PAYLOAD_INVALID` 加 -32700。
    """
    runtime, publisher = _wired(store)
    delivery = await _consume(
        runtime, _raw(eventType="CLIENT_INVOCATION_QUERY_REQUESTED", inlinePayload=json.dumps(_QUERY) + tail)
    )
    assert delivery.acks == ["m-1"]
    assert [(p.kind.value, p.error_code or None) for p in publisher.sent][:1] == [expected], publisher.sent


@pytest.mark.parametrize("text,code", [("1]", -32700), ("truex", -32700), ("true]", -32600), ("1 x", -32600)])
async def test_a_scalar_root_follows_jackson_on_what_may_come_after_it(store, text, code):
    """首个值是数值时其后须为空白或结尾、是字面量时其后不得紧跟标识符字符，否则解析错误 -32700；
    其余照收、顶层不是对象报 -32600（同一 JDK 实测）。
    """
    runtime, publisher = _wired(store)
    await _consume(runtime, _raw(eventType="CLIENT_INVOCATION_QUERY_REQUESTED", inlinePayload=text))
    failed = [p for p in publisher.sent if p.kind.value == "FAILED"]
    assert [f.inline_payload["a2aResponse"]["error"]["code"] for f in failed] == [code], publisher.sent


async def test_an_expired_query_with_trailing_content_still_carries_the_correlated_error(store):
    """截止已过的查询、载荷带尾随内容 → 失败投影照上游 `queryFailureData` 带 -32603 且请求标识取得到。"""
    runtime, publisher = _wired(store)
    await _consume(runtime, _raw(
        eventType="CLIENT_INVOCATION_QUERY_REQUESTED", deadline=1.0, inlinePayload=json.dumps(_QUERY) + " tail",
    ))
    assert [p.inline_payload for p in publisher.sent] == [
        {"a2aResponse": {"jsonrpc": "2.0", "id": 9, "error": {"code": -32603, "message": "DEADLINE_EXCEEDED"}}}
    ]


# ── 受理确认之后桥接出基础设施故障：发可重试的失败投影 ─────────────────────────


@pytest.mark.parametrize("event_type", ["CLIENT_INVOCATION_REQUESTED", "CLIENT_INVOCATION_QUERY_REQUESTED"])
async def test_an_infrastructure_failure_after_the_early_ack_still_answers_the_caller(store, event_type):
    """标准入口抛非协议异常（如任务存储不可用）→ 消息已在受理点确认，调用方收到 `PROCESSING_FAILED` 可重试失败投影。

    期望值来源：特性定义「处理请求发生确定失败时必须发布 `*_FAILED`，并携带可编程错误语义」「不得静默 ack 后
    无响应」；错误码按权威 Feat-Func-017 第 7.2.1 节规则 4 取 `PROCESSING_FAILED`，不新造。此前只回重试结论，
    而消息已确认、退不回去：确认一次、零投影，调用方什么都收不到。
    """
    runtime, publisher = _wired(store, _Handler(fail=RuntimeError("task store down")))
    payload = json.dumps(_QUERY) if "QUERY" in event_type else None
    delivery = await _consume(runtime, _raw(eventType=event_type, **({"inlinePayload": payload} if payload else {})))
    assert (delivery.acks, delivery.rejects) == (["m-1"], [])
    assert [(p.kind.value, p.error_code, p.retryable) for p in publisher.sent] == [
        ("FAILED", "PROCESSING_FAILED", True)
    ]


# ── 启停：消费循环异常结束后 stop 照样收尾 ──────────────────────────────────


class _CrashingDelivery(_Delivery):
    async def poll(self, *, max_items: int):
        if max_items >= 0:
            raise RuntimeError("poll crashed")
        yield {}


async def test_stop_after_the_consume_loop_crashed_still_stops_repair_and_closes_relays(store: str) -> None:
    """消费循环因投递端口抛错而结束 → `stop` 抛出那个异常，但此前先停修复扫描、关中继；再调 `stop` 不抛。

    此前 `stop` 在等消费循环时即抛出：修复扫描每个间隔照跑、中继不关、状态不复位，再调仍抛同一异常。
    修复扫描每轮都取一次待发投影，按取的次数读它停没停；中继关没关按「首次发布失败后还重不重试」读。
    """
    rounds: list[int] = []

    class _CountingPending:
        def __init__(self, inner: Any) -> None:
            self._inner = inner

        def __getattr__(self, name: str) -> Any:
            return getattr(self._inner, name)

        async def pending(self, tenant_id: str, limit: int) -> Any:
            rounds.append(1)
            return await self._inner.pending(tenant_id, limit)

    publisher = _FailingFirst()
    runtime, _ = _wired(store, publisher=publisher, wrap=_CountingPending, delivery=_CrashingDelivery([]),
                        repair_interval_s=0.01)
    await runtime.lifecycle.start()
    await asyncio.sleep(0.05)
    with pytest.raises(RuntimeError, match="poll crashed"):
        await runtime.lifecycle.stop()
    after = len(rounds)
    await runtime.use_case.consume_once(_raw())
    await asyncio.sleep(0.1)
    assert len(rounds) == after, "stop 之后修复扫描仍在跑"
    assert publisher.sent == [], "stop 之后中继仍在排重试，中继没有关"
    await runtime.lifecycle.stop()


# ── 发布中继：标记失败照 Java 重发；关停时跑完已排重试 ───────────────────────


class _MarkFailsOnce:
    """投影存储包一层：每条投影第一次标记已发布时抛错（Redis 抖动）。"""

    def __init__(self, inner: Any) -> None:
        self._inner = inner
        self.failed: set[str] = set()

    def __getattr__(self, name: str) -> Any:
        return getattr(self._inner, name)

    async def mark_published(self, tenant_id: str, event_id: str) -> None:
        if event_id not in self.failed:
            self.failed.add(event_id)
            raise ConnectionError("redis blip")
        await self._inner.mark_published(tenant_id, event_id)


async def test_a_failed_published_mark_republishes_the_same_event_like_java(store: str) -> None:
    """Java BusResponseRelay.attempt 把发布和标记置于同一 try；标记失败重试整次发布。

    同一事件标识发两次，第二次成功标记。CL-8e50b0a83c6a 允许补发等价投影；
    不重复业务副作用不能推导成只准一次物理发布。
    """
    wrapped: list[Any] = []

    def wrap_store(inner: Any) -> _MarkFailsOnce:
        wrapper = _MarkFailsOnce(inner)
        wrapped.append(wrapper)
        return wrapper

    runtime, publisher = _wired(store, wrap=wrap_store)
    await _consume(runtime, _raw())
    await asyncio.sleep(0.2)
    ids = [p.event_id for p in publisher.sent]
    assert ids and all(ids.count(event_id) == 2 for event_id in set(ids)), ids
    for p in publisher.sent:
        assert await wrapped[0].is_published(p.tenant_id, p.event_id), "标记重试后仍未标为已发布"


class _FailingFirst(InProcessBusPublisher):
    """每条投影第一次发布失败。"""

    def __init__(self) -> None:
        super().__init__()
        self.tried: set[str] = set()

    async def publish(self, projection: Any) -> None:
        if projection.event_id not in self.tried:
            self.tried.add(projection.event_id)
            raise ConnectionError("broker down")
        await super().publish(projection)


async def test_stopping_runs_the_scheduled_retries_and_refuses_new_ones(store):
    """首次发布失败后立即停机 → 已排的重试照上游跑完、投影发出；停机之后新失败的不再排重试。

    上游 `BusResponseRelay.close`：`shutdown` 之后已排的延迟任务仍执行（`awaitTermination` 至多 30 秒），新排的被拒收。
    此前停机直接取消未到点的重试，缺省进程内记录重启即丢，那条投影再也发不出去。
    """
    publisher = _FailingFirst()
    runtime, _ = _wired(store, publisher=publisher)
    await _consume(runtime, _raw())
    assert publisher.sent == []
    relay = runtime.use_case.relay
    await relay.aclose()
    assert [p.kind.value for p in publisher.sent] == ["ACCEPTED", "RESPONSE"], publisher.sent
    await _consume(runtime, _raw(messageId="m-2", idempotencyKey="k-2"))
    await asyncio.sleep(0.1)
    assert len(publisher.sent) == 2, "停机之后又排了重试，没有人会再收它"


# ── 重试原因只取权威第 7.2.2 节的码 ──────────────────────────────────────────


class _AppendFails:
    def __init__(self, inner: Any) -> None:
        self._inner = inner

    def __getattr__(self, name: str) -> Any:
        return getattr(self._inner, name)

    async def append(self, projection: Any) -> bool:
        raise ConnectionError("redis down at 10.0.0.7:6379")


@pytest.mark.parametrize(
    ("over", "reason"),
    [({"deadline": 1.0}, "PROJECTION_HANDOFF_FAILED"), ({}, "PROCESSING_FAILED")],
    ids=["envelope-failure", "creating"],
)
async def test_a_projection_store_outage_retries_with_the_authority_reason(store, over, reason):
    """投影记录写不进 → 不确认、原因取权威码，底层异常文本不进原因。

    权威 Feat-Func-017 第 7.2.2 节「`PROJECTION_HANDOFF_FAILED` | RETRY | 稳定投影无法写入当前 Store」；上游
    `rejected`／`failed`／`failedWithResponse` 捕获存储异常回 `retry("PROJECTION_HANDOFF_FAILED")`；接受投影
    （`projectAccepted`）不自行捕获，异常落到 `consumeInternal` 的 `retry("PROCESSING_FAILED")`（待修清单 N108）。
    此前原因是「投影记录不可用：<异常文本>」。
    """
    runtime, _ = _wired(store, wrap=_AppendFails)
    outcome = await runtime.use_case.consume_once(_raw(**over))
    assert (outcome.acknowledge, outcome.reason) == (False, reason)


async def test_an_admission_store_outage_retries_with_processing_failed(store):
    """准入存储不可用 → 不确认、原因 `PROCESSING_FAILED`（第 7.2.1 节规则 4：未列入的内部异常统一用它）。"""
    runtime, _ = _wired(store)

    async def _down(*_args: Any, **_kw: Any) -> Any:
        raise ConnectionError("redis down at 10.0.0.7:6379")

    runtime.admissions.reserve = _down
    outcome = await runtime.use_case.consume_once(_raw())
    assert (outcome.acknowledge, outcome.reason) == (False, "PROCESSING_FAILED")


async def test_the_repair_scan_republishes_for_the_configured_tenant(store):
    """发布中继用尽重试 → 修复扫描按配置的租户把那条投影补发出去（上游 `BusProjectionRepairer` 按配置的租户扫）。

    租户必填（上游 `BusConsumerAutoConfiguration` 的 `require(bus.tenant(), ...)`，待修清单 N121），修复扫描总是装配。
    """
    publisher = _FailingFirst()
    runtime, _ = _wired(store, tenant_id=_TENANT, publisher=publisher, relay_max_attempts=1, repair_interval_s=0.01)
    await _consume(runtime, _raw())
    assert publisher.sent == []
    await runtime.lifecycle.start()
    try:
        await asyncio.sleep(0.2)
    finally:
        await runtime.lifecycle.stop()
    assert [p.kind.value for p in publisher.sent] == ["ACCEPTED", "RESPONSE"], publisher.sent


@pytest.mark.parametrize(
    "name,value",
    [("relay_max_attempts", float("nan")), ("relay_max_attempts", 2.5), ("relay_max_attempts", True),
     ("relay_backoff_s", float("nan")), ("relay_backoff_s", float("inf")),
     ("repair_interval_s", float("nan")), ("repair_interval_s", float("inf"))],
)
def test_relay_and_repair_settings_refuse_non_finite_and_fractional_values(name, value):
    """中继次数须为整数、退避与修复间隔须为有限正数，装配期拒收。

    此前只判 `<= 0`：非数使 `attempt < 次数` 恒假（一次都不重试）、传给 `asyncio.sleep` 后那一轮永不醒。
    上游以 `int` 与 `Duration` 承载，这些值进不来。
    """
    with pytest.raises(ValueError, match=name):
        BusSettings(enabled=True, service_id=_SERVICE, tenant_id=_TENANT, **{name: value})


# ── 准入记录列举（修复扫描用） ────────────────────────────────────────────────


@pytest.mark.parametrize("tenant", ["t*1", "t[x]", "t?", "t\\x", "a:b"])
async def test_admission_records_of_a_tenant_with_glob_characters_are_listed(store, tenant):
    """租户含扫描通配字符时，修复扫描照样列得出它的准入记录（上游 `InMemoryBusTaskAdmissionStore.list` 按租户值
    相等过滤，与字符无关）。此前 Redis 版按转义后模式的长度切真实键，切出的幂等键错位，一条都列不出。
    """
    runtime, _ = _wired(store, tenant_id=tenant)
    await _consume(runtime, _raw(tenantId=tenant, idempotencyKey="k:1"))
    records = await runtime.admissions.list_records(tenant, 10)
    assert [r.key.idempotency_key for r in records] == ["k:1"]


async def test_one_unreadable_admission_record_does_not_stop_the_listing():
    """本租户有一条坏准入记录 → 列举跳过它、照样列出其余的（投影记录的待发扫描同法）。
    只有 Redis 版会有坏记录（进程内版不经反序列化）。
    """
    redis = _redis()
    runtime, _ = _wired("redis", redis=redis)
    await _consume(runtime, _raw())
    await redis.set("runtime:bus:admission:t-1:bad", b"{not json", ttl_s=600)
    records = await runtime.admissions.list_records(_TENANT, 10)
    assert [r.key.idempotency_key for r in records] == ["k-1"]


# ── 执行抛错落失败态：终态投影照样发出 ──────────────────────────────────────


async def test_a_task_failed_by_a_crashing_continuation_still_projects_its_terminal_state(store: str) -> None:
    """原调用方建出等待输入的 Task；另一调用方续接它、这一轮业务处理器抛错 → Task 落失败态，终态投影发给原调用方。

    上游修订号取状态时间戳（`TaskStoreProjectionPostProcessor.persistedRevision`），而 Java 协议库 `TaskStatus`
    构造时缺省即取当前时刻，状态总带时间戳。Python 协议库执行抛错时写的失败态不带时间戳，修订号回落成 1，
    小于等待输入投影的毫秒修订号，终态投影被次序约束判「修订号须递增」、只记日志跳过。
    """
    from agent_runtime.adapters.outbound.bus.redis_admission import (
        RedisAdmissionStore,
        RedisProjectionStore,
    )
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.result import QueryChunk
    from agent_runtime.tests.doubles import ConformingHandler
    from agent_runtime.tests.test_bus_bridge_request_fidelity import _Bus

    class _InterruptThenCrash(ConformingHandler):
        call_count = 0

        async def stream_query(self, request):
            type(self).call_count += 1
            if type(self).call_count > 1:
                raise RuntimeError("续接这一轮业务处理器崩溃")
            yield QueryChunk.of_interrupt(content="要哪个城市？", interaction_id="ip-1")

    stores: dict[str, Any] = {}
    if store == "redis":
        redis = _redis()
        stores = {"admission_store": RedisAdmissionStore(redis, ttl_s=600),
                  "projection_store": RedisProjectionStore(redis, ttl_s=600)}
    bus = _Bus(_InterruptThenCrash(), **stores)
    await bus.consume({"message": {"parts": [{"text": "查天气"}]}}, event_type="A2A_CALL_REQUESTED")
    await asyncio.sleep(0.2)
    task_id = bus.created_task_id()
    assert bus.sent(ProjectionKind.INPUT_REQUIRED), bus.publisher.sent
    original = bus.correlation
    bus.correlation = "corr-continuation"
    await bus.consume({"message": {"taskId": task_id, "parts": [{"text": "北京"}]}})
    await asyncio.sleep(0.3)
    terminal = [(p.family, p.correlation_id) for p in bus.sent(ProjectionKind.TERMINAL) if p.task_id == task_id]
    assert terminal == [(EventFamily.A2A_CALL, original)], bus.publisher.sent


# ── 投影次序状态：读改写串行，两版同判 ──────────────────────────────────────


class _SlowRedis:
    """每次调用前让出 1 毫秒，模拟网络往返（交错才显形）。"""

    def __init__(self, inner: Any) -> None:
        self._inner = inner

    def __getattr__(self, name: str) -> Any:
        target = getattr(self._inner, name)
        if not callable(target) or name == "scan":
            return target

        async def _slow(*args: Any, **kwargs: Any) -> Any:
            await asyncio.sleep(0.001)
            return await target(*args, **kwargs)

        return _slow


def _projection_store(store: str) -> Any:
    from agent_runtime.adapters.outbound.bus.memory_store import InMemoryProjectionStore
    from agent_runtime.adapters.outbound.bus.redis_admission import RedisProjectionStore

    return RedisProjectionStore(_SlowRedis(_redis()), ttl_s=600) if store == "redis" else InMemoryProjectionStore()


def _step(kind: str, event_id: str, revision: int = 0) -> Any:
    from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    return BusProjection(
        kind=ProjectionKind(kind), family=EventFamily.INVOCATION, tenant_id=_TENANT, event_id=event_id,
        causation_message_id="m", correlation_id="c-1", trace_id="tr", occurred_at=1.0, task_id="task-1",
        revision=revision,
    )


async def _outcome(store: Any, projection: Any) -> Any:
    from agent_runtime.domain.bus.projection import ProjectionOrderViolation

    try:
        return await store.append(projection)
    except ProjectionOrderViolation as exc:
        return str(exc)


async def test_concurrent_appends_on_one_task_are_judged_as_if_serial(store):
    """已受理的 Task 上并发落终态（修订号 20）与等待输入（修订号 10）→ 两版同判：终态落下、等待输入判违规，
    此后修订号 15 的等待输入也判违规（上游 `append` 是 `synchronized`，`enforceOrder` 在锁里读改写）。

    此前 Redis 版读、判、写之间有网络往返，两个协程交错时后写的次序覆盖先写的，终态标志丢失，
    两条都落下、此后终态之后又落了等待输入。
    """
    projections = _projection_store(store)
    assert await projections.append(_step("ACCEPTED", "e-acc")) is True
    both = await asyncio.gather(
        _outcome(projections, _step("TERMINAL", "e-term", 20)),
        _outcome(projections, _step("INPUT_REQUIRED", "e-in", 10)),
    )
    assert both == [True, "projection after TERMINAL is not allowed"], both
    later = await _outcome(projections, _step("INPUT_REQUIRED", "e-in2", 15))
    assert later == "projection after TERMINAL is not allowed"


async def test_an_in_flight_task_without_order_state_still_projects_its_terminal_state():
    """次序键缺失（升级前的版本不写它；落记录与写次序两步之间进程退出）而准入已受理 → 终态投影照样发出。

    此前次序为空时终态被判「须先有接受」，状态投影器只记日志跳过：升级那一刻所有在途 Task 的结束通知都发不出。
    兼容规则：次序键缺失且该 Task 的准入记录已受理（受理写回排在接受投影之前）即按已接受放行。只有 Redis 版
    会有记录在、次序不在的状态。
    """
    from agent_runtime.adapters.outbound.bus.redis_admission import (
        RedisAdmissionStore,
        RedisProjectionStore,
    )
    from agent_runtime.domain.bus.event_types import ProjectionKind
    from agent_runtime.domain.result import QueryChunk
    from agent_runtime.tests.doubles import ConformingHandler
    from agent_runtime.tests.test_bus_bridge_request_fidelity import _Bus

    class _Interrupting(ConformingHandler):
        async def stream_query(self, request):
            yield QueryChunk.of_interrupt(content="要哪个城市？", interaction_id="ip-1")

    redis = _redis()
    bus = _Bus(_Interrupting(), admission_store=RedisAdmissionStore(redis, ttl_s=600),
               projection_store=RedisProjectionStore(redis, ttl_s=600))
    await bus.consume({"message": {"parts": [{"text": "查天气"}]}})
    await asyncio.sleep(0.2)
    task_id = bus.created_task_id()
    async for key in redis.scan("runtime:bus:projection-seq:*"):
        await redis.delete(key.decode() if isinstance(key, bytes) else key)
    await bus.cancel_via_http(task_id)
    await asyncio.sleep(0.2)
    assert [p.task_id for p in bus.sent(ProjectionKind.TERMINAL)] == [task_id], bus.publisher.sent


# ── 超过整数转串上限的字段值：转成十进制原文、照常确认（TC-017-120） ──────────

_TOO_LONG_INT = 10 ** 5000
#: Java 侧 `BigInteger.toString` 的输出：精确十进制，不设位数上限。
_TOO_LONG_TEXT = format(decimal.Decimal(_TOO_LONG_INT), "f")

_ALL_FIELDS = ("messageId", "tenantId", "eventType", "sourceServiceId", "targetServiceId", "correlationId",
               "traceId", "idempotencyKey", "routeHandle", "payloadRef", "inlinePayload", "deadline")


class _CountingHandler(_Handler):
    """记下被调用次数：畸形信封的处理器一次都不该被调到。"""

    def __init__(self) -> None:
        super().__init__()
        self.calls = 0

    async def on_message_send(self, params, context=None):
        self.calls += 1
        return await super().on_message_send(params, context)


@pytest.mark.parametrize("field", _ALL_FIELDS)
async def test_an_int_too_long_to_string_is_acknowledged_exactly_once(store, field):
    """信封 12 个字段逐个取超过 CPython 转串上限的整数 → 不抛、确认恰好一次、不退回重投。

    期望值取自详设 TC-017-120「畸形信封不逸出裸异常」与上游把数字强转成 `String` 字段的做法
    （`BigInteger.toString` 不设上限）：转文本这一步不许抛。此前消费循环在确认保护圈外调 `str()`，
    裸 `ValueError` 越过确认、被当暂时故障退回重投（第 15、16 轮两次实测）。
    """
    runtime, _ = _wired(store)
    raw = _raw()
    raw[field] = _TOO_LONG_INT
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], f"{field} 为超长整数时被退回重投：{delivery.rejects}"
    assert len(delivery.acks) == 1, delivery.acks


@pytest.mark.parametrize("field", ["messageId", "tenantId"])
async def test_the_acknowledge_key_is_the_decimal_text_not_an_empty_string(store, field):
    """确认键是转出来的十进制原文：端口按「租户 + 消息标识 + 消费方」定位原投递，空键定位不到。

    第 16 轮全量检视实测：取空串时 acknowledge('', 't-1')／('m-1', '')，适配器定位不到原投递。
    """
    runtime, _ = _wired(store, tenant_id=_TOO_LONG_TEXT if field == "tenantId" else _TENANT)
    raw = _raw()
    raw[field] = _TOO_LONG_INT
    delivery = await _consume(runtime, raw)
    assert len(delivery.acks) == 1, delivery.acks
    expected_message = _TOO_LONG_TEXT if field == "messageId" else "m-1"
    expected_tenant = _TOO_LONG_TEXT if field == "tenantId" else _TENANT
    assert delivery.acks[0] == expected_message, f"消息标识应为原文，实得 {delivery.acks[0][:40]!r}"
    assert delivery.ack_tenants[0] == expected_tenant, f"租户应为原文，实得 {delivery.ack_tenants[0][:40]!r}"


async def test_an_event_type_too_long_to_string_is_unsupported(store):
    """事件类型自己是超长整数 → 转成十进制原文后不在受支持六类之内，理由 `UNSUPPORTED_EVENT_TYPE`（照 Java）。"""
    runtime, _ = _wired(store)
    raw = _raw()
    raw["eventType"] = _TOO_LONG_INT
    outcome = await runtime.use_case.consume_once(dict(raw, messageId="m-2"))
    assert outcome.reason == "UNSUPPORTED_EVENT_TYPE", outcome.reason


@pytest.mark.parametrize("field", ["messageId", "tenantId", "sourceServiceId", "targetServiceId",
                                   "correlationId", "traceId", "idempotencyKey"])
async def test_a_required_field_too_long_to_string_is_invalid_envelope(store, field):
    """七个必填字段超长 → 文本超出关联字段上限（1024），理由 `INVALID_ENVELOPE`。"""
    runtime, _ = _wired(store, tenant_id=_TOO_LONG_TEXT if field == "tenantId" else _TENANT)
    raw = _raw()
    raw[field] = _TOO_LONG_INT
    outcome = await runtime.use_case.consume_once(dict(raw, messageId=raw.get("messageId")))
    assert outcome.reason == "INVALID_ENVELOPE", (field, outcome.reason)


async def test_a_route_handle_too_long_to_string_is_still_accepted(store):
    """非必填、非回应字段（routeHandle）超长 → 照常受理、处理器被调用。"""
    handler = _CountingHandler()
    runtime, publisher = _wired(store, handler=handler)
    raw = _raw()
    raw["routeHandle"] = _TOO_LONG_INT
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == ["m-1"], delivery.acks
    assert handler.calls == 1, f"合法信封的处理器应被调一次，实得 {handler.calls}"
    assert [p.kind.value for p in publisher.sent][:1] == ["ACCEPTED"], publisher.sent


async def test_an_inline_payload_that_is_a_too_long_int_is_a_parse_error(store):
    """inlinePayload 是超长整数 → 转成十进制文本后交桥解析，按解析错误（-32700）走、确认、不抛。"""
    runtime, publisher = _wired(store)
    raw = _raw()
    raw["inlinePayload"] = _TOO_LONG_INT
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == ["m-1"], delivery.acks
    #: 对外投影的错误码是权威 7.2.1 的 `PAYLOAD_INVALID`；-32700 是错误响应体里桥给的码。
    failed = [p for p in publisher.sent if p.error_code]
    assert [p.error_code for p in failed] == ["PAYLOAD_INVALID"], publisher.sent


async def test_an_inline_payload_with_a_nested_too_long_int_is_invalid_envelope(store):
    """inlinePayload 是**内含**超长整数的映射 → 没有对应的 Java 文本，信封解析判 `INVALID_ENVELOPE`、确认、不抛。

    第 17 轮：此前按占位文本交桥解析、走 `PAYLOAD_INVALID`；占位会被当成合法载荷，改后归信封畸形。
    """
    runtime, publisher = _wired(store)
    raw = _raw()
    raw["inlinePayload"] = {"jsonrpc": "2.0", "id": 1, "method": "SendMessage",
                            "params": {"big": 10 ** 5000}}
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == ["m-1"], delivery.acks
    assert [p.error_code for p in publisher.sent] == ["INVALID_ENVELOPE"], publisher.sent


async def test_a_query_whose_deadline_passed_and_payload_is_a_too_long_int_answers_the_failure(store):
    """查询类事件、截止已过期、六个回应字段合法、inlinePayload 为超长整数（第 16 轮全量检视复现）：带回确定性失败投影、确认、不抛。"""
    runtime, publisher = _wired(store)
    raw = _raw(eventType="CLIENT_INVOCATION_QUERY_REQUESTED", deadline=1.0)
    raw["inlinePayload"] = _TOO_LONG_INT
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == ["m-1"], delivery.acks
    assert [p.error_code for p in publisher.sent] == ["DEADLINE_EXCEEDED"], publisher.sent


@pytest.mark.parametrize("value", [12345, True, 1.5])
async def test_legal_scalar_fields_render_like_before(store, value):
    """回归保护：合法的数字/布尔/小数型字段，出口文本与 `str()` 逐字相同（改动只碰转不动的那一类）。"""
    from agent_runtime.domain.bus.envelope import envelope_text

    assert envelope_text(value) == str(value)


# ── 轨迹入口两态：tracer 装与不装 ───────────────────────────────────────────

class _FakeSpanContext:
    trace_id = 0x1234567890ABCDEF1234567890ABCDEF


class _FakeSpan:
    @staticmethod
    def get_span_context() -> _FakeSpanContext:
        return _FakeSpanContext()


class _FakeSpanCM:
    @staticmethod
    def __enter__() -> _FakeSpan:
        return _FakeSpan()

    @staticmethod
    def __exit__(*exc: object) -> None:
        return None


class _FakeTracer:
    def __init__(self) -> None:
        self.calls: list = []

    def start_as_current_span(self, name, *, kind=None, context=None, attributes=None):
        self.calls.append({"name": name, "context": context, "attributes": attributes})
        return _FakeSpanCM()


async def test_the_trace_entry_survives_a_too_long_trace_id_without_a_tracer(store):
    """没装 tracer、traceId 超长 → 轨迹入口不抛，载体里是该字段的十进制原文。"""
    from agent_runtime.adapters.trajectory_context import get_carrier

    runtime, _ = _wired(store)
    consumer = BusEventConsumer(delivery=_Delivery([]), use_case=runtime.use_case)
    raw = _raw()
    raw["traceId"] = _TOO_LONG_INT
    entered = consumer._enter_trace(raw)
    assert entered is not None and entered[0] == "carrier", entered
    carrier = get_carrier()
    consumer._exit_trace(entered)
    assert carrier is not None and carrier.trace_id == _TOO_LONG_TEXT, (carrier.trace_id or "")[:40]


async def test_the_trace_entry_survives_a_too_long_trace_id_with_a_tracer(store):
    """装了 tracer、traceId 超长 → 仍建根 span，不抛。"""
    runtime, _ = _wired(store)
    tracer = _FakeTracer()
    consumer = BusEventConsumer(delivery=_Delivery([]), use_case=runtime.use_case, tracer=tracer)
    raw = _raw()
    raw["traceId"] = _TOO_LONG_INT
    entered = consumer._enter_trace(raw)
    assert entered is not None and entered[0] == "span", entered
    consumer._exit_trace(entered)
    assert len(tracer.calls) == 1, tracer.calls


async def test_a_numeric_trace_id_is_still_accepted_verbatim(store):
    """回归保护：合法的数字型 traceId（12345）照常受理，投影里的关联字段与改前逐字相同。"""
    runtime, publisher = _wired(store)
    raw = _raw(traceId=12345)
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == ["m-1"], delivery.acks
    assert publisher.sent, "受理后应有投影发出；没有投影时下面的逐字比对两边都是空表、判不出任何东西"
    assert [p.correlation_id for p in publisher.sent] == ["c-1"] * len(publisher.sent), publisher.sent


# ── 新增告警只记异常类型：日志里不带下游异常正文（口令红线） ──────────────────

_SECRET = "password=REVIEW_SECRET"  # NOSONAR(S2068)


async def test_the_rest_release_warning_logs_only_the_exception_type(caplog) -> None:
    """拒绝前归还额度失败：只记类型，日志里没有存储异常正文（可能带连接串、口令）。"""
    import logging

    from agent_runtime.adapters.inbound.rest.router import _release_admission_before_reply

    class _Tracker:
        async def on_task_released(self, correlation_id):
            raise RuntimeError(_SECRET)

    with caplog.at_level(logging.WARNING):
        await _release_admission_before_reply(None, "c-1", cast(Any, _Tracker()), task_id="t-1", conversation_id="c-1")
    assert _SECRET not in caplog.text, f"日志里出现了异常正文：{caplog.text[-200:]}"
    warns = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert warns and not warns[0].exc_info, "告警不该带原因链（exc_info）"
    assert "RuntimeError" in warns[0].getMessage(), warns[0].getMessage()


async def test_the_member_caller_warning_logs_only_the_exception_type(caplog) -> None:
    """远端成员调用的传播副索引登记失败：只记类型，不带查父任务那一路的异常正文。"""
    import logging

    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller

    class _Index:
        @staticmethod
        def register(*args):
            raise RuntimeError(_SECRET)

    from agent_runtime.adapters.trajectory_context import TraceCarrier, reset_carrier, set_carrier

    caller = RemoteMemberCaller.__new__(RemoteMemberCaller)
    caller._propagation_index = _Index()
    caller._parent_run_lookup = None
    token = set_carrier(TraceCarrier(trace_id="ab" * 16))
    try:
        with caplog.at_level(logging.WARNING):
            await RemoteMemberCaller._register_propagation(caller, "ctx-1")
    finally:
        reset_carrier(token)
    assert _SECRET not in caplog.text, f"日志里出现了异常正文：{caplog.text[-200:]}"
    warns = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert warns and not warns[0].exc_info, "告警不该带原因链（exc_info）"


async def test_the_rail_unregister_warning_logs_only_the_exception_type(caplog) -> None:
    """轨迹轨注销失败：只记类型，不带框架回调管理器的异常正文。"""
    import logging

    from agent_runtime.adapters.outbound.trajectory.rail_binding import unregister_rail_quietly

    class _Manager:
        @staticmethod
        async def unregister_rail(rail, target):
            raise RuntimeError(_SECRET)

    class _Target:
        _callback_manager: Any = None

    target = _Target()
    #: 回调管理器从目标实例上取：给一个直接返回管理器的属性。
    target._callback_manager = _Manager()

    def _manager_of(obj):
        return _Manager()

    import agent_runtime.adapters.outbound.trajectory.rail_binding as rb

    original = rb.callback_manager_of
    rb.callback_manager_of = _manager_of
    try:
        with caplog.at_level(logging.WARNING):
            await unregister_rail_quietly(target, object(), logging.getLogger("selftest"), "注销失败")
    finally:
        rb.callback_manager_of = original
    assert _SECRET not in caplog.text, f"日志里出现了异常正文：{caplog.text[-200:]}"
    warns = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert warns and not warns[0].exc_info, "告警不该带原因链（exc_info）"


# ── 转不成文本的容器值：判 INVALID_ENVELOPE、不造占位标识（第 17 轮） ──────────

_NESTED_FORMS = ([10 ** 5000], {"n": 10 ** 5000})


@pytest.mark.parametrize("field", _ALL_FIELDS)
@pytest.mark.parametrize("form", _NESTED_FORMS, ids=["list", "dict"])
async def test_a_container_with_a_too_long_int_is_invalid_envelope(store, field, form):
    """信封字段值是**内含**超长整数的容器 → 没有对应的 Java 文本，信封解析判 `INVALID_ENVELOPE`；
    处理器不被调用、确认恰好一次、不退回重投。

    第 17 轮全量检视实测：此前占位成 `<list>`／`<dict>` 会被当成合法关联标识受理，
    不同消息还会撞成同一个幂等键。期望值取自 Feat-Func-017b §4.2「字段按原值使用」与上游
    `BusEnvelopeValidator` 对超长返回 `INVALID_ENVELOPE`。
    """
    handler = _CountingHandler()
    runtime, _ = _wired(store, handler=handler)
    raw = _raw()
    raw[field] = form
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], f"{field} 为容器时被退回重投：{delivery.rejects}"
    assert len(delivery.acks) == 1, delivery.acks
    assert handler.calls == 0, f"{field} 为容器时处理器仍被调用 {handler.calls} 次"
    outcome = await runtime.use_case.consume_once(dict(raw, messageId=raw.get("messageId")))
    assert outcome.reason == "INVALID_ENVELOPE", (field, outcome.reason)


async def test_distinct_container_idempotency_keys_do_not_collide(store):
    """两条消息标识不同、幂等键分别为 `[10**5000]` 与 `[10**5001]`：都判 `INVALID_ENVELOPE`、处理器 0 次，不会因占位文本相同撞键。"""
    handler = _CountingHandler()
    runtime, _ = _wired(store, handler=handler)
    #: 就地赋值：`_raw` 走 JSON 往返，超过 4300 位的整数在 `json.loads` 那一步就抛。
    first = _raw()
    first["idempotencyKey"] = [10 ** 5000]
    second = _raw(messageId="m-2")
    second["idempotencyKey"] = [10 ** 5001]
    delivery = await _consume(runtime, first, second)
    assert handler.calls == 0, f"处理器被调用 {handler.calls} 次"
    assert delivery.rejects == [], delivery.rejects
    assert len(delivery.acks) == 2, delivery.acks
    #: 两条输入确实不同（不去 str 它们：超过 4300 位的整数连 repr 都会抛）。
    assert first["idempotencyKey"][0] is not second["idempotencyKey"][0]
    reasons = [await runtime.use_case.consume_once(r) for r in (first, second)]
    assert [x.reason for x in reasons] == ["INVALID_ENVELOPE", "INVALID_ENVELOPE"], reasons


async def test_a_container_message_id_is_acknowledged_with_an_empty_key(store):
    """`messageId` 是这种容器：不抛、确认恰好一次，确认键为空串。

    空串是**解析之外**的口径（`envelope_text` 不 strict）：容器没有对应的 Java 文本，
    确认键只能按没带算；信封本身已判 `INVALID_ENVELOPE`，处理器不会跑。
    """
    runtime, _ = _wired(store)
    raw = _raw()
    raw["messageId"] = [10 ** 5000]
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == [""], delivery.acks


async def test_a_container_in_a_response_field_is_acknowledged_without_a_projection(store):
    """回应所需字段之一为容器 → 只确认、不发投影。"""
    runtime, publisher = _wired(store)
    raw = _raw()
    raw["correlationId"] = {"n": 10 ** 5000}
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert len(delivery.acks) == 1, delivery.acks
    assert publisher.sent == [], publisher.sent


async def test_a_container_route_handle_projects_a_rejection_with_an_empty_field(store):
    """回应字段全合法而 routeHandle 为容器 → 判 `INVALID_ENVELOPE`、发拒绝投影且该字段为空串。"""
    runtime, publisher = _wired(store)
    raw = _raw()
    raw["routeHandle"] = [10 ** 5000]
    delivery = await _consume(runtime, raw)
    assert delivery.rejects == [], delivery.rejects
    assert delivery.acks == ["m-1"], delivery.acks
    assert [p.error_code for p in publisher.sent] == ["INVALID_ENVELOPE"], publisher.sent
    assert publisher.sent[0].route_handle == "", publisher.sent[0].route_handle
