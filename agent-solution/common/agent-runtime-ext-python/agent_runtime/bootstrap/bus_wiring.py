# coding: utf-8

"""FEAT-017 的装配：开关、端口注入、生命周期。

## 开关关闭时什么都不建

**不是「建好了但不订阅」**。后者会让 broker 侧仍然认为本 runtime 在消费，于是发给它的
事件堆在队列里没人处理——那比根本没接更坏，因为监控上看不出异常。详设 §11.2 逐字：
关闭时不订阅、不消费、不发布。

`build_bus_consumer` 在开关关闭时返回 `None`，调用方据此跳过整个挂载。

## 服务身份为空时装配期拒绝启动

**不静默降级为「接受所有目标」**：那会让本 runtime 消费掉发给别人的事件，
而两侧都看不出异常——发送方以为送到了，本方以为这本来就是自己的。
用例层的构造函数对它有硬校验，本件让那条校验在装配期而不是首条事件到达时触发。

## 标准入口那个 handler 实例从外面传进来

**不在这里另建一个**：两条入口各建一个实例会让在途流登记表分裂，取消与订阅在两张表上
各看各的，而那种错不会有任何东西报错（权威 `CL-5fe539dfef59` 要的是同一个控制面）。
"""
from __future__ import annotations

import inspect
import logging
import math
from dataclasses import dataclass
from typing import Any, Optional

from agent_runtime.adapters.inbound.bus.a2a_bridge import A2AControlPlaneBridge
from agent_runtime.adapters.inbound.bus.consumer import (
    BusConsumerLifecycle,
    BusEventConsumer,
)
from agent_runtime.adapters.inbound.bus.stream_reference import (
    DEFAULT_TTL_S,
    StreamReferenceService,
)
from agent_runtime.adapters.outbound.bus.memory_store import (
    DEFAULT_CAPACITY,
    InMemoryAdmissionStore,
    InMemoryProjectionStore,
)
from agent_runtime.adapters.outbound.bus.redis_admission import (
    RedisAdmissionStore,
    RedisProjectionStore,
)
from agent_runtime.adapters.outbound.bus.task_projector import (
    TaskStateProjector,
)
from agent_runtime.application.bus_consume import BusConsumeUseCase
from agent_runtime.application.bus_projection_relay import (
    DEFAULT_INITIAL_BACKOFF_S,
    DEFAULT_MAX_ATTEMPTS,
    DEFAULT_REPAIR_INTERVAL_S,
    BusProjectionRepairer,
    BusResponseRelay,
)
from agent_runtime.domain.bus.envelope import is_java_blank
from agent_runtime.ports.bus import AdmissionStore

_logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class BusSettings:
    """总线消费的配置（详设 §6）。

    **由宿主构造并注入，产品代码不自建实例**——与远端调用配置同法，
    判据从装配面机械核对，不靠约定。
    """

    enabled: bool = False
    service_id: str = ""
    #: 本 runtime 在总线上的租户。**一个实例只服务一个租户**——
    #: 上游同法（其信封校验逐字比对配置值，不等即拒绝消费）。开关打开时必填，空白在装配期拒绝
    #: （上游 `BusConsumerAutoConfiguration.tenantId`，待修清单 N121）。
    tenant_id: str = ""
    max_in_flight: int = 32
    stream_ref_ttl_s: float = DEFAULT_TTL_S
    admission_capacity: int = DEFAULT_CAPACITY
    #: 准入记录在 Redis 里的存活期。**与 Task 快照同量级**——准入记录是那次调用的
    #: 附属物，它活得比 Task 短就意味着 Task 还在而幂等保护已经没了。
    admission_ttl_s: int = 604800
    #: 投影发布中继与修复扫描的参数（待修清单 N100），缺省逐字照上游 `BusConsumerProperties.Tuning`：
    #: 发布最多 5 次、首次退避 0.1 秒（其后每次翻倍）、修复扫描每 5 秒一轮。
    relay_max_attempts: int = DEFAULT_MAX_ATTEMPTS
    relay_backoff_s: float = DEFAULT_INITIAL_BACKOFF_S
    repair_interval_s: float = DEFAULT_REPAIR_INTERVAL_S

    def __post_init__(self) -> None:
        # **只在开关打开时校验其余项**：关闭时它们不参与任何路径，
        # 校验它们会让「装了配置但没打开」这种完全合法的部署起不来。
        if not self.enabled:
            return
        if not self.service_id:
            raise ValueError(
                "总线消费已开启但未配置 service_id——空身份等于接受所有目标事件，"
                "会消费掉发给别人的事件，而发送方与本方都看不出异常"
            )
        if is_java_blank(self.tenant_id or ""):
            raise ValueError(
                "总线消费已开启但未配置 tenant_id——上游同一配置在装配期拒绝"
                "（agent-bus.tenant is required when broker is configured）"
            )
        for name, value in (
            ("max_in_flight", self.max_in_flight),
            ("stream_ref_ttl_s", self.stream_ref_ttl_s),
            ("admission_capacity", self.admission_capacity),
            ("admission_ttl_s", self.admission_ttl_s),
            ("relay_max_attempts", self.relay_max_attempts),
            ("relay_backoff_s", self.relay_backoff_s),
            ("repair_interval_s", self.repair_interval_s),
        ):
            if value <= 0:
                raise ValueError(f"总线配置 {name} 须为正数，实为 {value}")
        # 中继与修复扫描三项另判类型与有限：非数使 `attempt < 次数` 恒假（一次都不重试）、传给 `asyncio.sleep`
        # 后永不醒；小数次数无意义。上游以 `int` 与 `Duration` 承载，这些值进不来。
        if isinstance(self.relay_max_attempts, bool) or not isinstance(self.relay_max_attempts, int):
            raise ValueError(f"总线配置 relay_max_attempts 须为整数，实为 {self.relay_max_attempts!r}")
        for name, seconds in (("relay_backoff_s", self.relay_backoff_s), ("repair_interval_s", self.repair_interval_s)):
            if not math.isfinite(seconds):
                raise ValueError(f"总线配置 {name} 须为有限正数，实为 {seconds}")


@dataclass(frozen=True)
class BusRuntime:
    """装配产物。宿主拿它挂启停。"""

    lifecycle: BusConsumerLifecycle
    stream_references: StreamReferenceService
    use_case: BusConsumeUseCase
    #: 状态投影器。**宿主要用它包装任务存储**——见 `wrap_task_store`。
    projector: TaskStateProjector
    #: 准入存储与本 runtime 的租户。**流引用闸门要用它们**——见 `wrap_request_handler`。
    admissions: AdmissionStore
    tenant_id: str

    @staticmethod
    def wrap_request_handler(request_handler: Any) -> Any:
        """**已废弃：宿主拿到处理器再包装是无效的，不要调它。**

        本方法要求宿主先有 `BusRuntime`，而那时 `create_a2a_app` 已经建好 app、
        路由已绑定处理器——包完挂回去对外不生效。**与 `wrap_task_store` 同一个陷阱。**

        它曾造成一次真实的防线关闭：本方法零生产调用点，而部署宿主自己拼了
        一份等价的闸门工厂，两份实现会漂开。门禁
        `tools/wiring_reachability_guard.py` 第一次运行就抓出了它。

        正确做法：用模块级的 `build_stream_reference_gate` 造工厂，
        经 `create_a2a_app` 的 `request_handler_wrapper` 入参传进去。

        **保留而不删除**：这段文档本身是要交付的事实，
        删掉会让后来者重新发明同一个陷阱。调用即抛，比静默返回一个
        永远不生效的包装件诚实。
        """
        raise RuntimeError(
            "wrap_request_handler 已废弃：宿主拿到处理器再包装无效（路由已绑定）。"
            "改用 build_stream_reference_gate 造工厂，经 create_a2a_app 的 "
            "request_handler_wrapper 入参传进去"
        )

    @staticmethod
    def wrap_task_store(task_store: Any) -> Any:
        """**已废弃：宿主自己包装任务存储是无效的，不要调它。**

        `create_a2a_app` 建的协议库处理器在宿主拿到导出之前就已持有存储实例，
        换掉 `app.state.task_store` 只改了导出（理由见 `instance_assembly` 的 `_observed`）。
        本方法带的 `tenant_of` 归属解析因此不在真正生效的包装点上，
        `CL-080a2ff2b87f`／`:164` 的跨租户读核验会整个透明放行。

        正确做法：把观察者与归属解析经 `create_a2a_app` 的 `task_observer`
        与 `task_tenant_of` 两个入参传进去。

        保留而不删除：判据仍引用它，且这段文档记录的是一个会被重新发明的陷阱。
        调用它即抛，比静默返回一个永远不生效的包装件诚实。沿革见台账 NAR-0550。
        """
        raise RuntimeError(
            "wrap_task_store 已废弃：宿主自己包装任务存储无效（协议库处理器"
            "在此之前已持有实例）。改用 create_a2a_app 的 task_observer 与 "
            "task_tenant_of 入参"
        )


