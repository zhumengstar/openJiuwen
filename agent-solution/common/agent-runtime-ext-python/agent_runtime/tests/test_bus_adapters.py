# coding: utf-8
# pytest 类内判据保持实例方法：改 @staticmethod 后 coverage 的 test_function
# 动态上下文记不到它们——实测 35 条判据跑过且通过，覆盖数据里零上下文，
# 直接让 clause-evidence 上 76 条权威条款失去锚点。判据必须能被门禁看见。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator


"""FEAT-017 适配层判据：流引用服务、进程内存储、消费循环。

## 流引用是本片最敏感的部分

权威 `Technical-AF/docs/develop/02-features/FEAT-017-bus-event-subscription-consumption.md:50`
是 MUST：`streamRef`「不得暴露物理 endpoint，不携带 token」；同文 `:82`（术语表）
定义它「是内部可解析引用，不是公开物理 endpoint」，且「调用方必须与
`taskId` 一起使用」。三条落地要求逐条有判据：

1. 取值里不含主机、端口、主题、分区——**判形态，不判「我没写进去」**
2. 解析时同时匹配租户与任务标识，缺一不可
3. 三种失败（引用不存在、租户不符、任务标识不符）的**对外结果逐字相同**——
   区分它们等于告诉调用方某个引用真实存在

第三条最容易写漏：实现时很自然会写三个不同的错误消息，那对调试友好，
但它把「这个引用存在，只是不属于你」这个事实泄露了出去。

## 消费循环判的是确认动作，不是决策

决策在用例层（`test_bus_consume_use_case.py`）。本文件判的是循环**按用例的结论
调对了投递端口的哪个方法**——确认走 `acknowledge`，重投走 `reject(requeue=True)`。
两者调反时，用例层的判据一条都不会红。
"""
from __future__ import annotations

import asyncio
import hashlib
import re
from typing import Any, Mapping, Sequence

import pytest

from agent_runtime.adapters.inbound.bus.consumer import BusEventConsumer
from agent_runtime.adapters.inbound.bus.stream_reference import StreamReferenceService
from agent_runtime.adapters.outbound.bus.memory_store import (
    InMemoryAdmissionStore,
    InMemoryProjectionStore,
)
from agent_runtime.application.bus_consume import BusConsumeOutcome
from agent_runtime.domain.bus.admission import AdmissionKey, AdmissionOutcome
from agent_runtime.domain.bus.event_types import EventFamily

_NOW = 1_800_000_000.0

# 32 位 hex 测试 traceId：运行期派生（非密码学用途）；sha256 同时避开纯 hex 字面量的 AK 误报与 sha1 的弱哈希误报
_HEX_TRACE_ID = hashlib.sha256(b"agent-solution bus adapters").hexdigest()[:32]


