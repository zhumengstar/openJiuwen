# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access,redefined-outer-name


"""FEAT-017 装配判据：开关、身份校验、端口注入、端到端可达。

## 装配层的失守形态与别处不同

前四片的判据各自验一件事做得对不对；本片验的是**它们真的被接起来了**。
本仓有实证：FEAT-027 的投射轨写完、判据 65 条全绿，而产品代码里零构造——
装配点没传，整条链路在生产中一帧都不产生。

故本文件有一条**端到端**判据：从装配产物出发，喂一条真事件进去，
断言它经四片走到投影发布。链路上任一片没接上，它就红。

## 开关关闭时判「什么都没建」

不是「建好了但不订阅」——后者会让 broker 侧仍认为本 runtime 在消费，
事件堆在队列里没人处理，而监控上看不出异常（详设 §11.2）。
"""
from __future__ import annotations

import asyncio
import time
from typing import Any, Mapping

import pytest

from agent_runtime.bootstrap.bus_wiring import (
    BusRuntime,
    BusSettings,
    build_bus_consumer,
)
from agent_runtime.domain.bus.projection import BusProjection

_NOW = 1_800_000_000.0
_SERVICE = "billing-runtime"


class _Handler:
    def __init__(self) -> None:
        self.calls: list[str] = []

    async def on_message_send(self, params, context=None):
        self.calls.append("on_message_send")
        return type("T", (), {"id": "task-entry"})()

    async def on_message_send_stream(self, params, context=None):
        self.calls.append("on_message_send_stream")
        yield type("T", (), {"id": "task-entry"})()

    async def on_get_task(self, params, context=None):
        self.calls.append("on_get_task")
        return type("T", (), {"id": "task-entry"})()

    async def on_cancel_task(self, params, context=None):
        self.calls.append("on_cancel_task")
        return type("T", (), {"id": "task-entry"})()


class _Delivery:
    """投递端口替身。**取走即消费**——真实 broker 也是这样。

    上一版每轮都重新产出同一批事件，于是消费循环永远取得到、永远不进空轮，
    关停信号得不到调度——启停判据实测挂死。这不是判据的写法问题，
    是替身与真实投递语义不符：投递过的消息不会再被同一个消费者取到。
    """

    def __init__(self, items: list[Mapping[str, Any]]) -> None:
        self._items = list(items)
        self.acknowledged: list[str] = []
        self.rejected: list[str] = []

    async def poll(self, *, max_items: int):
        batch, self._items = self._items[:max_items], self._items[max_items:]
        for item in batch:
            yield item

    async def acknowledge(self, message_id: str, *, tenant_id: str) -> None:
        self.acknowledged.append(message_id)

    async def reject(self, message_id: str, *, tenant_id: str, requeue: bool) -> None:
        self.rejected.append(message_id)


class _Publisher:
    def __init__(self) -> None:
        self.sent: list[BusProjection] = []

    async def publish(self, projection: BusProjection) -> None:
        self.sent.append(projection)


def _event(**over) -> dict:
    base = {
        "schemaVersion": "1.0",
        "eventType": "CLIENT_INVOCATION_REQUESTED",
        "messageId": "msg-1",
        "tenantId": "t-1",
        "sourceServiceId": "gateway",
        "targetServiceId": _SERVICE,
        "correlationId": "corr-1",
        "traceId": "trace-1",
        "idempotencyKey": "idem-1",
        # 截止时刻取当前之后一分钟：前视上限 86400 秒（上游 `BusEnvelopeValidator`，待修清单 N104）
        "deadline": time.time() + 60,
        "inlinePayload": '{"jsonrpc":"2.0","id":"r-1",'
                         '"method":"SendMessage","params":{"message":{"parts":[{"text":"你好"}]}}}',
    }
    base.update(over)
    return base


def _pb_ctx(tenant: str) -> Any:
    """协议库的真调用上下文。

    **不能传 `None`，也不能用鸭子对象**：协议库的存储读 `context.user`
    做归属解析。这条与 `_pb_task` 同源——都是部署级 E2E 抓出来的形态。
    """
    from a2a.server.context import ServerCallContext

    return ServerCallContext(tenant=tenant)


def _pb_task(task_id: str) -> Any:
    """协议库的真 Task。**不用鸭子对象**——真实存储对参数做 protobuf 操作。"""
    from a2a.types.a2a_pb2 import TASK_STATE_WORKING, Task, TaskStatus

    return Task(id=task_id, context_id="ctx-1", status=TaskStatus(state=TASK_STATE_WORKING))


async def _noop_observer(task) -> None:
    """什么都不做的观察者——本组判据验的是读这一侧的归属核验。"""