def build_stream_reference_gate(
    *, references: Any, admissions: Any, tenant_id: str
) -> Any:
    """造一个把标准处理器包成带流引用闸门的工厂（`CL-58541c184acb`）。

    **模块级而不是挂在 `BusRuntime` 上**：闸门要在 `create_a2a_app` 那一刻套上
    （路由在那个工厂内部就绑定了处理器），而 `BusRuntime` 要等 app 建好才存在——
    挂在它上面时宿主只能在 app 之后调，那时包了也不生效。
    与任务存储那次是同一个陷阱。

    **返回工厂而非实例**：调用方那一刻手上还没有被包装的处理器。

    宿主用法（顺序不可调换）：

        references = StreamReferenceService()
        gate = build_stream_reference_gate(
            references=references, admissions=admission, tenant_id=TENANT)
        app = create_a2a_app(handler, ..., request_handler_wrapper=gate)
        runtime = build_bus_consumer(
            settings, request_handler=app.state.request_handler,
            references=references, admission=admission, ...)

    **引用服务由宿主先建、两边共用**：本装配要 app 建好的处理器，
    而闸门要在建 app 之前就有——先建引用服务打破这个顺序环。
    两处各建一份时闸门解析不了总线签发的引用，每一次合法订阅都被拒。
    """
    from agent_runtime.adapters.inbound.a2a.stream_reference_gate import (  # noqa: PLC0415
        StreamReferenceGate,
    )

    def _wrap(inner: Any) -> Any:
        return StreamReferenceGate(
            inner,
            references=references,
            admissions=admissions,
            runtime_tenant_id=tenant_id,
        )

    return _wrap


#: 宿主可自带的五个协作方各自须有的方法，以及方法须接受的关键字参数（总线端口 `agent_runtime/ports/bus.py`）。
#:
#: **装配期就查**：`runtime_checkable` 协议的 `isinstance` 只看方法名在不在，看不见新增的关键字参数；不查时仓外按
#: 旧形态写的实现照常装配，运行期每条投影都因属性错误落进用例层的兜底、一条都发不出，受理已确认、只留日志。
#: 各表与端口协议逐方法一致；准入存储的 `get` 产品代码不经端口调用，端口说明写明它不在核对之列。
_HOST_PORTS: dict[str, tuple[str, dict[str, tuple[str, ...]]]] = {
    "admission": (
        "准入记录存储 AdmissionStore",
        {
            "reserve": ("task_id", "family", "correlation_id", "request_digest", "trace_id", "request_id",
                        "source_service_id", "target_service_id", "route_handle"),
            "admit": ("task_id",),
            "reject": ("reason",),
            "find_by_task_id": (),
            "list_records": (),
        },
    ),
    "projections": (
        "投影记录存储 ProjectionStore",
        {"append": (), "is_published": (), "mark_published": (), "pending": ()},
    ),
    "projector": (
        "状态投影器 TaskStateProjecting",
        {"remember_tenant": (), "observe": (), "project_current": (), "repair": ()},
    ),
    "publisher": ("投影发布端 BusResponsePublisher", {"publish": ()}),
    "delivery": ("投递端 BusDeliveryPort", {"poll": ("max_items",), "acknowledge": ("tenant_id",),
                                          "reject": ("tenant_id", "requeue")}),
}