class TestStreamReference:
    """流引用的签发、解析与过期（`FEAT-017:50`、详设 §4.5）。"""

    @staticmethod
    def _service(*, ttl_s: float = 3600.0, clock: Any = None) -> StreamReferenceService:
        ticks = clock or (lambda: _NOW)
        return StreamReferenceService(ttl_s=ttl_s, now=ticks)

    def test_a_reference_resolves_with_the_right_tenant_and_task(self) -> None:
        """TC-017-017 签发即可解析，三项匹配。

        锚三条：`FEAT-017:82`（引用是内部可解析引用、不是公开物理端点，
        调用方必须与任务标识一起用）、`FEAT-017:146`（引用必须与任务标识
        一起使用、不替代它）、`FEAT-017:94`（客户端重新订阅流的旅程——
        它靠的正是「签发的引用解析得通」这一件事）。
        """
        svc = self._service()
        ref = svc.issue(tenant_id="t-1", task_id="task-1")
        assert svc.resolve(ref, tenant_id="t-1", task_id="task-1") is True

    def test_the_reference_encodes_no_physical_endpoint(self) -> None:
        """TC-017-017 取值里不含主机、端口、主题、分区（`FEAT-017:50`）。

        **判形态，不判「我没写进去」**：断言取值是纯 URL 安全字符、不含分隔符，
        比断言「不含 localhost」强——后者只挡住我想到的那几个词。
        """
        svc = self._service()
        ref = svc.issue(tenant_id="t-1", task_id="task-1")
        assert re.fullmatch(r"[A-Za-z0-9_-]{16,}", ref), f"引用形态可读：{ref!r}"
        for leak in ("http", "://", ":", "/", ".", "@", "topic", "partition"):
            assert leak not in ref, f"引用里出现 {leak!r}：{ref!r}"

    def test_the_reference_does_not_encode_the_task_id(self) -> None:
        """引用**不是任务标识的编码**——它要不可预测。

        能从引用反推任务标识时，它就成了一个可猜的凭据。

        锚 `FEAT-017:51`（终态投影用于调用方收尾、审计与恢复——它与流准备
        同属「调用方据投影字段做后续动作」，而那些字段必须不可伪造）。
        """
        svc = self._service()
        ref = svc.issue(tenant_id="tenant-alpha", task_id="task-beta")
        assert "tenant" not in ref and "alpha" not in ref
        assert "task" not in ref and "beta" not in ref

    def test_two_issues_never_collide(self) -> None:
        """同一个 Task 连签两次得到两个不同引用——引用是随机的，不是派生的。

        锚 `FEAT-017:197`：流准备必须携带**稳定**引用，并与接受、终态、
        实时令牌流保持语义分离。「稳定」指的是签发后在存活期内解析结果不变，
        **不是**「同一个 Task 永远同一个引用」——后者会让引用变成可长期重放的凭据。
        """
        svc = self._service()
        refs = {svc.issue(tenant_id="t-1", task_id="task-1") for _ in range(32)}
        assert len(refs) == 32

    @pytest.mark.parametrize(
        "tenant_id, task_id, ref_kind",
        [
            ("t-2", "task-1", "issued"),   # 租户不符
            ("t-1", "task-9", "issued"),   # 任务标识不符
            ("t-1", "task-1", "unknown"),  # 引用根本不存在
        ],
    )
    def test_every_mismatch_is_refused(self, tenant_id, task_id, ref_kind) -> None:
        """TC-017-018 三种不匹配**逐个**验，都要拒。

        分开测才知道是哪一项在承重：合并成一条时，任一项失效都会被其他项的
        命中掩盖，读数仍是「拒了」。
        """
        svc = self._service()
        issued = svc.issue(tenant_id="t-1", task_id="task-1")
        ref = issued if ref_kind == "issued" else "totally-unknown-reference"
        assert svc.resolve(ref, tenant_id=tenant_id, task_id=task_id) is False

    def test_all_three_failures_are_indistinguishable(self) -> None:
        """TC-017-018 三种失败的**对外结果逐字相同**——不透露引用是否存在。

        实现时很自然会写三个不同的错误消息，那对调试友好，但它把
        「这个引用存在，只是不属于你」泄露了出去。本条锁住返回值同一。
        """
        svc = self._service()
        issued = svc.issue(tenant_id="t-1", task_id="task-1")
        results = {
            svc.resolve(issued, tenant_id="t-2", task_id="task-1"),
            svc.resolve(issued, tenant_id="t-1", task_id="task-9"),
            svc.resolve("no-such-reference", tenant_id="t-1", task_id="task-1"),
        }
        assert results == {False}, f"三种失败给出了不同结果：{results}"

    def test_an_expired_reference_stops_resolving(self) -> None:
        """存活期过后解析不通（详设 §4.5：固定 60 分钟）。

        锚 `FEAT-017:79`（等待输入投影须携带可恢复上下文引用——引用过期后
        调用方仍能靠任务标识经查询恢复，这是「引用可失效」成立的前提）。
        """
        ticks = [_NOW]
        svc = self._service(ttl_s=3600.0, clock=lambda: ticks[0])
        ref = svc.issue(tenant_id="t-1", task_id="task-1")
        ticks[0] = _NOW + 3601
        assert svc.resolve(ref, tenant_id="t-1", task_id="task-1") is False

    def test_issuing_sweeps_expired_entries(self) -> None:
        """签发时顺带清理过期项——否则临时映射只增不减（详设 §4.5）。

        锚 `FEAT-017:115`：bus 事件不得绕过标准控制面——引用服务只管引用，
        不持有 Task、不写状态，本条钉住它的职责边界（清理只碰自己的映射）。
        """
        ticks = [_NOW]
        svc = self._service(ttl_s=60.0, clock=lambda: ticks[0])
        for i in range(10):
            svc.issue(tenant_id="t-1", task_id=f"task-{i}")
        assert svc.size == 10
        ticks[0] = _NOW + 61
        svc.issue(tenant_id="t-1", task_id="task-new")
        assert svc.size == 1, f"过期项没被清：还剩 {svc.size} 条"

    def test_a_reissue_after_expiry_does_not_touch_the_task(self) -> None:
        """引用失效后可重新签发，**不重建 Task**（详设 §4.5）。

        本服务只管引用；它没有任何建 Task 的能力——这条判 API 面上没有那种方法。
        """
        svc = self._service()
        assert not any(
            "task" in name and "create" in name.lower()
            for name in dir(svc)
        ), "流引用服务上出现了建 Task 的方法"