def _innermost_store(handler) -> Any:
    """从包装链里取出那个会投影的存储。

    包装链是 `UnexposedPushConfigHandler(WaitWindowedRequestHandler(DefaultRequestHandler))`，
    存储挂在最内层那个上。**逐层剥而不是直接取 `app.state.task_store`**——
    后者只是导出，与处理器实际持有的可能是两个不同实例（同文件既有判据钉过这条）。
    """
    node = handler
    for _ in range(8):
        store = getattr(node, "task_store", None)
        if store is not None:
            return store
        node = getattr(node, "_inner", None)
        if node is None:
            break
    raise AssertionError("包装链里找不到任务存储——装配形态变了，判据要跟着改")


def _build(**over: Any) -> tuple[BusRuntime, _Handler, _Delivery, _Publisher]:
    """装配一套开着开关的总线消费。**返回类型收窄成非空**——

    `build_bus_consumer` 的返回是 `Optional`（开关关闭时为 `None`），
    而本夹具永远开着开关。在这里断言一次，调用方就不必每处都收窄。
    """
    over.setdefault("tenant_id", "t-1")
    settings = BusSettings(enabled=True, service_id=_SERVICE, **over)
    handler, delivery, publisher = _Handler(), _Delivery([_event()]), _Publisher()
    runtime = build_bus_consumer(
        settings, request_handler=handler, delivery=delivery, publisher=publisher
    )
    assert runtime is not None, "开关已开却没装配出总线消费"
    return runtime, handler, delivery, publisher


class TestSwitch:
    """开关（详设 §6.2、§11.2）。"""

    def test_disabled_builds_nothing(self) -> None:
        """TC-017-023 关闭时**什么都不建**，返回 `None`。

        建好了但不订阅时，broker 侧仍认为本 runtime 在消费，事件堆在队列里
        没人处理——而监控上看不出异常。

        锚三条：`FEAT-017:58`（接口与业务处理器不依赖 broker 细节——开关是
        本 runtime 侧唯一的总线相关配置面，broker 接线全在宿主）、
        `FEAT-017:192`（本篇是订阅消费的事实来源，不得把 broker 物理接线写成
        runtime 的对外协议）、`FEAT-017:201`（本特性不是总线转发语义、
        broker 接线设计、远端响应回灌编排或令牌流中转）。
        """
        assert (
            build_bus_consumer(
                BusSettings(enabled=False),
                request_handler=_Handler(),
                delivery=_Delivery([]),
                publisher=_Publisher(),
            )
            is None
        )

    def test_disabled_needs_no_other_config(self) -> None:
        """关闭时其余配置项不参与校验——「装了配置但没打开」是合法部署。"""
        assert BusSettings(enabled=False).service_id == ""

    def test_enabled_builds_a_runtime(self) -> None:
        """开关打开即建出可用的装配产物。

        锚三条：`FEAT-017:193`（嵌入式订阅消费与标准入口语义一致，内部桥接
        可替代 HTTP 回环但行为不得漂移）、`FEAT-017:194`（消费路径必须进入
        Task 控制面，不得绕过 TaskStore、状态机与处理器执行边界）、
        `FEAT-017:198`（消费确认在接收或创建边界收敛，长任务执行、流式输出
        与终态经响应事件与查询恢复）。
        """
        runtime, _, _, _ = _build()
        assert isinstance(runtime, BusRuntime)
        assert runtime.lifecycle is not None
        assert runtime.stream_references is not None


class TestConfigValidation:
    """配置校验在**装配期**，不是首条事件到达时。"""

    def test_a_blank_service_id_is_refused_at_wiring_time(self) -> None:
        """TC-017-023 开关开着而身份为空 → 装配期拒绝，**不静默降级**。

        降级为「接受所有目标」会让本 runtime 消费掉发给别人的事件，
        而发送方以为送到了、本方以为这本来就是自己的——两侧都看不出异常。
        """
        with pytest.raises(ValueError, match="service_id"):
            BusSettings(enabled=True, service_id="")

    @pytest.mark.parametrize("tenant", ["", "  "])
    def test_a_blank_tenant_is_refused_at_wiring_time(self, tenant: str) -> None:
        """开关开着而租户为空白 → 装配期拒绝（待修清单 N121）。

        上游 `BusConsumerAutoConfiguration.busConsumerRequiredBeans` 调 `tenantId(bus)`，空白即
        `IllegalStateException("agent-bus.tenant is required when broker is configured")`。**怎样才会失败**：此前本侧
        空租户表示不校验，任何租户的事件都被消费。
        """
        with pytest.raises(ValueError, match="tenant_id"):
            BusSettings(enabled=True, service_id=_SERVICE, tenant_id=tenant)

    @pytest.mark.parametrize(
        "field",
        ["max_in_flight", "stream_ref_ttl_s", "admission_capacity"],
    )
    def test_every_numeric_field_must_be_positive(self, field: str) -> None:
        """三个数值项**逐个**验——合并时任一校验失效都会被其他项掩盖。

        锚 `FEAT-017:200`：测试必须覆盖客户端与服务间两族的创建、查询、取消、
        流订阅，接受必发、等待输入投影、流准备与引用、终态投影、重复投递、
        Task 创建幂等与租户隔离——本组是配置面那一半，其余各片分担。
        """
        # 字段名参数化，取值统一置零。**标注成宽泛映射**：字面量字典会被
        # 推断成同质类型，与配置对象里的混合字段类型冲突。
        override: dict[str, Any] = {field: 0}
        with pytest.raises(ValueError, match=field):
            BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1", **override)