def _require_host_port(role: str, implementation: Any) -> None:
    """宿主传入的实现缺方法、或方法不收端口要求的关键字参数时，装配期抛可读的错误（升级手册「迭代 1：总线」一节）。"""
    port, methods = _HOST_PORTS[role]
    problems = []
    for name, keywords in methods.items():
        method = getattr(implementation, name, None)
        if not callable(method):
            problems.append(f"缺方法 {name}")
            continue
        try:
            parameters = inspect.signature(method).parameters.values()
        except (TypeError, ValueError):
            continue  # 取不到签名（内建或 C 实现）只查方法在不在
        if any(p.kind is inspect.Parameter.VAR_KEYWORD for p in parameters):
            continue
        accepted = {
            p.name for p in parameters
            if p.kind in (inspect.Parameter.POSITIONAL_OR_KEYWORD, inspect.Parameter.KEYWORD_ONLY)
        }
        missing = [k for k in keywords if k not in accepted]
        if missing:
            problems.append(f"{name} 不收关键字参数 {', '.join(missing)}")
    if problems:
        raise TypeError(
            f"总线装配：宿主传入的 {role}（{type(implementation).__name__}）不满足{port}的现行形态："
            f"{'；'.join(problems)}。端口变化见 upgrade/UPGRADE-GUIDE.md「迭代 1：总线」"
        )