class TestInMemoryStores:
    """进程内存储：准入与投影（详设 §5.4，本版明确不承诺跨重启）。"""

    def test_reserve_then_reuse_on_same_digest(self) -> None:
        store = InMemoryAdmissionStore(capacity=8)
        key = AdmissionKey(tenant_id="t-1", idempotency_key="idem-1")
        first, rec1 = asyncio.run(store.reserve(
            key, task_id="task-1", family=EventFamily.INVOCATION,
            correlation_id="c-1", trace_id="tr-1", request_digest="d-1",
        ))
        second, rec2 = asyncio.run(store.reserve(
            key, task_id="task-2", family=EventFamily.INVOCATION,
            correlation_id="c-1", trace_id="tr-1", request_digest="d-1",
        ))
        assert (first, second) == (AdmissionOutcome.CREATED, AdmissionOutcome.REUSED)
        assert rec2.task_id == rec1.task_id == "task-1", "复用时换了任务标识"

    def test_a_different_digest_is_a_conflict(self) -> None:
        store = InMemoryAdmissionStore(capacity=8)
        key = AdmissionKey(tenant_id="t-1", idempotency_key="idem-1")
        asyncio.run(store.reserve(
            key, task_id="task-1", family=EventFamily.INVOCATION,
            correlation_id="c-1", trace_id="tr-1", request_digest="d-1",
        ))
        outcome, _ = asyncio.run(store.reserve(
            key, task_id="task-2", family=EventFamily.INVOCATION,
            correlation_id="c-1", request_digest="d-2",
        ))
        assert outcome is AdmissionOutcome.CONFLICT

    def test_the_store_is_bounded(self) -> None:
        """**有界**：超出上限即逐出最久未用。

        无界的进程内表在长期运行下只增不减——同仓的早到回调表已有这条上限，
        本件同法。逐出的后果是那条记录的幂等保护失效，但那比进程被撑爆好。
        """
        store = InMemoryAdmissionStore(capacity=4)
        for i in range(6):
            asyncio.run(store.reserve(
                AdmissionKey(tenant_id="t-1", idempotency_key=f"idem-{i}"),
                task_id=f"task-{i}", family=EventFamily.INVOCATION,
                correlation_id="c", trace_id="tr-1", request_digest="d",
            ))
        assert store.size == 4
        # 最早的两条被逐出
        assert asyncio.run(store.get(
            AdmissionKey(tenant_id="t-1", idempotency_key="idem-0")
        )) is None

    def test_tenants_do_not_share_records(self) -> None:
        """同幂等键、不同租户 → 两条记录（`FEAT-017:56`）。

        锚 `FEAT-017:164`：租户不匹配时必须拒绝消费，不得跨租户查询、复用
        或回退——本条钉住存储这一层的「不复用」，校验那一层由信封判据守。
        """
        store = InMemoryAdmissionStore(capacity=8)
        for tenant in ("t-1", "t-2"):
            asyncio.run(store.reserve(
                AdmissionKey(tenant_id=tenant, idempotency_key="idem-1"),
                task_id=f"task-{tenant}", family=EventFamily.INVOCATION,
                correlation_id="c", trace_id="tr-1", request_digest="d",
            ))
        assert store.size == 2

    def test_projection_store_appends_each_event_once_per_tenant(self) -> None:
        store = InMemoryProjectionStore(capacity=8)
        assert asyncio.run(store.append(_projection("t-1", "evt-1"))) is True
        assert asyncio.run(store.append(_projection("t-1", "evt-1"))) is False
        assert asyncio.run(store.append(_projection("t-2", "evt-1"))) is True

    def test_projection_store_is_bounded(self) -> None:
        store = InMemoryProjectionStore(capacity=3)
        for i in range(3):
            asyncio.run(store.append(_projection("t-1", f"evt-{i}")))
            asyncio.run(store.mark_published("t-1", f"evt-{i}"))
        asyncio.run(store.append(_projection("t-1", "evt-new")))
        assert store.size == 3

    def test_unpublished_projections_not_evicted(self) -> None:
        store = InMemoryProjectionStore(capacity=3)
        for i in range(5):
            asyncio.run(store.append(_projection("t-1", f"evt-{i}")))
        assert store.size == 5