class TestEndToEndReachability:
    """**装配产物真的能把一条事件走完全程**。

    本仓实证：FEAT-027 的投射轨写完、65 条判据全绿，而产品代码里零构造——
    装配点没传，整条链路在生产中一帧都不产生。本类防的就是那个。
    """

    def test_one_event_reaches_the_standard_entry_and_the_publisher(self) -> None:
        """TC-017-001 端到端：投递 → 校验 → 准入 → 桥接 → 标准入口 → 投影 → 确认。

        **链路上任一片没接上，本条即红**：
        - 桥接没接 → `handler.calls` 空
        - 投影没接 → `publisher.sent` 空
        - 确认没接 → `delivery.acknowledged` 空

        锚 `FEAT-017:92`（客户端查询 Task 的旅程——本条走的是同一条装配链路，
        查询那一支由 `test_a_replay_does_not_reach_the_entry_twice` 与
        桥接判据分担）。
        """
        runtime, handler, delivery, publisher = _build()
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        assert handler.calls == ["on_message_send"], "事件没到标准入口"
        # 阻塞调用返回的结果随响应投影带回（上游 `admitAndProject`，待修清单 N109）
        assert [p.event_type for p in publisher.sent] == ["INVOCATION_ACCEPTED", "INVOCATION_RESPONSE"], (
            "接受投影没发出去"
        )
        assert publisher.sent[0].task_id == "task-entry", "投影里的任务标识不是标准入口给的那个"
        assert delivery.acknowledged == ["msg-1"], "消息没被确认"
        assert delivery.rejected == [], "不该有退回"

    def test_a_malformed_event_is_rejected_and_acknowledged(self) -> None:
        """信封非法 → 发拒绝投影 + 确认（不让它反复重投）。

        锚三条：`FEAT-017:90`（客户端调用被拒绝的用户旅程）、
        `FEAT-017:153`（查询、取消与订阅必须基于 runtime 拥有的任务标识——
        信封非法时连标识都取不到，故直接拒绝）、`FEAT-017:154`（网关调用标识
        一类不得替代被调用方的任务标识）。
        """
        settings = BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1")
        delivery = _Delivery([_event(traceId="")])
        publisher = _Publisher()
        runtime = build_bus_consumer(
            settings, request_handler=_Handler(), delivery=delivery, publisher=publisher
        )
        assert runtime is not None, "开关已开却没装配出总线消费"
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        assert [p.kind.value for p in publisher.sent] == ["REJECTED"]
        assert delivery.acknowledged == ["msg-1"]

    def test_an_event_for_another_service_is_refused(self) -> None:
        """目标不是本 runtime → 拒绝。**装配期注入的身份真的在起作用。**

        锚 `FEAT-017:163`（事件信封非法时必须拒绝消费或发布失败投影，
        **不得创建 Task**）——目标服务标识不匹配是信封非法的一种，
        本条断言的正是「发拒绝投影且标准入口一次都没被调到」。

        **锚点此前写的是 `:155`／`:156`／`:157`（查询不建 Task、取消进标准语义、
        订阅不新建）——那是脱钩**：本函数体根本不发查询、取消或订阅事件，
        锚那三条等于声称守着三件没验的事。独立复核抓出这处；那三条由
        `test_bus_a2a_bridge.py` 的 `TestEventToStandardEntry` 逐支验。
        """
        settings = BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1")
        delivery = _Delivery([_event(targetServiceId="someone-else")])
        publisher = _Publisher()
        runtime = build_bus_consumer(
            settings, request_handler=_Handler(), delivery=delivery, publisher=publisher
        )
        assert runtime is not None, "开关已开却没装配出总线消费"
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        assert [p.kind.value for p in publisher.sent] == ["REJECTED"]

    def test_a_replay_does_not_reach_the_entry_twice(self) -> None:
        """TC-017-012 重投不会让标准入口被调第二次——准入记录真的接上了。

        锚两条：`FEAT-017:195`（必须发布与事件来源匹配的响应事件族）、
        `FEAT-017:196`（等待输入必须作为响应事件投影出现，不能只作为查询结果
        存在）——重投回应按当前事件选族，主动状态投影按准入记录选族；两者都经发布端送达调用方。
        """
        settings = BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1")
        handler = _Handler()
        delivery = _Delivery([_event(), _event(messageId="msg-2")])
        publisher = _Publisher()
        runtime = build_bus_consumer(
            settings, request_handler=handler, delivery=delivery, publisher=publisher
        )
        assert runtime is not None, "开关已开却没装配出总线消费"
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        assert handler.calls == ["on_message_send"], f"入口被调了多次：{handler.calls}"  # noqa: E501
        # 首投：接受 + 响应（上游 `admitAndProject`，待修清单 N109）；重投：补发等价接受投影
        accepted = [p for p in publisher.sent if p.kind.value == "ACCEPTED"]
        assert len(accepted) == 2, "重投须补发等价接受投影"
        assert accepted[0].task_id == accepted[1].task_id