def build_bus_consumer(
    settings: BusSettings,
    *,
    request_handler: Any,
    delivery: Any,
    publisher: Any,
    redis: Any = None,
    admission: Any = None,
    projections: Any = None,
    projector: Any = None,
    #: 流引用服务。**宿主要预先建它时经这里传进来**——标准订阅路径上的闸门
    #: 必须与本装配共用同一份映射，而闸门要在 `create_a2a_app` 那一刻就装上，
    #: 早于本函数（本函数要 app 建好的处理器）。宿主先建、两边共用，打破这个顺序环。
    references: Any = None,
    #: 批二（X7）：轨迹 tracer——给了则每条总线事件产 `bus.request` 根 span
    #: （信封 traceId 合成 remote parent 续根）。宿主从 `app.state.trajectory.tracer` 取。
    tracer: Any = None,
) -> Optional[BusRuntime]:
    """装配总线消费。**开关关闭时返回 `None`**，调用方据此跳过整个挂载。

    参数 request_handler：**标准入口那个实例**，不是同一个类的新实例。见模块文档。
    参数 delivery：投递端口的实现，由宿主提供——broker 接线归宿主与 agent-bus
        （权威 `CL-fb7d2e87b0a9` 明禁 runtime 依赖 broker 细节）。
    参数 publisher：投影发布端口的实现，同样由宿主提供。
    参数 redis：**给了就用跨重启的准入存储，不给就用进程内那版**。

        两版并存不是「有更好的就把旧的删掉」：进程内那版是**无 Redis 部署的唯一
        可用实现**（本地联调、单机演示），删掉它等于把本特性变成强依赖 Redis。
        权威 `CL-1497315dc055` 的 MUST 不限定「同一进程内」，故接了 Redis 的部署
        必须用跨重启那版——否则重启后重复投递会建出第二个 Task。
    """
    if not settings.enabled:
        _logger.info("总线事件订阅消费未开启：不订阅、不消费、不发布")
        return None
    for role, implementation in (
        ("admission", admission), ("projections", projections), ("projector", projector),
        ("publisher", publisher), ("delivery", delivery),
    ):
        if implementation is not None:
            _require_host_port(role, implementation)

    references = references or StreamReferenceService(
        ttl_s=settings.stream_ref_ttl_s
    )
    bridge = A2AControlPlaneBridge(
        request_handler=request_handler, stream_references=references
    )
    # **宿主给了就用它给的**：状态投影要在 `create_a2a_app` 之前包装任务存储，
    # 而那时本工厂还没跑——宿主只能先建好这三件再传进来。不给则本工厂自建。
    if admission is None:
        admission = (
            RedisAdmissionStore(redis, ttl_s=settings.admission_ttl_s)
            if redis is not None
            else InMemoryAdmissionStore(capacity=settings.admission_capacity)
        )
    if redis is None:
        _logger.warning(
            "总线的准入与投影记录用进程内存储：**重启后两者都丢失**——"
            "重复投递会建出第二个 Task，同一条投影会被重复发布。"
            "接入 Redis 即用跨重启那版（权威 `CL-1497315dc055` 与 :55 的 MUST 都不限定同一进程内）"
        )
    if projections is None:
        projections = (
            RedisProjectionStore(redis, ttl_s=settings.admission_ttl_s)
            if redis is not None
            else InMemoryProjectionStore(capacity=settings.admission_capacity)
        )
    relay = BusResponseRelay(
        store=projections, publisher=publisher,
        max_attempts=settings.relay_max_attempts, initial_backoff_s=settings.relay_backoff_s,
    )
    use_case = BusConsumeUseCase(
        bridge=bridge,
        admission=admission,
        projections=projections,
        publisher=publisher,
        service_id=settings.service_id,
        tenant_id=settings.tenant_id,
        relay=relay,
    )
    # **状态投影**：Task 进等待输入或终态时主动发投影（`CL-3a3e359ed7d7`／`:51`／`:196`）。
    # 不接任务存储时建不起来——那种部署形态下三条 MUST 不成立，故告警。
    if projector is None:
        projector = TaskStateProjector(
            admission=admission, publisher=publisher, projections=projections, relay=relay
        )
    elif isinstance(getattr(projector, "relay", None), BusResponseRelay) and projector.relay is not relay:
        # **宿主先建的投影器改用本装配这一个中继**（上游 `BusConsumerAutoConfiguration` 只建一个 `BusResponseRelay`，
        # 用例与 `BusTaskProjectionCoordinator` 共用）。宿主要在 `create_a2a_app` 之前建投影器（参考宿主即如此），
        # 那时它按缺省参数自建了一个中继：不换则 `relay_max_attempts`、`relay_backoff_s` 对全部状态投影（等待输入、
        # 终态）不生效，两个中继各排各的重试，且投影器落记录的存储可以与用例层不是同一个。
        projector.relay = relay
    use_case.attach_projector(projector)
    # 修复扫描按配置的租户取记录（上游 `BusProjectionRepairer` 同）；租户在装配期已判必填。
    configured = settings.tenant_id
    repairer = BusProjectionRepairer(
        store=projections, relay=relay,
        tenants=lambda: (configured,),
        repair_task_states=projector.repair,
    )

    consumer = BusEventConsumer(
        delivery=delivery, use_case=use_case, max_in_flight=settings.max_in_flight,
        tracer=tracer,
    )
    _logger.info(
        "总线事件订阅消费已装配：身份=%s 在处理上限=%s",
        settings.service_id, settings.max_in_flight,
    )
    return BusRuntime(
        lifecycle=BusConsumerLifecycle(
            consumer,
            repair=repairer.repair,
            repair_interval_s=settings.repair_interval_s,
            relays=tuple({id(r): r for r in (relay, getattr(projector, "relay", relay))}.values()),
        ),
        stream_references=references,
        use_case=use_case,
        projector=projector,
        admissions=admission,
        tenant_id=settings.tenant_id,
    )
