# coding: utf-8

"""FEAT-017 的四个端口。

## 这一层的唯一约束：broker 概念挡在外面

权威 `Technical-AF/docs/develop/02-features/`CL-fb7d2e87b0a9``
是 MUST——「runtime 特性文档、**接口**和业务 handler 不得依赖 RocketMQ、Kafka、topic、
offset、consumer group、broker retry 或 outbox 表」。**「接口」逐字在列**，所以这份文件
是那条 MUST 的主要落地位置。

具体做法：端口方法收**中立事件信封**，不收 broker 的消息对象；确认动作经
`acknowledge(message_id, tenant_id)` 表达，不暴露 offset 或 ack 句柄。依赖一旦从这里
漏进来，换 broker 就要改领域代码——而那正是这条 MUST 要防的事。

判据 `agent_runtime/tests/test_bus_ports.py` 的 `TestPortsHaveNoBrokerConcepts`
按 AST 扫本文件的参数名与类型标注。
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import (
    Any,
    AsyncIterator,
    List,
    Mapping,
    Optional,
    Protocol,
    Tuple,
    runtime_checkable,
)

from agent_runtime.domain.bus.admission import (
    AdmissionKey,
    AdmissionOutcome,
    AdmissionRecord,
)
from agent_runtime.domain.bus.envelope import BusEventEnvelope
from agent_runtime.domain.bus.event_types import EventFamily
from agent_runtime.domain.bus.projection import BusProjection


@runtime_checkable
class BusDeliveryPort(Protocol):
    """总线投递侧：取事件、确认、拒收。"""

    def poll(self, *, max_items: int) -> AsyncIterator[Mapping[str, Any]]:
        """取待处理事件的**原始映射**。

        **返回原始映射而不是已解析的信封**：解析要按本 runtime 的 schema 版本与
        服务身份来判，那两项是装配期的事实，投递侧不知道。让它解析等于把校验规则
        复制到适配层，而校验顺序是有语义的（`CL-7dfb2059624d`）。

        上限由调用方给，不在端口内部决定——它是背压闸的一部分。
        """
        ...

    async def acknowledge(self, message_id: str, *, tenant_id: str) -> None:
        """确认这条投递已被本 runtime 收下。

        **收下不等于做完**（`CL-212432c8c82b`）。带租户是因为投递去重键含它
        （`租户 + 消息标识 + 消费方服务标识`），实现侧据此定位。

        **签名里没有 offset、没有 ack 句柄、没有 broker 客户端**——见模块文档。
        """
        ...

    async def reject(self, message_id: str, *, tenant_id: str, requeue: bool) -> None:
        """不确认。`requeue=True` 表示「本 runtime 此刻处理不了，请重投」。

        **确定性拒绝走 `acknowledge` 不走这里**：那种消息重投多少次结果都一样，
        不确认只会让它反复投递直到进死信队列（详设 §4.1）。
        """
        ...


@dataclass(frozen=True)
class BridgeOutcome:
    """控制面桥的返回。

    **定义在端口这一侧**：它是 `ControlPlaneBridge.dispatch` 的返回类型，
    放在适配层会让端口反向依赖适配层——那正是依赖倒置要防的方向。

    字段 stream_ref：流可订阅时带它，用例层据此发流准备投影。两类事件会带：订阅类事件，与**以流式方法
        发消息的创建类事件**（上游 `BusDispatchResult.streaming(...)` 置 `streamReady=true`，
        `RuntimeBusEventConsumer.admitAndProject` 随之 `projectStreamReady`）；阻塞式发消息不带。流准备是接受之后
        单独的一条投影，不与接受合并（`CL-de9a9ccdceb6` 要求接受与流准备分离）。
    """

    task_id: str
    created: bool
    stream_ref: str = ""
    payload: Optional[Mapping[str, Any]] = None


class BridgeRequestInvalid(ValueError):
    """桥判定这次请求确定失败：请求本身不合法（参数不合法、形态不对），或标准入口对它给出了
    协议层的确定失败（目标 Task 不存在、操作不支持等）。重投改变不了结论，用例层投失败投影并确认。

    **定义在端口这一侧**，理由同 `BridgeOutcome`：用例层要据它投失败投影，
    而用例层不 import 适配层。

    **对外错误码与失败载荷由桥算好随异常带出**，用例层原样投出、不解读：选码规则与
    错误响应体的形态属于所承载的协议，协议名与协议错误码不下沉到内层。

    - `error_code`：失败投影的对外错误码；
    - `failure_payload`：失败投影的载荷；为空时投影不带载荷（上游取不到请求标识的
      Task 不存在、操作不支持两支就不带错误响应）。

    上游对应物：`BusA2AJsonRpcSupport.RequestException`（携带请求标识与 `A2AError`），
    经 `RequestHandlerBusA2aBridge.A2ARequestFailure` 交给 `RuntimeBusEventConsumer.failedA2ARequest`。
    """

    def __init__(
        self,
        reason: str,
        *,
        error_code: str,
        failure_payload: Optional[Mapping[str, object]],
    ) -> None:
        super().__init__(reason)
        self.error_code = error_code
        self.failure_payload = failure_payload


@runtime_checkable
class ControlPlaneBridge(Protocol):
    """事件 → 标准 A2A 请求 → 标准入口。

    用例层只认 `validate`、`dispatch`、`query_failure_response`（预检、送入、构造查询失败响应）：
    不知道背后是 a2a-sdk 还是别的什么，那是适配层的事。声明成协议而不是裸 `Any`，静态检查才
    看得见这条依赖边，换实现时方法名写错不必等到运行期才知道（同仓 `ports/session.py` 因同样
    理由把会话存储收成协议）。沿革见台账 NAR-0677。
    """

    async def validate(self, envelope: BusEventEnvelope) -> None:
        """只判事件载荷里的请求合不合法，不进标准入口；不合法抛 `BridgeRequestInvalid`。

        **用例层在准入预留之前调它**：不合法的请求不留预留记录。留下的话记录停在「已预留」，
        同一幂等键重投时被判成复用、发出指向一个从未建成的 Task 的接受投影。
        上游同时序：`RuntimeBusEventConsumer.consumeCreation` 先解析请求、再查找与预留准入记录。
        """
        ...

    async def dispatch(
        self, envelope: BusEventEnvelope, *, task_id: str
    ) -> "BridgeOutcome":
        """把一条事件送进标准入口，返回任务标识与流引用。"""
        ...

    def query_failure_response(self, inline_payload: str, reason: str) -> Optional[Mapping[str, Any]]:
        """查询事件确定失败时随失败投影带回的错误响应载荷；取不到请求标识返回 `None`。

        错误响应的形态是协议知识，由桥给（上游 `RuntimeBusEventConsumer.queryFailureData` 经桥取请求标识、
        拼 -32603 错误响应）。
        """
        ...


@runtime_checkable
class BusResponsePublisher(Protocol):
    """投影发布侧。"""

    async def publish(self, projection: BusProjection) -> None:
        """发布一条投影事件。发回总线的内联载荷由实现侧经 `adapters/bus_wire.encode_projection` 编码
        （上游 `AgentBusProjectionJsonCodec.encode`）。

        **幂等由调用方经 `ProjectionStore` 保证，不在这里**：本端口的实现是
        一次网络写，它无从知道「这条发过没有」。把幂等塞进实现会让每个实现
        各写一份判定，而判定的键（`租户 + 事件标识`）是领域事实。
        """
        ...


@runtime_checkable
class StreamReferenceResolving(Protocol):
    """流引用解析。

    **只声明一个动作**：标准订阅路径上的闸门要问「这个引用配不配这个 Task」，
    它不需要知道引用怎么签发、存在哪、怎么过期。

    **抽成端口是为了不让两个适配件互相依赖**：签发方在总线的进站适配件里，
    闸门在标准入口的进站适配件里——同层横向依赖会让两侧耦合在一个
    谁也不拥有的约定上（`tools/layer_lateral_guard.py` 阻断的正是这个）。
    """

    def resolve(self, ref: str, *, tenant_id: str, task_id: str) -> bool:
        """这个引用是不是签发给「该租户的该 Task」的，且尚未过期。

        **返回否而不是抛**：不存在、绑到别的 Task、过期三种情形对调用方是同一件事——
        分开告知等于把引用表的内容一点点漏出去。
        """
        ...


@runtime_checkable
class AdmissionStore(Protocol):
    """
    准入记录存储。``reserve``、``admit``、``reject`` 三个方法覆盖状态机的全部转移
    （详设 SS4.2）；``get``、``find_by_task_id``、``list_records`` 三个只读。
    """

    async def reserve(
        self,
        key: AdmissionKey,
        *,
        task_id: str,
        family: EventFamily,
        correlation_id: str,
        request_digest: str,
        trace_id: str = "",
        request_id: "str | int | float | None" = None,
        source_service_id: str = "",
        target_service_id: str = "",
        route_handle: str = "",
    ) -> Tuple[AdmissionOutcome, AdmissionRecord]:
        """按「租户 + 幂等键」预留，返回 (结果, 记录)。

        结果三分：新建、复用（摘要相同）、冲突（摘要不同）。

        **冲突不抛异常**：它是一种正常结果，要走投影发布（发 `*_REJECTED`），
        不是错误路径。抛异常会让调用方在 `except` 里判业务分支。
        """
        ...

    async def admit(self, key: AdmissionKey, *, task_id: str = "") -> None:
        """转「已受理」，并可校正任务标识。

        **为什么要能校正**：预留时用的是确定性派生值（租户 + 幂等键），
        而标准入口是 Task 的所有者、可能给出另一个。不校正时重投复用预留值，
        两次投影里的任务标识不同——调用方正是据它关联同一次调用。
        """
        ...

    async def reject(self, key: AdmissionKey, *, reason: str) -> None:
        """转「已拒绝」。**只用于准入前的确定性拒绝**——已有 Task 之后的失败
        由 Task 终态承载，不回写这里（详设 §4.4）。
        """
        ...

    async def get(self, key: AdmissionKey) -> Optional[AdmissionRecord]:
        """按「租户 + 幂等键」读记录。

        用例层与状态投影器都不经端口调它：回应投影的族按本条事件的类型取（待修清单 N107），状态投影经
        `find_by_task_id` 取记录。保留它是为了实现侧与判据按幂等键读回记录（Redis 版在自身的转移方法里也用它）。
        故装配期核对宿主自带的准入存储时不要求它（`build_bus_consumer`）。
        """
        ...

    async def find_by_task_id(
        self, tenant_id: str, task_id: str
    ) -> Optional[AdmissionRecord]:
        """按「租户 + 任务标识」反查。

        **为什么需要第二条查询路径**：状态投影是从 Task 那一侧来的——观察到某个
        Task 进了等待输入，要回答「它属于哪个租户、哪一族、哪个 correlation」。
        那时手上只有任务标识，没有幂等键。上游同法（`InMemoryBusTaskAdmissionStore`
        的 `findByTaskId`）。

        **租户在参数里，不是查完再比**：按任务标识全表扫再过滤租户，等于跨租户
        读了一次（`CL-080a2ff2b87f` 禁止的正是这个），且实现侧的键面本就带租户。
        """
        ...

    async def list_records(self, tenant_id: str, limit: int) -> List[AdmissionRecord]:
        """本租户的准入记录，最多 `limit` 条（上游 `InMemoryBusTaskAdmissionStore.list`，修复扫描用）。"""
        ...


class ObservedTaskStatus(Protocol):
    """被观察 Task 的状态面。

    `timestamp` 的类型随实现而异——标准入口下是协议库的时间戳对象，
    进程内替身下可能是浮点秒。投影器按类型分派，端口只承诺「有这个字段」。
    """

    @property
    def state(self) -> object:
        ...

    @property
    def timestamp(self) -> object:
        ...

    @property
    def message(self) -> object:
        """等待输入时的提示消息（正文与续接锚点都在它上面）。

        **权威 `CL-a3a2249a79cf` 要求等待输入投影带四项**：任务标识、
        输入需求描述、correlation、可恢复上下文引用。前者与 correlation
        从准入记录取，后两项在这里——处理器发出的问题正文与交互标识
        由标准入口写进 Task 的状态消息。

        **投影器不单读它**：等待输入投影照上游 `streamingEvent` 序列化整个 Task，
        状态消息随 Task 一起进 `a2aResponse`；终态投影照上游 `terminalFacts` 去掉它。声明它是
        为了写明那两项的出处：真 Task 的状态消息缺了，等待输入投影照样发得出去，调用方却拿不到
        等的是什么与续接锚点。

        **字段名取协议库的真名**（`TaskStatus.message`）。**替身的字段名要照着真类型抄**：
        替身自起的名字会让进程内判据全绿，而真链路上取不到任何东西。

        非等待输入的状态上没有这一项，实现可返回空。沿革见台账 NAR-0678。
        """
        ...


class ObservedTask(Protocol):
    """被观察的 Task：**只声明投影器按属性取的那三个面**（标识、状态、元数据）。

    投影载荷另经 `bus_wire` 序列化**整个** Task（协议库对象走 protobuf 映射，含 `contextId`、`history`、
    `artifacts`；替身按属性取标识、`contextId` 与状态），那一面随协议库的 Task 类型走，不在本协议里逐项声明。

    **不标协议库的 Task 类型**：端口是内层，标了它就把协议库的类型钉进内层，
    与依赖倒置相反。**也不留裸 `Any`**——那样静态检查看不见这条依赖边，
    传一个完全无关的对象进来同样不报。

    投影器实现侧仍用 `getattr` 逐个取：协议库的 Task 是生成类，
    缺字段时抛的是属性错误而不是投影跳过，而**投影跳过是本特性要的行为**
    （`CL-3a3e359ed7d7`／`:51` 只在能判定状态时发投影）。
    """

    @property
    def id(self) -> str:
        ...

    @property
    def status(self) -> ObservedTaskStatus:
        ...

    @property
    def metadata(self) -> object:
        ...


@runtime_checkable
class TaskStateProjecting(Protocol):
    """Task 状态观察与投影。

    **用例层只调前三个方法**：它不知道投影器背后怎么读 Task、怎么派生 revision，
    那是适配层的事；声明成协议而不是裸 `Any`，静态检查才看得见这条依赖边。
    第四个 `repair` 由装配层交给修复扫描（`BusProjectionRepairer` 的 `repair_task_states`），
    装配期核对宿主自带的投影器时同样要求它。沿革见台账 NAR-0679。
    """

    def remember_tenant(self, task_id: str, tenant_id: str) -> None:
        """受理时记下这个 Task 属于哪个租户。

        **标准入口建的 Task 没有租户字段**（`FEAT-001` 的 Task 表面只有 id 与
        contextId），而投影要按租户反查准入记录——不记则那个 Task 的状态投影
        一条都发不出。
        """
        ...

    async def observe(self, task: ObservedTask) -> None:
        """观察一次 Task 状态；是投影时机就发投影。"""
        ...

    async def project_current(self, tenant_id: str, task_id: str) -> None:
        """按当前状态补投一次。

        执行期的落盘可能早于「记下租户」那一步，受理完成后回读一次把窗口补上。
        """
        ...

    async def repair(self, tenant_id: str, limit: int) -> int:
        """对本租户已受理的准入记录按当前状态各补投一次，返回补投的记录数。

        上游 `TaskStoreProjectionPostProcessor.repair`，修复扫描逐租户调它。
        """
        ...


@runtime_checkable
class ProjectionStore(Protocol):
    """投影发布幂等的记录。

    **与准入记录分开**：一个 Task 会有多条投影，合并会让「这个 Task 受理过吗」
    与「这条投影发过吗」共用一条记录，而它们的生命周期不同。
    """

    async def append(self, projection: BusProjection) -> bool:
        """落一条投影记录（状态「未发布」）。同一「租户 + 事件标识」已落过即返回 `False`、不改原记录。

        上游 `InMemoryBusResponseProjectionStore.append`。**必须原子**：两个副本同时落同一条时只能一方为真，
        否则两边都去发布、调用方收到两条同样的事件（Redis 版走 `setnx`）。
        """
        ...

    async def is_published(self, tenant_id: str, event_id: str) -> bool:
        """这条投影发布成功过没有（上游 `isPublished`）。"""
        ...

    async def mark_published(self, tenant_id: str, event_id: str) -> None:
        """标记已发布。**只在发布成功之后调**（上游 `BusResponseRelay.attempt`）。"""
        ...

    async def pending(self, tenant_id: str, limit: int) -> List[BusProjection]:
        """本租户已落记录而未发布的投影，按发生时刻升序，最多 `limit` 条（上游 `pending`，修复扫描用）。"""
        ...