class TestSharedStreamReferences:
    """桥接签发的引用，宿主用装配产物**解析得通**——两者是同一个实例。

    **这是一条真实缺口驱动的判据**：变异实测（装配时不给桥接注入引用服务，
    让它自建）三发里唯独这一条不红——说明当时没有任何东西锚住「两者同一」。

    后果不是理论上的：宿主拿 `runtime.stream_references` 去校验 HTTP 订阅请求
    （详设 §7.1），桥接若用另一个实例，它签发的引用在校验时一律查不到——
    每一次 Bus 来源的订阅都被拒，而两侧的日志都显示「引用不存在」。
    """

    def test_the_bridge_and_the_runtime_share_one_service(self) -> None:
        settings = BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1")
        subscribe = _event(
            eventType="CLIENT_STREAM_SUBSCRIBE_REQUESTED",
            inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"SubscribeToTask","params":{"id":"task-9"}}',
        )
        delivery, publisher = _Delivery([subscribe]), _Publisher()
        runtime = build_bus_consumer(
            settings, request_handler=_Handler(), delivery=delivery, publisher=publisher
        )
        assert runtime is not None, "开关已开却没装配出总线消费"
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        # 锚 `FEAT-017:94`：客户端重新订阅流的旅程——runtime 为已有 Task
        # 准备订阅并发出流准备投影，引用可被宿主的订阅校验解析。
        assert [p.kind.value for p in publisher.sent] == ["STREAM_READY"]
        projected = publisher.sent[0]
        assert (
            runtime.stream_references.resolve(
                projected.stream_ref,
                tenant_id=projected.tenant_id,
                task_id=projected.task_id,
            )
            is True
        ), (
            "投影里的引用在装配产物上解析不通——桥接与宿主各持一个引用服务，"
            "每一次 Bus 来源的订阅都会被拒"
        )


class TestLifecycle:
    """启停。"""

    def test_start_then_stop_is_clean(self) -> None:
        """启停一轮不留悬挂任务——宿主关停时不该被一个跑不完的协程挂住。"""
        runtime, _, _, _ = _build()

        async def _cycle() -> None:
            await runtime.lifecycle.start()
            await asyncio.sleep(0)
            await runtime.lifecycle.stop()

        asyncio.run(_cycle())
        assert runtime.lifecycle._task is None  # noqa: SLF001

    def test_stop_without_start_is_a_no_op(self) -> None:
        """没启动就停 —— 空操作，不抛。宿主的关停路径不该依赖启动是否成功。"""
        runtime, _, _, _ = _build()
        asyncio.run(runtime.lifecycle.stop())