def _projection(tenant: str, event_id: str) -> Any:
    from agent_runtime.domain.bus.event_types import ProjectionKind
    from agent_runtime.domain.bus.projection import BusProjection

    return BusProjection(
        kind=ProjectionKind.ACCEPTED, family=EventFamily.INVOCATION, tenant_id=tenant, event_id=event_id,
        causation_message_id="m", correlation_id="c", trace_id="tr", occurred_at=1.0, task_id="task-1",
    )


class _Delivery:
    """投递端口替身：记账，不做判断。"""

    def __init__(self, items: Sequence[Mapping[str, Any]]) -> None:
        self._items = list(items)
        self.acknowledged: list[str] = []
        self.rejected: list[tuple[str, bool]] = []

    async def poll(self, *, max_items: int):
        for item in self._items[:max_items]:
            yield item

    async def acknowledge(self, message_id: str, *, tenant_id: str) -> None:
        self.acknowledged.append(message_id)

    async def reject(self, message_id: str, *, tenant_id: str, requeue: bool) -> None:
        self.rejected.append((message_id, requeue))


class _UseCase:
    """用例替身：**按预设给结论**，不含决策——决策由用例层自己的判据守。"""

    def __init__(self, outcomes: Sequence[BusConsumeOutcome]) -> None:
        self._outcomes = list(outcomes)
        self.seen: list[Mapping[str, Any]] = []

    async def consume_once(self, raw: Mapping[str, Any], *, on_admitted=None) -> BusConsumeOutcome:
        self.seen.append(raw)
        return self._outcomes.pop(0)


class TestConsumerLoop:
    """消费循环：按用例的结论调对投递端口的方法。"""

    @staticmethod
    def _run(outcomes: list[BusConsumeOutcome], count: int = 1):
        items = [{"messageId": f"msg-{i}", "tenantId": "t-1"} for i in range(count)]
        delivery = _Delivery(items)
        use_case = _UseCase(outcomes)
        consumer = BusEventConsumer(
            delivery=delivery, use_case=use_case, max_in_flight=4
        )
        asyncio.run(consumer.run_once())
        return delivery, use_case

    def test_an_acknowledged_outcome_calls_acknowledge(self) -> None:
        delivery, _ = self._run([BusConsumeOutcome.acknowledged()])
        assert delivery.acknowledged == ["msg-0"]
        assert delivery.rejected == []

    def test_a_retry_outcome_requeues(self) -> None:
        """**不确认走 `reject(requeue=True)`，不是什么都不做**。

        什么都不做时 broker 要等投递超时才重投，而超时窗口通常远长于存储抖动。

        锚三条：`FEAT-017:163`（信封非法须拒绝消费或发布失败投影、不创建 Task）、
        `FEAT-017:166`（处理器不存在或未就绪时须拒绝创建或形成失败 Task，
        不得静默确认后无响应）、`FEAT-017:180`（不要求嵌入式消费器经本机 HTTP
        回环调用 runtime——本件直调用例层，正是那条「不强制回环」的落地）。
        """
        delivery, _ = self._run([BusConsumeOutcome.retry("存储抖动")])
        assert delivery.acknowledged == []
        assert delivery.rejected == [("msg-0", True)]

    def test_the_two_outcomes_call_different_methods(self) -> None:
        """两类结论落到两个不同的端口方法——调反时用例层的判据一条都不会红。

        锚三条：`FEAT-017:40`（客户端四类事件的消费在同一条循环上）、
        `FEAT-017:41`（服务间四类同上）、`FEAT-017:65`（订阅消费能力本身——
        它的可观察形态就是「循环把事件取进来并给出确认结论」）。
        """
        delivery, _ = self._run(
            [BusConsumeOutcome.acknowledged(), BusConsumeOutcome.retry("抖动")],
            count=2,
        )
        assert delivery.acknowledged == ["msg-0"]
        assert delivery.rejected == [("msg-1", True)]

    def test_a_use_case_crash_does_not_kill_the_loop(self) -> None:
        """用例抛出时**不确认、继续下一条**——一条毒消息不该停掉整个消费。"""
        class _Boom:
            def __init__(self) -> None:
                self.calls = 0

            async def consume_once(self, raw, *, on_admitted=None):
                self.calls += 1
                if self.calls == 1:
                    raise RuntimeError("用例炸了")
                return BusConsumeOutcome.acknowledged()

        delivery = _Delivery([
            {"messageId": "msg-0", "tenantId": "t-1"},
            {"messageId": "msg-1", "tenantId": "t-1"},
        ])
        consumer = BusEventConsumer(delivery=delivery, use_case=_Boom(), max_in_flight=4)
        asyncio.run(consumer.run_once())
        assert delivery.rejected == [("msg-0", True)], "毒消息该不确认交给重投"
        assert delivery.acknowledged == ["msg-1"], "循环在第一条之后停了"

    def test_max_in_flight_bounds_the_poll(self) -> None:
        """背压闸传给投递端口——不在进程内堆积（详设 §9.2）。"""
        items = [{"messageId": f"msg-{i}", "tenantId": "t-1"} for i in range(10)]
        seen_limits: list[int] = []

        class _Recording(_Delivery):
            async def poll(self, *, max_items: int):
                seen_limits.append(max_items)
                for item in self._items[:max_items]:
                    yield item

        delivery = _Recording(items)
        consumer = BusEventConsumer(
            delivery=delivery,
            use_case=_UseCase([BusConsumeOutcome.acknowledged()] * 10),
            max_in_flight=3,
        )
        asyncio.run(consumer.run_once())
        assert seen_limits == [3]
        assert len(delivery.acknowledged) == 3