class TestAdmissionStoreSelection:
    """准入存储按有无 Redis 二选一（详设 §13 那条缺口的关闭方式）。

    **两版并存不是「有更好的就把旧的删掉」**：进程内那版是无 Redis 部署的唯一
    可用实现（本地联调、单机演示），删掉它等于把本特性变成强依赖 Redis。
    """

    def test_without_redis_it_falls_back_to_the_in_process_store(self) -> None:
        from agent_runtime.adapters.outbound.bus.memory_store import (
            InMemoryAdmissionStore,
        )

        runtime, _, _, _ = _build()
        assert isinstance(runtime.use_case._admission, InMemoryAdmissionStore)  # noqa: SLF001

    def test_with_redis_it_uses_the_cross_restart_store(self) -> None:
        """给了 Redis 就用跨重启那版——权威 `FEAT-017:54` 的 MUST **不限定同一进程内**。

        **这条能失败**：装配处忽略 `redis` 参数即转红。
        """
        from agent_runtime.adapters.outbound.bus.redis_admission import (
            RedisAdmissionStore,
        )

        class _Redis:
            @staticmethod
            async def get(key):
                return None

            @staticmethod
            async def set(key, value, *, ttl_s):
                ...

            @staticmethod
            async def setex(key, value, *, ttl_s):
                ...

            @staticmethod
            async def setnx(key, value, *, ttl_s):
                return True

            @staticmethod
            async def delete(key):
                ...

            @staticmethod
            async def exists(key):
                return False

            @staticmethod
            async def expire(key, ttl_s):
                ...

            @staticmethod
            async def mget(keys):
                return []

            @staticmethod
            def scan_iter(match):
                ...

        runtime = build_bus_consumer(
            BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1"),
            request_handler=_Handler(), delivery=_Delivery([]),
            publisher=_Publisher(), redis=_Redis(),
        )
        assert runtime is not None
        assert isinstance(runtime.use_case._admission, RedisAdmissionStore)  # noqa: SLF001

    def test_the_degraded_choice_is_not_silent(self, caplog) -> None:
        """不接 Redis 时**告警**，不静默降级。

        「重启后两者都丢失」是部署方必须知道的事实——静默降级会让它以为
        幂等在跨重启下也成立。

        **锚在「告警提到重启」这件事上，不锚整句文案**：文案会随实现调整
        （本轮就从只讲准入扩到了准入加投影两项），锚整句会让它每改一次措辞
        就假红一次，而告警本身没出问题。
        """
        import logging

        with caplog.at_level(logging.WARNING):
            _build()
        warnings = [r.message for r in caplog.records if r.levelno >= logging.WARNING]
        assert any("重启" in m and "丢失" in m for m in warnings), (
            f"退化到进程内存储时没有告警：{warnings}"
        )


class TestTheRealAssemblyPathCarriesTenantChecking:
    """**跨租户读核验必须落在真实装配链路上**（`FEAT-017:56`／`:164`）。

    ## 这一类判据防的是什么

    `BusRuntime.wrap_task_store` 带着归属解析，而它**零生产调用点**——
    真正生效的包装发生在 `create_a2a_app` 内部（`agent_runtime/bootstrap/a2a_app.py`
    的 `_observed`），那一处只传观察者、不传归属解析。于是：

    - `wrap_task_store` 的判据全绿（那条路径的逻辑确实对）
    - 而生产中跨租户查询一个经总线创建的 Task **照常返回它**

    这是本仓已登记的失败模式「只验到内部边界，而对外结果由更外层决定」的复发。
    修法不是再写一条内部判据，是**把考核面挪到真实装配出来的那个存储上**。

    ## 为什么宿主自己包装不管用

    `agent_runtime/bootstrap/a2a_app.py` 的 `_observed` 文档串记着实测结论：
    宿主换掉 `app.state.task_store` 只是改了导出，协议库的处理器在那之前
    就已持有传给它的实例。**实测过：E2E 通过而状态投影一条都没发。**
    故归属解析只能经 `create_a2a_app` 的入参传进去。
    """

    @staticmethod
    def _assembled(tenant_of=None):
        """按真实宿主的顺序装配一次，返回协议库处理器实际持有的那个存储。

        顺序取自部署级端到端的 `e2e_bus_server.py`：先建投影器，
        再 `create_a2a_app` 把观察者传进去，最后 `attach_task_store` 回接。
        """
        from agent_runtime.bootstrap.a2a_app import create_a2a_app
        from agent_runtime.tests.doubles import ConformingHandler

        # **用共享的合规替身**：本文件的 `_Handler` 是总线桥接的替身，
        # 不满足 `AgentHandler` 的方法面，装配期的契约检查会当场拒绝它。
        handler = ConformingHandler()
        app = create_a2a_app(
            handler,
            name="BillingAgent",
            description="装配判据",
            version="1.0.0",
            url="http://localhost:8090/a2a/",
            task_observer=_noop_observer,
            task_tenant_of=tenant_of,
        )
        # **取处理器实际持有的那个存储**，不取 `app.state.task_store`——
        # 后者只是导出，改它不影响执行链路（同文件既有判据已钉住这条）。
        return app.state.request_handler

    def test_the_store_the_handler_holds_refuses_a_cross_tenant_read(self) -> None:
        """真实装配出来的存储拒绝跨租户读。

        **这条能失败**：`create_a2a_app` 不把归属解析传给 `_observed` 时，
        包装件在读这一侧完全透明，本条转红——而 `wrap_task_store` 的判据全绿。
        """

        owner_of = {"task-1": "t-owner"}
        handler = self._assembled(tenant_of=lambda tid: owner_of.get(tid, ""))
        store = _innermost_store(handler)

        # **必须是协议库的真类型**：真实存储对参数做 protobuf 操作，
        # 鸭子对象在 `CopyFrom` 那一步炸。这条是部署级 E2E 抓出来过的形态——
        # 替身存储只读 `.id`，于是「参数是不是真类型」在进程内一次都没被验到。
        asyncio.run(store.save(_pb_task("task-1"), _pb_ctx("t-owner")))

        assert asyncio.run(store.get("task-1", _pb_ctx("t-intruder"))) is None, (
            "真实装配链路上跨租户读到了别人的 Task——归属解析没传进 `create_a2a_app`"
        )
        assert asyncio.run(store.get("task-1", _pb_ctx("t-owner"))) is not None

    def test_without_a_resolver_the_assembly_stays_transparent(self) -> None:
        """不传归属解析时读这一侧完全透明——默认不改变任何既有行为。"""

        handler = self._assembled(tenant_of=None)
        store = _innermost_store(handler)

        asyncio.run(store.save(_pb_task("task-1"), _pb_ctx("t-owner")))
        assert asyncio.run(store.get("task-1", _pb_ctx("t-anyone"))) is not None

    def test_a_handler_wrapper_reaches_the_routes(self) -> None:
        """宿主给的处理器包装件必须**对路由生效**（`FEAT-017:146` 的闸门靠它落地）。

        与任务存储同构的陷阱：路由在 `create_a2a_app` 内部就已绑定处理器，
        宿主拿到 `app.state.request_handler` 再包一层挂回去是无效的——
        对外服务的仍是工厂建的那个。流引用闸门若走那条路，
        **对外表现是「闸门装好了」而实际一次都不生效**。

        本条锁住：经入参给的包装件，出现在路由实际使用的那条链上。
        """
        from agent_runtime.bootstrap.a2a_app import create_a2a_app
        from agent_runtime.tests.doubles import ConformingHandler

        marks: list[str] = []

        class _Marker:
            def __init__(self, inner) -> None:
                self._inner = inner
                marks.append("wrapped")

            def __getattr__(self, name):
                return getattr(self._inner, name)

        app = create_a2a_app(
            ConformingHandler(),
            name="BillingAgent", description="装配判据", version="1.0.0",
            url="http://localhost:8090/a2a/",
            request_handler_wrapper=_Marker,
        )

        assert marks == ["wrapped"], "包装件没被调用——入参没接进装配"
        assert isinstance(app.state.request_handler, _Marker), "导出的处理器不是包装后的那个"

    def test_both_wrapping_points_offer_the_same_capabilities(self) -> None:
        """**两个包装点的能力必须一致**——否则漂移会静默复发。

        `BusRuntime.wrap_task_store` 与 `create_a2a_app` 内部的包装是同一件事的
        两个入口。一个带归属解析而另一个不带时，走哪个入口决定了那条防线
        开不开——而两条路径各自的判据都会绿。

        判的是**构造参数面**，不是行为：行为各自有判据，而参数面对不齐
        正是本次事故的形态（少传一个关键字参数，静态检查一句话都不说）。
        """
        import inspect

        from agent_runtime.adapters.outbound.bus.task_projector import (
            ProjectingTaskStore,
        )
        from agent_runtime.bootstrap import a2a_app

        wrapper_params = set(inspect.signature(ProjectingTaskStore.__init__).parameters)
        wrapper_params.discard("self")
        wrapper_params.discard("inner")

        observed_params = set(inspect.signature(a2a_app._observed).parameters)
        observed_params.discard("store")

        assert wrapper_params <= observed_params, (
            "包装件支持的能力没有全部经 `create_a2a_app` 的装配路径透出——"
            f"缺 {sorted(wrapper_params - observed_params)}。"
            "带着它的那个入口若零生产调用点，这条防线在生产中就是关闭的"
        )