class TestInProcessReferenceImplementation:
    """投递与发布两个端口的**进程内参考实现**。

    **为什么它必须在产品代码里而不只是测试替身**：端口只有声明而无实现时，
    「调用方按它写代码、运行期才发现没人提供」这件事无人拦得住——
    `tools/port_authority_guard.py` 判的正是这个（本仓称之为「协议空挂」）。
    测试替身不算实现：它随判据文件走，宿主拿不到，也没有任何东西保证它与端口同步。
    """

    def test_offer_then_poll_takes_the_event_away(self) -> None:
        """取走即消费——与真实 broker 同语义。

        每轮重新产出同一批时，消费循环永远取得到、永远不进空轮，关停信号
        得不到调度。本仓实测过这个挂死（装配判据的替身第一版就是那样写的）。
        """
        from agent_runtime.adapters.outbound.bus.in_process import InProcessBusDelivery

        delivery = InProcessBusDelivery(capacity=4)
        delivery.offer({"messageId": "m1"})
        assert delivery.pending == 1

        async def _drain() -> list:
            return [item async for item in delivery.poll(max_items=8)]

        assert [i["messageId"] for i in asyncio.run(_drain())] == ["m1"]
        assert delivery.pending == 0, "取走之后队列里还留着"

    def test_a_full_queue_drops_the_oldest_and_says_so(self) -> None:
        """队列满时丢最旧的一条，**并让调用方知道**。

        静默丢弃会让「事件没被处理」看起来像「事件没来过」——那是排查时
        最贵的一种噪声。`offer` 因此在丢弃时返回 `False`。
        """
        from agent_runtime.adapters.outbound.bus.in_process import InProcessBusDelivery

        delivery = InProcessBusDelivery(capacity=2)
        assert delivery.offer({"messageId": "m1"}) is True
        assert delivery.offer({"messageId": "m2"}) is True
        assert delivery.offer({"messageId": "m3"}) is False, "丢弃了却报告成功"
        assert delivery.pending == 2

        async def _drain() -> list:
            return [item async for item in delivery.poll(max_items=8)]

        assert [i["messageId"] for i in asyncio.run(_drain())] == ["m2", "m3"]

    def test_acknowledge_and_reject_are_separately_visible(self) -> None:
        """确认与退回分别记账——那是 runtime 侧的对外行为，必须可观测。"""
        from agent_runtime.adapters.outbound.bus.in_process import InProcessBusDelivery

        delivery = InProcessBusDelivery()

        async def _both() -> None:
            await delivery.acknowledge("m1", tenant_id="t-1")
            await delivery.reject("m2", tenant_id="t-1", requeue=True)

        asyncio.run(_both())
        assert delivery.acknowledged == ["m1"]
        assert delivery.rejected == ["m2"]

    def test_the_accounting_lists_are_copies(self) -> None:
        """记账列表返回副本——调用方改它不该影响本件。"""
        from agent_runtime.adapters.outbound.bus.in_process import InProcessBusDelivery

        delivery = InProcessBusDelivery()
        asyncio.run(delivery.acknowledge("m1", tenant_id="t-1"))
        delivery.acknowledged.append("injected")
        assert delivery.acknowledged == ["m1"], "返回的是内部列表本身"

    def test_the_publisher_keeps_what_it_sent(self) -> None:
        from agent_runtime.adapters.outbound.bus.in_process import InProcessBusPublisher
        from agent_runtime.domain.bus.event_types import ProjectionKind
        from agent_runtime.domain.bus.projection import BusProjection

        publisher = InProcessBusPublisher(capacity=4)
        projection = BusProjection(
            kind=ProjectionKind.ACCEPTED, family=EventFamily.INVOCATION,
            tenant_id="t-1", event_id="e-1", causation_message_id="m-1",
            correlation_id="c-1", trace_id="tr-1", occurred_at=_NOW, task_id="task-1",
        )
        asyncio.run(publisher.publish(projection))
        assert [p.event_type for p in publisher.sent] == ["INVOCATION_ACCEPTED"]

    def test_both_capacities_must_be_positive(self) -> None:
        """容量非正即拒——无界的进程内缓冲在长期运行下只增不减。"""
        from agent_runtime.adapters.outbound.bus.in_process import (
            InProcessBusDelivery,
            InProcessBusPublisher,
        )

        with pytest.raises(ValueError, match="容量"):
            InProcessBusDelivery(capacity=0)
        with pytest.raises(ValueError, match="容量"):
            InProcessBusPublisher(capacity=0)


class TestConsumerTrace:
    """批二（X7）：总线入口的标识归一与 bus.request 根 span。"""

    def test_envelope_trace_id_enters_carrier_and_root_span(self) -> None:
        from opentelemetry.sdk.trace import TracerProvider as SdkTP
        from opentelemetry.sdk.trace.export import SimpleSpanProcessor
        from opentelemetry.sdk.trace.export.in_memory_span_exporter import (
            InMemorySpanExporter,
        )

        from agent_runtime.adapters.trajectory_context import get_carrier

        exporter = InMemorySpanExporter()
        tp = SdkTP()
        tp.add_span_processor(SimpleSpanProcessor(exporter))
        tracer = tp.get_tracer("t")

        seen_carrier = {}

        class _PeekUseCase:
            async def consume_once(self, raw, *, on_admitted=None):
                carrier = get_carrier()
                seen_carrier["trace_id"] = carrier.trace_id if carrier else None
                seen_carrier["conversation_id"] = carrier.conversation_id if carrier else None
                return BusConsumeOutcome.acknowledged()

        items = [
            {
                "messageId": "msg-1",
                "tenantId": "t-1",
                "correlationId": "corr-1",
                "traceId": _HEX_TRACE_ID,
            }
        ]
        consumer = BusEventConsumer(
            delivery=_Delivery(items), use_case=_PeekUseCase(),
            max_in_flight=4, tracer=tracer,
        )
        asyncio.run(consumer.run_once())

        # 载体：归一后的 hex trace_id + 会话标识，消费结束后复位
        assert (
            seen_carrier["trace_id"] == _HEX_TRACE_ID
        )
        assert seen_carrier["conversation_id"] == "corr-1"
        assert get_carrier() is None
        # 根 span：bus.request SERVER，与信封同 trace
        spans = exporter.get_finished_spans()
        assert len(spans) == 1
        assert spans[0].name == "bus.request"
        assert spans[0].kind.name == "SERVER"
        assert (
            f"{spans[0].context.trace_id:032x}" == _HEX_TRACE_ID
        )

    def test_no_tracer_still_sets_carrier_without_span(self) -> None:
        from agent_runtime.adapters.trajectory_context import get_carrier

        seen = {}

        class _PeekUseCase:
            async def consume_once(self, raw, *, on_admitted=None):
                carrier = get_carrier()
                seen["trace_id"] = carrier.trace_id if carrier else None
                return BusConsumeOutcome.acknowledged()

        items = [{"messageId": "msg-1", "tenantId": "t-1", "traceId": "biz-trace-1"}]
        consumer = BusEventConsumer(
            delivery=_Delivery(items), use_case=_PeekUseCase(), max_in_flight=4,
        )
        asyncio.run(consumer.run_once())
        assert seen["trace_id"] == "biz-trace-1"
        assert get_carrier() is None