class TestProjectorIsWired:
    """TC-017-039 状态投影器接进装配，且宿主拿得到包装任务存储的入口。

    **本仓的实证**：FEAT-027 的投射轨 65 条判据全绿而产品代码零构造——
    装配点没传，整条链路在生产中一帧都不产生。本类防的就是那个。
    """

    def test_the_runtime_exposes_a_projector(self) -> None:
        from agent_runtime.adapters.outbound.bus.task_projector import (
            TaskStateProjector,
        )

        runtime, _, _, _ = _build()
        assert isinstance(runtime.projector, TaskStateProjector)

    def test_the_deprecated_wrapping_entry_refuses_to_be_used(self) -> None:
        """`wrap_task_store` 调用即抛——**它曾是一个陷阱**。

        该方法按「宿主取 `app.state.task_store` 自己包一层」设计，而那条路径
        实测无效（协议库处理器在宿主拿到导出之前就已持有存储实例）。
        它带着归属解析而真正生效的包装点不带，于是跨租户读核验在生产中
        整个透明放行，同时它自己的判据全绿——**判据在验一条没人走的路**。

        **静默返回一个不生效的包装件比抛出危险得多**：前者让调用方以为接好了。
        本条锁住「调它必须炸」，并要求错误信息指出正确入口——
        不指路的废弃等于把人留在原地。
        """
        runtime, _, _, _ = _build()

        class _Store:
            @staticmethod
            async def save(task, context=None):
                ...

            @staticmethod
            async def get(task_id, context=None):
                return None

            @staticmethod
            async def delete(task_id, context=None):
                ...

        with pytest.raises(RuntimeError) as excinfo:
            runtime.wrap_task_store(_Store())

        message = str(excinfo.value)
        assert "task_observer" in message and "task_tenant_of" in message, (
            f"废弃信息没指出正确入口：{message}"
        )

    def test_the_configured_tenant_reaches_the_envelope_check(self) -> None:
        """装配把配置的租户传到信封校验（`FEAT-017:164`）。

        **判的是接线**：领域层那条校验有自己的判据，但装配不传下去时它整个不执行
        （未配租户即跳过，与目标匹配同形）——于是任何租户的事件都会被消费，
        而对外表现是「一切正常」。实测过：装配那一行去掉后本条转红。
        """
        settings = BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-mine")
        delivery = _Delivery([_event(tenantId="t-other")])
        publisher = _Publisher()
        runtime = build_bus_consumer(
            settings, request_handler=_Handler(), delivery=delivery, publisher=publisher
        )
        assert runtime is not None, "开关已开却没装配出总线消费"
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        # **越界事件一条投影都不发**：往那个租户发拒绝投影本身就是跨租户写
        # （`FEAT-017:56`／`:164`，上游同法）。判据 `test_bus_consume_use_case.py`
        # 的 `TestTenantScopeViolationIsSilent` 验语义，本条验装配把租户传下去了。
        kinds = [p.kind.value for p in publisher.sent]
        assert kinds == [], f"别的租户的事件产生了投影：{kinds}"
        # **确认必须发生**：不确认会让 broker 一直重投一条永远不会被接受的事件。
        assert delivery.acknowledged, "越界事件没确认，broker 会一直重投"

    def test_the_deprecated_handler_wrapper_refuses_to_be_used(self) -> None:
        """`wrap_request_handler` 调用即抛——**它与 `wrap_task_store` 是同一个陷阱**。

        它要求宿主先有 `BusRuntime`，而那时 app 已建好、路由已绑定处理器，
        包完挂回去对外不生效。门禁 `tools/wiring_reachability_guard.py`
        第一次运行就抓出它零生产调用点，而部署宿主自己拼了一份等价实现——
        两份必然漂开。
        """
        runtime, _, _, _ = _build()

        with pytest.raises(RuntimeError) as excinfo:
            runtime.wrap_request_handler(object())

        message = str(excinfo.value)
        assert "build_stream_reference_gate" in message, f"废弃信息没指出正确入口：{message}"

    def test_the_module_level_gate_factory_wraps_the_handler(self) -> None:
        """模块级工厂造出的包装件是流引用闸门。

        **模块级而不是挂在装配产物上**：闸门要在 `create_a2a_app` 那一刻套上，
        而装配产物要等 app 建好才存在——顺序环由「宿主先建引用服务」打破。
        """
        from agent_runtime.adapters.inbound.a2a.stream_reference_gate import (
            StreamReferenceGate,
        )
        from agent_runtime.bootstrap.bus_wiring import build_stream_reference_gate

        class _Inner:
            @staticmethod
            async def on_subscribe_to_task(params, context=None):
                yield {"event": "x"}

        gate = build_stream_reference_gate(
            references=object(), admissions=object(), tenant_id="t-1"
        )
        assert isinstance(gate(_Inner()), StreamReferenceGate)

    def test_the_use_case_hands_the_tenant_to_the_projector(self) -> None:
        """受理成功后把租户记给投影器。

        **这条能失败**：用例层不调 `remember_tenant` 即转红。
        标准入口建的 Task 没有租户字段，不记则那个 Task 的状态投影一条都发不出。
        """
        runtime, _, _, _ = _build()
        asyncio.run(runtime.lifecycle._consumer.run_once())  # noqa: SLF001

        # 受理时记下的租户，投影器据它反查
        remembered = runtime.projector._task_tenants  # noqa: SLF001
        assert remembered, "受理后没有把租户记给投影器"
        assert "t-1" in remembered.values()


class TestHostPortShapesAreCheckedAtAssembly:
    """宿主自带的总线端口实现按现行形态在装配期核对（迭代 1 第 5 阶段总线整改）。

    期望值来源：端口定义 `agent_runtime/ports/bus.py` 的现行方法与关键字参数；升级手册「端口变化」各节的既有口径
    （仓外自带实现的宿主要补齐）。**怎样才会失败**：此前按基线形态写的实现（投影记录只有 `mark_published`、
    准入预留不收请求标识与路由三项）照常装配，运行期每条投影都发不出、受理已确认。
    """

    @staticmethod
    def _assemble(**ports: Any) -> Any:
        return build_bus_consumer(
            BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1"),
            request_handler=_Handler(), delivery=_Delivery([]), publisher=_Publisher(), **ports,
        )

    def test_a_projection_store_of_the_old_shape_is_refused_by_name(self) -> None:
        class _OldProjections:
            async def mark_published(self, tenant_id: str, event_id: str) -> bool:
                return True

        with pytest.raises(TypeError) as raised:
            self._assemble(projections=_OldProjections())
        text = str(raised.value)
        assert "projections" in text and "_OldProjections" in text
        assert all(f"缺方法 {name}" in text for name in ("append", "is_published", "pending"))
        assert "UPGRADE-GUIDE" in text

    def test_an_admission_store_whose_reserve_lacks_the_new_keywords_is_refused(self) -> None:
        from agent_runtime.adapters.outbound.bus.memory_store import InMemoryAdmissionStore

        class _OldAdmission(InMemoryAdmissionStore):
            async def reserve(  # type: ignore[override]
                self, key, *, task_id, family, correlation_id, request_digest, trace_id=""
            ):
                raise AssertionError("不该走到运行期")

        with pytest.raises(TypeError) as raised:
            self._assemble(admission=_OldAdmission())
        text = str(raised.value)
        assert "reserve 不收关键字参数 request_id, source_service_id, target_service_id, route_handle" in text

    def test_a_projector_without_repair_is_refused(self) -> None:
        class _Projector:
            def remember_tenant(self, task_id: str, tenant_id: str) -> None:
                return None

            async def observe(self, task: Any) -> None:
                return None

            async def project_current(self, tenant_id: str, task_id: str) -> None:
                return None

        with pytest.raises(TypeError, match="缺方法 repair"):
            self._assemble(projector=_Projector())

    def test_positional_only_poll_limit_is_refused_at_assembly(self) -> None:
        class _PositionalDelivery(_Delivery):
            async def poll(self, max_items, /):
                return []

        with pytest.raises(TypeError, match="poll 不收关键字参数 max_items"):
            build_bus_consumer(
                BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1"),
                request_handler=_Handler(), delivery=_PositionalDelivery([]), publisher=_Publisher(),
            )

    def test_the_shipped_implementations_pass(self) -> None:
        from agent_runtime.adapters.outbound.bus.memory_store import (
            InMemoryAdmissionStore,
            InMemoryProjectionStore,
        )
        from agent_runtime.adapters.outbound.bus.redis_admission import (
            RedisAdmissionStore,
            RedisProjectionStore,
        )
        from agent_runtime.tests.doubles import ConformingCache

        cache = ConformingCache()
        assert self._assemble(admission=InMemoryAdmissionStore(), projections=InMemoryProjectionStore()) is not None
        assert self._assemble(
            admission=RedisAdmissionStore(cache, ttl_s=60), projections=RedisProjectionStore(cache, ttl_s=60)
        ) is not None


class TestOneRelayForAllProjections:
    """宿主先建投影器时，中继配置同样作用于状态投影（迭代 1 第 5 阶段总线整改）。

    期望值来源：上游 `BusConsumerAutoConfiguration` 只建一个 `BusResponseRelay`（按 `BusConsumerProperties.Tuning`），
    用例与 `BusTaskProjectionCoordinator` 共用。**怎样才会失败**：此前投影器保留它构造时按缺省建的中继（5 次、0.1 秒），
    `relay_max_attempts`、`relay_backoff_s` 只对用例层自己发的投影生效。
    """

    def test_a_host_built_projector_uses_the_configured_relay(self) -> None:
        from agent_runtime.adapters.outbound.bus.memory_store import (
            InMemoryAdmissionStore,
            InMemoryProjectionStore,
        )
        from agent_runtime.adapters.outbound.bus.task_projector import TaskStateProjector

        admission, projections, publisher = InMemoryAdmissionStore(), InMemoryProjectionStore(), _Publisher()
        projector = TaskStateProjector(admission=admission, publisher=publisher, projections=projections)
        runtime = build_bus_consumer(
            BusSettings(enabled=True, service_id=_SERVICE, tenant_id="t-1", relay_max_attempts=1, relay_backoff_s=2.0),
            request_handler=_Handler(), delivery=_Delivery([]), publisher=publisher,
            admission=admission, projections=projections, projector=projector,
        )
        assert runtime is not None
        assert runtime.projector.relay is runtime.use_case.relay
        relay = runtime.use_case.relay
        assert (relay._max_attempts, relay._initial_backoff_s) == (1, 2.0)  # noqa: SLF001
        assert runtime.lifecycle._relays == (relay,)  # noqa: SLF001
