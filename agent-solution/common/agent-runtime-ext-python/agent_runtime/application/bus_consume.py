# coding: utf-8

"""消费一条总线事件的用例：校验 → 准入 → 桥接 → 投影 → 给出确认结论。

## 本件的核心判断只有一个：这条消息确认还是不确认

权威 `Technical-AF/docs/develop/02-features/`CL-212432c8c82b``
把确认边界定在「已可靠接收并落入 Task 控制面」，不等 Agent 执行终态。在这条边界之上
还有一个更细的分野，权威没有明写、由第一性推导得出（详设附录 A.2 已登记为非权威结论）：

- **确定性拒绝也确认**——校验失败是关于这条消息**本身**的判断，重投改变不了它。
  不确认只会让它反复投递直到进死信队列。
- **本 runtime 此刻处理不了**（存储抖动、发布通道断）**不确认**——它不是关于消息的
  判断，是本进程的暂时状态，重投是有意义的。

**把两者归成一类是这一层最贵的错**：全都确认，则存储抖动期间的事件永久丢失；
全都不确认，则一条格式错误的消息被反复投递。

## 它只认端口

四个协作方全部是 `agent_runtime/ports/bus.py` 里的协议。本件不 import 任何适配层，
也不 import 任何 broker 或框架类型——依赖方向一律向内（详设 §3.4）。
"""
from __future__ import annotations

import hashlib
import inspect
import json
import logging
import time
from dataclasses import dataclass
from typing import Any, Callable, Mapping, Optional

from agent_runtime.application.bus_projection_relay import BusResponseRelay
from agent_runtime.domain.bus.admission import AdmissionKey, AdmissionOutcome, AdmissionState
from agent_runtime.domain.bus.envelope import (
    DEADLINE_EXCEEDED,
    BusEventEnvelope,
    EnvelopeInvalid,
    envelope_text,
    is_java_blank,
    parse_envelope,
    request_id_of,
)
from agent_runtime.domain.bus.event_types import (
    CREATING_EVENTS,
    EventFamily,
    InboundEventType,
    ProjectionKind,
    family_of,
    family_of_name,
)
from agent_runtime.domain.bus.projection import BusProjection, ProjectionOrderViolation
from agent_runtime.domain.interrupt_anchor import java_double
from agent_runtime.ports.bus import (
    AdmissionStore,
    BridgeRequestInvalid,
    BusResponsePublisher,
    ControlPlaneBridge,
    ProjectionStore,
    TaskStateProjecting,
)

_logger = logging.getLogger(__name__)

#: 查询类事件。确定失败时按上游 `queryFailureData` 带错误响应的只有这两类（上游判事件名以
#: `_QUERY_REQUESTED` 结尾）。
_QUERY_EVENTS = frozenset(
    {InboundEventType.CLIENT_INVOCATION_QUERY_REQUESTED, InboundEventType.A2A_CALL_QUERY_REQUESTED}
)
#: 原始事件名的判法照上游逐字：以此结尾即算（信封未解析成功时，认不得的事件名也按它判）。
_QUERY_EVENT_SUFFIX = "_QUERY_REQUESTED"

#: 非创建类事件各自的成功投影类别（详设 §4.3 的入站矩阵）。
_PROJECTION_BY_EVENT = {
    InboundEventType.CLIENT_INVOCATION_QUERY_REQUESTED: ProjectionKind.RESPONSE,
    InboundEventType.A2A_CALL_QUERY_REQUESTED: ProjectionKind.RESPONSE,
    InboundEventType.CLIENT_STREAM_SUBSCRIBE_REQUESTED: ProjectionKind.STREAM_READY,
    InboundEventType.A2A_STREAM_SUBSCRIBE_REQUESTED: ProjectionKind.STREAM_READY,
}


@dataclass(frozen=True)
class BusConsumeOutcome:
    """消费一条事件的结论。

    字段 acknowledge：**这条消息确不确认**。见模块文档的两类分野。
    字段 reason：不确认时的原因，进日志——投递侧据它决定重投策略。
    """

    acknowledge: bool
    reason: str = ""

    @staticmethod
    def acknowledged(reason: str = "") -> "BusConsumeOutcome":
        return BusConsumeOutcome(acknowledge=True, reason=reason)

    @staticmethod
    def retry(reason: str) -> "BusConsumeOutcome":
        return BusConsumeOutcome(acknowledge=False, reason=reason)


class _TransientUnavailable(RuntimeError):
    """本 runtime 此刻处理不了。**不确认，交给重投。**"""


#: 载荷解析不成的确定失败码（权威 Feat-Func-017 第 7.2.1 节）。
_PAYLOAD_INVALID = "PAYLOAD_INVALID"

#: 同一幂等键、请求不同的确定拒绝码（权威 Feat-Func-017 第 7.2.1 节）。
_IDEMPOTENCY_KEY_CONFLICT = "IDEMPOTENCY_KEY_CONFLICT"

#: 未分类内部故障的原因码（权威 Feat-Func-017 第 7.2.2 节）。
#:
#: 桥接抛出的**非端口异常**不是关于这条消息的确定判断：协议层的确定失败都已由桥翻成 `BridgeRequestInvalid`，
#: 走到兜底分支的只剩实现缺陷与基础设施故障。权威同节 7.2.1 规则 4「未列入本表的内部异常不新造对外错误码，
#: 统一按 §7.2.2 的 `PROCESSING_FAILED` 处理」。
#:
#: **本侧投失败投影、带可重试语义，不回「交给重投」**：权威 §7.2.2「不产生投影」的前提是 `RETRY` 真会被
#: 映射成退回、由总线重投（上游确认在处理返回之后）。本侧受理回调已在桥接之前确认（`CL-212432c8c82b`：
#: 确认收敛到「已可靠接收并落入 Task 控制面」、不得等执行终态），重试结论退不回去，只回重试则调用方什么都
#: 收不到。特性定义「处理请求发生确定失败时必须发布 `*_FAILED`，并携带可编程错误语义」与「不得静默 ack 后
#: 无响应」要的正是这条回应。准入记录停在「已预留」：同一幂等键再来时照上游判
#: `RESERVED_TASK_REQUIRES_ID_AWARE_BRIDGE`（上游 `supportsReservedTaskId` 同为假）；修复扫描不捡它——
#: 那次派发没建成可投的 Task、也没有接受投影，失败投影本身已落投影记录，由中继与修复扫描保证送达。
_PROCESSING_FAILED = "PROCESSING_FAILED"

#: 失败与拒绝投影交接不上时的重试原因（权威 Feat-Func-017 第 7.2.2 节；上游 `rejected`／`failed` 同）。
_PROJECTION_HANDOFF_FAILED = "PROJECTION_HANDOFF_FAILED"
_FAILURE_KINDS = frozenset({ProjectionKind.REJECTED, ProjectionKind.FAILED})


class BusConsumeUseCase:
    """把一条总线事件走完整条链路。

    构造参数 bridge：控制面桥。只认 `validate`、`dispatch`、`query_failure_response` 三个动作——不知道背后是
        a2a-sdk 还是别的什么，那是适配层的事。
    构造参数 now：取当前时刻的函数。**注入而不是直接读时钟**——判据要构造
        「截止刚好过期」这类边界，读死时钟就构造不出来。
    构造参数 event_id_of：投影事件标识的构造函数，收 (消息标识, 投影类别)。

        **不能是无参随机生成器**：`CL-8e50b0a83c6a` 要求「重复消费同一事件时不得重复
        产生可见副作用」，而幂等键是「租户 + 事件标识」。每次随机生成时，同一条
        消息的两次消费各得一个标识，投影记录看不出它们是同一条——那条幂等整个不成立。

        默认实现由消息标识与投影类别派生：同一条消息的接受投影**总是**同一个标识，
        而接受与终态是两个标识（同一条消息本就会发多类投影）。
    """

    def __init__(
        self,
        *,
        bridge: ControlPlaneBridge,
        admission: AdmissionStore,
        projections: ProjectionStore,
        publisher: BusResponsePublisher,
        service_id: str,
        tenant_id: str = "",
        #: 受理回调：创建类预留成功、控制类预检成功后，在桥接执行之前调用；
        #: 接受投影在桥接返回后发布。
        #:
        #: 权威 `CL-212432c8c82b` 逐字「不得等待 Agent 执行终态后才确认消费」。A2A 阻塞式
        #: 发送语义本身就要等执行完才返回，而消费者先 `await consume_once` 再确认，
        #: 确认被绑在用例返回之后。有了这个回调，确认能在受理点就发出，
        #: 总线那一侧不会因迟迟不确认而重投。执行仍在同一个协程里跑完：
        #: 消费循环逐条处理，后一条消息要等前一条的 `consume_once` 返回。
        #:
        #: 不传时确认仍在用例返回后由消费者发出。沿革见台账 NAR-0463。
        on_admitted: Optional[Callable[[], Any]] = None,
        now: Optional[Callable[[], float]] = None,
        event_id_of: Optional[Callable[[str, str], str]] = None,
        relay: Optional[BusResponseRelay] = None,
    ) -> None:
        if not service_id:
            raise ValueError(
                "总线消费未配置本 runtime 的服务身份——空身份等于接受所有目标事件，"
                "会消费掉发给别人的事件，而两侧都看不出异常"
            )
        self._bridge = bridge
        self._admission = admission
        #: 发布中继（待修清单 N100）。不传即按本件的记录存储与发布端建一个；装配期传进来则与状态投影器共用。
        self.relay = relay or BusResponseRelay(store=projections, publisher=publisher)
        self._service_id = service_id
        #: 本 runtime 在总线上的租户。**空白即任何租户的事件都拒收**（上游 `BusEnvelopeValidator.validate` 的
        #: `blank(tenantId) || !tenantId.equals(envelope.tenantId())`，待修清单 N121）；装配层在装配期已判必填。
        self._tenant_id = tenant_id
        self._on_admitted = on_admitted
        self._now = now or time.time
        self._event_id_of = event_id_of or _default_event_id
        #: 状态投影器。装配期接上；**不接也能跑**——那种部署形态下没有主动投影，
        #: 调用方只能轮询查询（详设 §13 已登记）。
        self._projector: Optional[TaskStateProjecting] = None
        #: 本进程内正在处理的创建类事件（租户、幂等键）。照上游 `BusConcurrencyGuard.admission`：
        #: 同一租户加幂等键的创建类事件在进程内串行，抢不到即不确认、原因
        #: `BUS_BACKPRESSURE_ADMISSION`，交给重投（上游 `RuntimeBusEventConsumer.consumeInternal`
        #: 捕获 `BusyException` 回 retry）。没有这层串行时，续接在首次投递执行期间被重复投递，
        #: 会被重新派发、执行两次。沿革见台账 NAR-0464。
        self._admission_in_flight: "set[tuple[str, str]]" = set()

    def attach_projector(self, projector: TaskStateProjecting) -> None:
        """接上状态投影器。装配期调用一次。"""
        self._projector = projector

    async def consume_once(
        self,
        raw: Mapping[str, Any],
        *,
        on_admitted: Optional[Callable[[], Any]] = None,
    ) -> BusConsumeOutcome:
        """消费一条事件，返回确认结论。

        确认由投递侧执行：消费循环注入的受理回调在桥接之前触发；未触发时，由消费循环按本返回值确认或退回。
        本件不直接持有投递端口。
        """
        # 第一步：信封校验。失败即确定性拒绝——**确认掉**，重投改变不了它。
        try:
            envelope = parse_envelope(
                raw,
                now=self._now(),
                service_id=self._service_id,
                tenant_id=self._tenant_id,
            )
        except EnvelopeInvalid as exc:
            return await self._project_envelope_rejection(raw, exc)

        try:
            if envelope.event_type in CREATING_EVENTS:
                return await self._serialized_admission(envelope, on_admitted=on_admitted)
            return await self._consume_control(envelope, on_admitted=on_admitted)
        except _TransientUnavailable as exc:
            # 原因只取权威第 7.2.2 节的码；底层异常细节只进这行日志（同节「细节只进日志」）。
            _logger.warning(
                "总线事件暂时处理不了，不确认交给重投：消息=%s 租户=%s（%s：%s）",
                envelope.message_id, envelope.tenant_id, exc, exc.__cause__,
            )
            return BusConsumeOutcome.retry(str(exc))

    # ── 创建类 ────────────────────────────────────────────────

    async def _serialized_admission(
        self, envelope: BusEventEnvelope, *, on_admitted: Optional[Callable[[], Any]] = None
    ) -> BusConsumeOutcome:
        """同一租户加幂等键的创建类事件在进程内串行（上游 `BusConcurrencyGuard.admission`）。"""
        if not envelope.idempotency_key:
            return await self._consume_creating(envelope, on_admitted=on_admitted)
        guard = (envelope.tenant_id, envelope.idempotency_key)
        if guard in self._admission_in_flight:
            return BusConsumeOutcome.retry("BUS_BACKPRESSURE_ADMISSION")
        self._admission_in_flight.add(guard)
        try:
            return await self._consume_creating(envelope, on_admitted=on_admitted)
        finally:
            self._admission_in_flight.discard(guard)

    async def _consume_creating(
        self,
        envelope: BusEventEnvelope,
        *,
        on_admitted: Optional[Callable[[], Any]] = None,
    ) -> BusConsumeOutcome:
        family = family_of(envelope.event_type)
        payload, failure = self._parse_payload(envelope)
        if failure is not None:
            return await self._project_payload_failure(envelope, family, failure)

        # **请求不合法在预留之前判掉，不留准入记录**（沿革见台账 NAR-0465）。上游
        # `RuntimeBusEventConsumer.consumeCreation` 先经桥完整解析请求、再查找与预留准入记录，
        # 解析失败走 `failedA2ARequest`。先预留、桥接时才判出不合法，记录会停在「已预留」，
        # 同一幂等键重投被判成复用，发出一条指向从未建成的 Task 的接受投影。
        try:
            await self._bridge.validate(envelope)
        except BridgeRequestInvalid as exc:
            return await self._project_request_invalid(envelope, family, exc)

        key = AdmissionKey(
            tenant_id=envelope.tenant_id, idempotency_key=envelope.idempotency_key
        )
        digest = _digest(envelope)
        # 新建时先给准入记录一个稳定占位标识；标准入口会另分配真实 Task 标识，桥接返回后由 admit 校正。
        #
        # **续接请求以它续接的那个 Task 标识预留**（上游 `consumeCreation`：`reservedTaskId =
        # requestedTaskId == null ? stableTaskId(envelope) : requestedTaskId`；权威 Feat-Func-017「携带已有
        # taskId……admission 使用该 taskId 建立或核对幂等记录，不分配新 Task」）。重投时据此判断能否重新派发。
        continued = _continued_task_id(payload)
        task_id = continued or _new_task_id(envelope)
        try:
            outcome, record = await self._admission.reserve(
                key,
                task_id=task_id,
                family=family,
                correlation_id=envelope.correlation_id,
                trace_id=envelope.trace_id,
                request_digest=digest,
                request_id=request_id_of(payload),
                source_service_id=envelope.source_service_id,
                target_service_id=envelope.target_service_id,
                route_handle=envelope.route_handle,
            )
        except Exception as exc:  # noqa: BLE001  见 `_TransientUnavailable` 的说明
            _logger.warning("准入存储不可用：消息=%s（%s）", envelope.message_id, exc)
            raise _TransientUnavailable(_PROCESSING_FAILED) from exc

        if outcome is AdmissionOutcome.CONFLICT:
            # 同一幂等键、载荷不同 —— 确定性拒绝。**不建 Task。**
            await self._publish(
                envelope, family, ProjectionKind.REJECTED,
                error_code=_IDEMPOTENCY_KEY_CONFLICT,
            )
            # 确认原因与投影错误码同串（权威 Feat-Func-017 第 7.2 节；上游 `rejected` 两处用同一个 reason）。
            return BusConsumeOutcome.acknowledged(_IDEMPOTENCY_KEY_CONFLICT)

        idempotency_result = "CREATED"
        if outcome is AdmissionOutcome.REUSED:
            if record.state is not AdmissionState.ADMITTED:
                # **记录还没受理就不许判复用**：它停在「已预留」只有两种来路——上一次投递在预留之后
                # 确定失败（续接的 Task 不存在、标准入口崩溃等），或上一次还没走完。两种情形下
                # `record.task_id` 都不指向一个已建成的 Task，发 `REUSED` 等于告诉调用方一个查不到的标识。
                #
                # 照上游 `RuntimeBusEventConsumer.consumeCreation` 的非受理分支：续接请求的目标标识就是
                # 记录里那个时重新派发（续接不存在的 Task 于是再失败一次）；否则不确认、交给重投
                # （`RESERVED_TASK_REQUIRES_ID_AWARE_BRIDGE`，权威 Feat-Func-017 第 7.2.2 节瞬时重试原因）——
                # 本侧标准入口不接受调用方指定新 Task 的标识，重派会另建一个 Task。
                if not continued or continued != record.task_id:
                    return BusConsumeOutcome.retry("RESERVED_TASK_REQUIRES_ID_AWARE_BRIDGE")
                idempotency_result = "REUSED"
            else:
                # 重复投递：**复用同一任务标识、补发等价接受投影**（`CL-8e50b0a83c6a`）。
                # 族按本条事件的类型取（上游 `projectAccepted`，待修清单 N107）。
                await self._publish(
                    envelope, family, ProjectionKind.ACCEPTED,
                    task_id=record.task_id, idempotency_result="REUSED",
                )
                # **再按当前状态补投一次**（上游 `consumeCreation` 的已受理分支：`projectAccepted` 之后
                # `projectCurrent`）。首投的状态投影可能没发出去——别的实例受理、投影器那时漏投——重投是
                # 调用方补齐终态的机会；已发过的由投影记录按事件标识挡下，不重复可见（待修清单 N75）。
                if self._projector is not None:
                    await self._projector.project_current(envelope.tenant_id, record.task_id)
                return BusConsumeOutcome.acknowledged()  # 上游 consumed()，原因为空

        # **在桥接之前记租户**：桥接内部同步跑完整个执行，Task 的终态落盘发生在
        # `dispatch` 返回之前——那时投影器若还不知道这个 Task 属于哪个租户，
        # 就会跳过它（`CL-080a2ff2b87f` 要求缺租户不投影），终态投影一条不发。
        #
        # 用预留的标识记一次，桥接返回后若标识被校正再记一次——两次都记不冗余：
        # 第一次覆盖执行期，第二次覆盖执行之后。沿革见台账 NAR-0466。
        if self._projector is not None:
            self._projector.remember_tenant(record.task_id, envelope.tenant_id)

        # **受理即确认，在桥接之前**（`CL-212432c8c82b`）：权威逐字「确认语义必须
        # 收敛到 runtime **已可靠接收事件并落入 Task 控制面**；不得等待 Agent
        # 执行终态后才确认消费」。到这一行为止，事件已通过校验、幂等键已预留、
        # Task 标识已定、租户已记——控制面该知道的都知道了。
        #
        # **放在 `dispatch` 之后等于没放**：非流式 `on_message_send` 是阻塞语义，
        # 桥接内部同步跑完整个执行才返回，确认会推迟到执行终态。
        #
        # **提前确认之后，桥接的未分类故障退不回去**：下面的兜底分支投 `PROCESSING_FAILED`
        # 失败投影（见该常量）。沿革见台账 NAR-0467。
        await _fire_admitted(on_admitted or self._on_admitted)

        try:
            bridge_outcome = await self._bridge.dispatch(envelope, task_id=record.task_id)
        except BridgeRequestInvalid as exc:
            # 请求合法性预检已判过；走到这里是标准入口给出的协议层确定失败（续接的 Task 不存在、
            # 操作不支持等，上游 `handle` 的 `catch (A2AError)`），照上游 `failedA2ARequest` 投桥算好的码。
            # 准入记录停在「已预留」，重投由上面的非受理分支处理，不会判成复用。
            return await self._project_request_invalid(envelope, family, exc)
        except Exception as exc:  # noqa: BLE001  见 `_PROCESSING_FAILED` 的说明
            return await self._project_processing_failure(envelope, family, record.task_id, exc)

        try:
            # **把标准入口给的标识写回记录**：预留时用的是确定性派生值，
            # 而标准入口可能给出另一个（它是 Task 的所有者）。不写回时，
            # 重投复用的是预留值，两次投影里的任务标识不同——
            # 而调用方正是据它关联同一次调用。
            await self._admission.admit(key, task_id=bridge_outcome.task_id)
        except Exception as exc:  # noqa: BLE001
            _logger.warning("准入状态写入失败：消息=%s（%s）", envelope.message_id, exc)
            raise _TransientUnavailable(_PROCESSING_FAILED) from exc

        # 标识被标准入口校正时补记一次，并**补投一次当前状态**——
        # 执行期的落盘用的是预留标识、准入记录里也还是它，投影器那时查得到；
        # 但校正之后的标识是另一个，那之后的落盘要能对上。上游同法
        # （`TaskStoreProjectionPostProcessor.projectCurrent`）。
        await self._publish(
            envelope, family, ProjectionKind.ACCEPTED,
            task_id=bridge_outcome.task_id, idempotency_result=idempotency_result,
        )

        # **标准入口交回了结果就随响应事件带回去**（`CL-c084b6545bc2`）。上游同条件同位置：
        # `RuntimeBusEventConsumer.admitAndProject` 在接受投影之后判 `result.response() != null`
        # 再补一条 `projectResponse`，不判是否落定（待修清单 N109）；流式发消息没有这一项。
        #
        # **只在本次真的跑过调用的路径上发**：重投走的是复用分支，
        # 那条路径根本没再跑一次调用，手上没有任何响应可发。
        if bridge_outcome.payload:
            try:
                await self._publish(
                    envelope, family, ProjectionKind.RESPONSE,
                    task_id=bridge_outcome.task_id, payload=bridge_outcome.payload,
                )
            except ValueError:
                # **构造不出响应投影不牵连整条事件**：Task 已经建好、接受投影已经发出，
                # 退回会让这条事件被重投，而重投只会再走一次复用分支——
                # 响应投影仍然发不出去，代价是白跑一轮。
                #
                # 触发这一支的是领域层的投影守卫（例如载荷里混进了流内容键，
                # `CL-81c3af3d3494`）。**必须留下可观察事实**：不记则对外表现是
                # 「一切正常，只是调用方永远收不到结果」，而排查时线索为零。
                _logger.warning(
                    "响应投影构造失败，已跳过：任务=%s 载荷键=%s",
                    bridge_outcome.task_id, sorted(bridge_outcome.payload),
                    exc_info=True,
                )

        # **流可订阅时发流准备投影**（`CL-b3f7b4e953ec` 是 MUST）。
        #
        # 调用方据它知道「现在可以去订阅那条流了」——不发的话它只能轮询，
        # 或者干脆错过整段流式输出。
        #
        # 判据是桥接带回的流引用：有引用即意味着那条流已经可订阅。
        # 上游同法（`RuntimeBusEventConsumer.java` 的 `admitAndProject`）：
        # `if (result.streamReady()) { projectStreamReady(envelope, taskId); }`。
        # 创建类路径与订阅类事件（`_PROJECTION_BY_EVENT`）都要发。沿革见台账 NAR-0468。
        if bridge_outcome.stream_ref:
            await self._publish(
                envelope, family, ProjectionKind.STREAM_READY,
                task_id=bridge_outcome.task_id or task_id,
                stream_ref=bridge_outcome.stream_ref,
            )
        # **终态投影排在最后**（详设 §4.4：终态一定是该 correlation 下的最后一条）。
        #
        # 排在接受之前时，订阅方先看到「这个 Task 结束了」、再看到
        # 「这个 Task 被接受了」——按事件顺序建模的订阅方会把后到的接受
        # 当成一次**新的调用**。
        #
        # 上游同序（`RuntimeBusEventConsumer.java` 的 `admitAndProject`）：
        # projectAccepted → projectResponse → projectStreamReady → projectCurrent。
        #
        # 已知限制：同 correlation 续接末轮若在 dispatch 内先落终态，后续接受与响应被次序规则拒绝。
        # 按用户裁定严格对齐 Java，保留该问题；不得在 advance_sequence 特判放行。
        # 沿革见台账 NAR-0469。
        if self._projector is not None and bridge_outcome.task_id:
            self._projector.remember_tenant(bridge_outcome.task_id, envelope.tenant_id)
            await self._projector.project_current(
                envelope.tenant_id, bridge_outcome.task_id
            )

        return BusConsumeOutcome.acknowledged()

    # ── 查询 / 订阅 ────────────────────────────────────

    async def _consume_control(
        self,
        envelope: BusEventEnvelope,
        *,
        on_admitted: Optional[Callable[[], Any]] = None,
    ) -> BusConsumeOutcome:
        """两类不建 Task 的事件（查询、订阅）（`CL-c58099f7bf0a`／`:156`／`:157`）。

        **族按本条事件的类型取**（上游 `RuntimeBusEventConsumer` 的 `projectResponse`、
        `projectStreamReady`、`failed` 都按 `eventType().startsWith("A2A")` 选族）：回应发给
        发来这条事件的那一族，不按准入记录恢复——客户端事件带着服务间调用的幂等键来时，
        按记录恢复会投到服务间族。沿革见台账 NAR-0470。
        """
        payload, failure = self._parse_payload(envelope)
        family = family_of(envelope.event_type)
        if failure is not None:
            return await self._project_payload_failure(envelope, family, failure)
        # **先判请求合法，再取任务标识**：上游 `RequestHandlerBusA2aBridge.handle` 先 `decode`
        # 整条请求（含任务标识必填），失败走 `failedA2ARequest`。反过来先取标识时，`params`
        # 不是对象而顶层又没带标识，会先落一个不在权威错误表里的码，也不带错误响应。
        # 沿革见台账 NAR-0471。
        try:
            await self._bridge.validate(envelope)
        except BridgeRequestInvalid as exc:
            return await self._project_request_invalid(envelope, family, exc)
        # **任务标识在载荷里，不在信封**：权威的入站矩阵逐字写「必要 payload：
        # `taskId` + query params」。信封承载的是路由与幂等这类外层事实，
        # 业务参数一律走载荷（`CL-d99eb92a6b6e`：A2A JSON-RPC 只能作为载荷）。
        task_id = _task_id_from(payload)
        if not task_id:
            # **不隐式建 Task**（`CL-0079122b13f1`）：找不到目标就是确定失败。
            # 真桥的预检已按上游投「任务标识必填」（空值与空白，两侧同一判法），走到这里只可能是
            # 不判合法性的桥实现。码照上游 `RuntimeBusEventConsumer.consumeControl`：桥给不出任务标识即
            # `failed(envelope, null, "TASK_NOT_FOUND", false)`（权威 Feat-Func-017 第 7.2.1 节列出此码）。
            await self._publish(envelope, family, ProjectionKind.FAILED,
                                error_code="TASK_NOT_FOUND",
                                payload=self._query_failure_payload(envelope, "TASK_NOT_FOUND"))
            return BusConsumeOutcome.acknowledged("TASK_NOT_FOUND")

        # **受理即确认，在桥接之前**（`CL-212432c8c82b`，理由同创建类）。控制类不建 Task、不预留准入记录、
        # 不记租户：到这一行为止，事件已通过校验、请求已判合法、目标任务标识已取到，这就是它落入控制面的全部。
        #
        # **提前确认之后，桥接的未分类故障退不回去**：下面的兜底分支投 `PROCESSING_FAILED` 失败投影（见该常量）。
        await _fire_admitted(on_admitted or self._on_admitted)

        try:
            bridge_outcome = await self._bridge.dispatch(envelope, task_id=task_id)
        except BridgeRequestInvalid as exc:
            # **控制类与创建类同处置**：上游 `consumeInternal` 对桥抛出的请求失败统一走
            # `failedA2ARequest`，不分事件类别；桥算好的错误码与错误响应随投影带出。
            # 沿革见台账 NAR-0472。
            return await self._project_request_invalid(envelope, family, exc)
        except Exception as exc:  # noqa: BLE001  见 `_PROCESSING_FAILED` 的说明
            return await self._project_processing_failure(envelope, family, task_id, exc)

        kind = _PROJECTION_BY_EVENT[envelope.event_type]

        # **带上桥接返回的载荷**（`CL-c94928db9151`：查询响应必须返回
        # A2A 兼容的 Task 快照或错误投影）。不带时订阅方收到一条
        # 「查到了」而里面什么都没有，只能再发一次 A2A 查询。
        resolved = bridge_outcome.task_id or task_id
        await self._publish(
            envelope, family, kind,
            task_id=resolved,
            stream_ref=bridge_outcome.stream_ref,
            payload=bridge_outcome.payload,
        )
        # **答完之后按 Task 当前状态补投一次**（上游 `RuntimeBusEventConsumer.consumeControl` 末尾
        # `projectCurrent(tenantId, result.taskId())`）：Task 可能由别的实例受理、那边的状态投影本实例没发过；
        # 已发过的由投影记录按事件标识挡下（待修清单 N84）。
        if self._projector is not None:
            await self._projector.project_current(envelope.tenant_id, resolved)
        return BusConsumeOutcome.acknowledged()

    async def _project_payload_failure(
        self, envelope: BusEventEnvelope, family: EventFamily, failure: str
    ) -> BusConsumeOutcome:
        """载荷取不出或解析不成：确定失败，确认。

        **解析不成时先问桥要协议错误**：上游 `RequestHandlerBusA2aBridge.decode` 对不成 JSON
        的载荷抛 `JSONParseError`（-32700），对顶层不是对象的抛 `InvalidRequestError`（-32600），
        请求标识都取不到，经 `failedA2ARequest` 投 `PAYLOAD_INVALID` 并带错误响应（权威
        Feat-Func-017 第 7.2.1 节：「A2A payload 无法解析」即 `PAYLOAD_INVALID`）。错误响应的
        形态是协议知识，由桥给；不判合法性的桥给不出时照投 `PAYLOAD_INVALID`、不带响应。
        沿革见台账 NAR-0473。
        """
        if failure == _PAYLOAD_INVALID:
            try:
                await self._bridge.validate(envelope)
            except BridgeRequestInvalid as exc:
                return await self._project_request_invalid(envelope, family, exc)
        await self._publish(
            envelope, family, ProjectionKind.FAILED,
            error_code=failure, payload=self._query_failure_payload(envelope, failure),
        )
        return BusConsumeOutcome.acknowledged(failure)

    async def _project_request_invalid(
        self, envelope: BusEventEnvelope, family: EventFamily, exc: BridgeRequestInvalid
    ) -> BusConsumeOutcome:
        """请求本身不合法：照上游投桥算好的错误码并带出错误响应体，确认。

        上游 `RuntimeBusEventConsumer.failedA2ARequest`：Task 不存在投 `TASK_NOT_FOUND`、操作不支持投
        `UNSUPPORTED_OPERATION`，其余有请求标识投 `A2A_ERROR_<码>`，没有投 `PAYLOAD_INVALID`；取得到
        请求标识时经 `failedWithResponse` 把完整错误响应放进载荷，且不带任务标识（传 null）——
        带上会让调用方去查一个不存在的 Task。权威 Feat-Func-017 第 7.2.1 节错误表列的正是这些码，
        同节规则 4 不许新造对外错误码。选码与载荷由桥算好，本件原样投出。

        **确认结论的原因与投影错误码是同一个串**：权威同节 7.2 逐字「如果生成了确定性错误投影，
        同一原因字符串也会出现在 `BusConsumptionDecision.reason`，二者不是独立命名空间」。
        """
        _logger.error("总线请求不合法：消息=%s（%s）", envelope.message_id, exc)
        await self._publish(
            envelope, family, ProjectionKind.FAILED,
            error_code=exc.error_code,
            payload=exc.failure_payload,
        )
        return BusConsumeOutcome.acknowledged(exc.error_code)

    async def _project_processing_failure(
        self, envelope: BusEventEnvelope, family: EventFamily, task_id: str, exc: Exception
    ) -> BusConsumeOutcome:
        """桥接抛出非端口异常：细节只进日志，投 `PROCESSING_FAILED` 失败投影（可重试）并确认（见该常量）。"""
        _logger.error(
            "控制面桥接出现未分类故障：消息=%s 任务=%s（%s）", envelope.message_id, task_id, exc,
        )
        await self._publish(
            envelope, family, ProjectionKind.FAILED, error_code=_PROCESSING_FAILED, retryable=True,
            payload=self._query_failure_payload(envelope, _PROCESSING_FAILED),
        )
        return BusConsumeOutcome.acknowledged(_PROCESSING_FAILED)

    # ── 投影发布 ──────────────────────────────────────────────

    async def _project_envelope_rejection(
        self, raw: Mapping[str, Any], exc: EnvelopeInvalid
    ) -> BusConsumeOutcome:
        """信封非法 → `*_REJECTED`（截止已过为 `*_FAILED`），**并确认**。

        族只能从原始事件类型猜——此刻信封还没解析成功，没有准入记录可查。
        猜不出来时按客户端族发：它是两族里更常见的那个，且拒绝投影不带任务标识，
        错族的后果限于「调用方在另一个族的订阅上收不到这条拒绝」。
        """
        # **租户越界这一类只确认、不发投影**（`CL-080a2ff2b87f`／`:164`）。
        #
        # 拒绝投影本身带着事件里那个租户标识发出去，而那正是一次跨租户写——
        # 「拒绝跨租户」的同时用违规的方式宣告拒绝违规。上游同法且逐字如此：
        # 其 `invalidEnvelope` 对 `TENANT_SCOPE_VIOLATION` 直接返回 rejected 决定，
        # 不走发投影那条路。
        #
        # **其余信封非法照常发**：它们的租户是本 runtime 自己的，发投影不越界，
        # 而调用方需要那条反馈才知道自己的报文错在哪。
        #
        # 这条是部署级 E2E 抓出来的：进程内只看「有没有拒绝」，
        # 拒绝以什么形态发生要到真进程里读投影序列才看得见。
        if exc.tenant_scope_violation:
            _logger.warning(
                "总线事件租户越界，确认并静默丢弃（不向该租户发投影）：%s", exc
            )
            # 原因照上游 `invalidEnvelope` 的 `BusConsumptionDecision.rejected(reason)`：校验器给的码原样作原因。
            return BusConsumeOutcome.acknowledged(exc.reason)

        # **回应所需的关联字段不全就不回应**（上游 `invalidEnvelope` 的 `trustedForResponse`：
        # 租户、来源、目标、correlation、消息标识、事件类型任一缺失或 `isBlank()` 即只确认、
        # 不构造投影；权威 Feat-Func-017 第 7.2.1 节规则 3）。缺字段的投影调用方关联不上，
        # 空租户的投影也落不到任何订阅方。沿革见台账 NAR-0474。
        if not _trusted_for_response(raw):
            _logger.warning("总线事件信封缺回应所需的关联字段，确认、不发投影：%s", exc)
            return BusConsumeOutcome.acknowledged(exc.reason)

        family = family_of_name(envelope_text(raw.get("eventType") or ""))
        _logger.warning("总线事件信封非法，拒绝并确认：%s", exc)
        # **截止已过投失败投影**：上游 `invalidEnvelope` 对 `DEADLINE_EXCEEDED` 走 `failed(...)`、
        # 其余走 `rejected(...)`；权威 Feat-Func-017 第 7.2.1 节错误表该码的投影列写 `*_FAILED`，
        # 同节规则 1「在代码中被特殊映射为 `*_FAILED`」。沿革见台账 NAR-0475。
        kind = ProjectionKind.FAILED if exc.reason == DEADLINE_EXCEEDED else ProjectionKind.REJECTED
        projection = BusProjection(
            kind=kind,
            family=family,
            tenant_id=envelope_text(raw.get("tenantId") or ""),
            event_id=self._event_id_of(envelope_text(raw.get("messageId") or ""), kind.value),
            causation_message_id=envelope_text(raw.get("messageId") or ""),
            correlation_id=envelope_text(raw.get("correlationId") or ""),
            trace_id=envelope_text(raw.get("traceId") or ""),
            occurred_at=self._now(),
            source_service_id=envelope_text(raw.get("targetServiceId") or ""),
            target_service_id=envelope_text(raw.get("sourceServiceId") or ""),
            route_handle=envelope_text(raw.get("routeHandle") or ""),
            idempotency_key=envelope_text(raw.get("idempotencyKey") or ""),
            # **投校验器给的原因码**（上游 `invalidEnvelope` → `rejected(envelope, reason)`，
            # 权威 Feat-Func-017 第 7.2.1 节错误表），不另造错误表外的统一码。
            # 沿革见台账 NAR-0476。
            error_code=exc.reason,
            inline_payload=self._raw_query_failure_payload(raw, exc.reason),
        )
        try:
            await self._emit(projection)
        except _TransientUnavailable as inner:
            return BusConsumeOutcome.retry(str(inner))
        # 确认原因与投影错误码同串（权威 Feat-Func-017 第 7.2 节逐字「同一原因字符串也会出现在
        # `BusConsumptionDecision.reason`，二者不是独立命名空间」）；信封哪里不合法的细节只进上面那行日志。
        return BusConsumeOutcome.acknowledged(exc.reason)

    def _query_failure_payload(self, envelope: BusEventEnvelope, reason: str) -> Optional[Mapping[str, Any]]:
        """查询事件确定失败时带回的错误响应（上游 `RuntimeBusEventConsumer.queryFailureData`）。

        上游经 `rejected`／`failed` 两个出口把它加进失败数据：事件是查询类、带了内联载荷、
        取得到请求标识，才有 -32603 错误响应，调用方据请求标识关联；其余不带。
        沿革见台账 NAR-0477。
        """
        if envelope.event_type not in _QUERY_EVENTS:
            return None
        return self._bridge.query_failure_response(envelope.inline_payload, reason)

    def _raw_query_failure_payload(self, raw: Mapping[str, Any], reason: str) -> Optional[Mapping[str, Any]]:
        """同上，用于信封未解析成功的出口：事件类型与内联载荷取原始事件里的。"""
        inline = raw.get("inlinePayload")
        if inline is None or not envelope_text(raw.get("eventType") or "").endswith(_QUERY_EVENT_SUFFIX):
            return None
        return self._bridge.query_failure_response(envelope_text(inline), reason)

    async def _publish(
        self,
        envelope: BusEventEnvelope,
        family: EventFamily,
        kind: ProjectionKind,
        *,
        task_id: str = "",
        stream_ref: str = "",
        error_code: str = "",
        idempotency_result: str = "",
        payload: Optional[Mapping[str, Any]] = None,
        retryable: bool = False,
    ) -> None:
        # **两个来源二选一，不合并**：幂等结果是本层产生的元事实，
        # 响应载荷是标准入口的产出，混在一个映射里会让调用方分不清哪半是谁的。
        if payload is None and idempotency_result:
            payload = {"idempotencyResult": idempotency_result}
        await self._emit(
            BusProjection(
                kind=kind,
                family=family,
                tenant_id=envelope.tenant_id,
                event_id=self._event_id_of(envelope.message_id, kind.value),
                causation_message_id=envelope.message_id,
                correlation_id=envelope.correlation_id,
                trace_id=envelope.trace_id,
                occurred_at=self._now(),
                task_id=task_id,
                stream_ref=stream_ref,
                error_code=error_code,
                retryable=retryable,
                inline_payload=payload,
                # 响应投影记下它答的是哪类事件（上游 `projectResponse` 的 `operation`）：查询答复不受投影次序约束。
                operation=envelope.event_type.value if kind is ProjectionKind.RESPONSE else "",
                # 回应发回请求来源（上游 `projection(...)`：来源取信封目标、目标取信封来源；待修清单 N110）
                source_service_id=envelope.target_service_id,
                target_service_id=envelope.source_service_id,
                route_handle=envelope.route_handle,
                idempotency_key=envelope.idempotency_key,
            )
        )

    async def _emit(self, projection: BusProjection) -> None:
        """经发布中继发出（落记录 → 发布 → 成功才标记已发布，失败按退避重试；待修清单 N100）。

        **发布失败不再让消费不确认**：上游 `BusResponseRelay.submit` 首次发布失败照样返回、消费确认，
        重发归中继与修复扫描。记录存储报错归「暂时不可用」、交给重投；Redis 可能已落记录而仅次序写回失败。
        """
        # **重试原因只用权威第 7.2.2 节的码**：上游失败与拒绝投影（`rejected`／`failed`／
        # `failedWithResponse`）交接失败回 `PROJECTION_HANDOFF_FAILED`，其余投影的异常落到
        # `consumeInternal` 的 `retry("PROCESSING_FAILED")`。细节只进日志。沿革见台账 NAR-0478。
        reason = _PROJECTION_HANDOFF_FAILED if projection.kind in _FAILURE_KINDS else _PROCESSING_FAILED
        try:
            await self.relay.project(projection)
        except ProjectionOrderViolation as exc:
            # **次序违规交给重投**（待修清单 N102）：上游 `enforceOrder` 抛 `IllegalStateException`。
            _logger.warning("投影次序违规，不确认交给重投：事件=%s（%s）", projection.event_id, exc)
            raise _TransientUnavailable(reason) from exc
        except Exception as exc:  # noqa: BLE001
            _logger.warning("投影记录不可用，不确认交给重投：事件=%s（%s）", projection.event_id, exc)
            raise _TransientUnavailable(reason) from exc

    # ── 载荷 ──────────────────────────────────────────────────

    @staticmethod
    def _parse_payload(envelope: BusEventEnvelope) -> tuple[Mapping[str, Any], Optional[str]]:
        """解析载荷。返回 (载荷, 失败码)；失败码非空即确定失败。

        **仅有引用时确定失败，不是信封非法**：引用协议尚未定义，把引用串当
        A2A JSON 解析会产出无法诊断的错误。两者的投影族不同（详设 §2.2）。
        """
        if not envelope.has_usable_payload:
            return {}, "PAYLOAD_EMPTY"
        try:
            # 只读首个 JSON 值、其后内容不看，与桥同（上游 Jackson `readTree` 缺省不查尾随内容，见桥的 `_strict_json`）。
            text = envelope.inline_payload
            payload, _ = json.JSONDecoder().raw_decode(text, len(text) - len(text.lstrip(" \t\r\n")))
        except (ValueError, TypeError, RecursionError):
            # 极深的嵌套在这里抛 `RecursionError`：它同样是「载荷解析不成」，交桥给出解析错误；
            # 让它逸出本方法会使消息不确认、被反复重投。沿革见台账 NAR-0479。
            return {}, _PAYLOAD_INVALID
        if not isinstance(payload, dict):
            return {}, _PAYLOAD_INVALID
        # **方法名不在这里判**：认不认得这个方法名是请求合法性的一部分，由桥的预检按上游
        # `BusA2AJsonRpcSupport.parseRequest` 判，投 -32601 并带错误响应（小写点分形式同样
        # 落在那里）。在这里先拦只能投一个不在权威 Feat-Func-017 第 7.2.1 节错误表里的码，
        # 且不带响应。沿革见台账 NAR-0480。
        return payload, None


#: 回应投影必需的信封字段（上游 `RuntimeBusEventConsumer.trustedForResponse`）。
_RESPONSE_FIELDS = ("tenantId", "sourceServiceId", "targetServiceId", "correlationId", "messageId", "eventType")


def _trusted_for_response(raw: Mapping[str, Any]) -> bool:
    """回应所需的字段是否都带了且不是空白（空白照 Java `isBlank`）。

    信封不是映射（`ENVELOPE_NULL`）时为假：上游 `envelope != null` 是这一判定的第一项，
    权威 Feat-Func-017 第 2.6.1 节错误表该码「无投影，直接 `ACK_REJECTED`」。
    """
    return isinstance(raw, Mapping) and all(
        not is_java_blank(envelope_text(raw.get(name))) for name in _RESPONSE_FIELDS
    )


def _digest(envelope: BusEventEnvelope) -> str:
    """请求摘要，逐字照上游 `RuntimeBusEventConsumer.digestRequest`。

    SHA-256（事件类型、租户、幂等键、载荷原始字节的十六进制，各段后接一个零字节）。

    **孤立代理字符按 `?` 编码**（Java `getBytes(UTF_8)` 同）：严格编码会抛
    `UnicodeEncodeError`、越过消费出口反复重投。

    **按原始字节，含事件类型**：同一幂等键下载荷字节不同（哪怕只是键序或空白）、或换了
    事件类型（客户端与服务间两族同键），都判冲突，不判复用。沿革见台账 NAR-0481。
    """
    digest = hashlib.sha256()
    for part in (
        envelope.event_type.value,
        envelope.tenant_id,
        envelope.idempotency_key,
        envelope.inline_payload.encode("utf-8", errors="replace").hex(),
    ):
        digest.update(part.encode("utf-8", errors="replace"))
        digest.update(b"\x00")
    return digest.hexdigest()


def _new_task_id(envelope: BusEventEnvelope) -> str:
    """由租户与幂等键推出准入记录的稳定占位标识。

    标准 A2A 入口不支持指定新 Task 标识；真实标识由它生成，再写回准入记录。
    此值不保证准入记录丢失后复用原 Task；跨重启创建幂等依赖持久化准入记录。
    """
    seed = f"{envelope.tenant_id}:{envelope.idempotency_key}"
    return "bus-" + hashlib.sha256(seed.encode("utf-8", errors="replace")).hexdigest()[:24]


def _task_id_from(payload: Mapping[str, Any]) -> str:
    """从载荷里取任务标识：只认 `params.id`（A2A `GetTask` 与 `SubscribeToTask` 的标准形态）。

    上游 `RequestHandlerBusA2aBridge` 只读 `params.id`。**载荷顶层 `taskId` 不看**：两者不同时，
    认顶层会查到另一个 Task。**`params.taskId` 不认**：上游 `validateKnownFields` 把它判为
    未知键，桥的预检据此拒收。

    **不认信封里的**：信封承载路由与幂等这类外层事实，业务参数走载荷
    （`CL-d99eb92a6b6e`）。两处都认会让同一条事件有两个可能的目标。沿革见台账 NAR-0482。
    """
    params = payload.get("params")
    if isinstance(params, Mapping):
        return _id_text(params.get("id"))
    return ""


def _id_text(value: object) -> str:
    """任务标识的文本：缺省与空白为空串，其余照上游转字符串。

    **不按真假值判**：`0`、`False`、`0.0` 是桥的预检放行的标识（上游
    `validateRequiredParams` 只拒空值与 `isBlank`）；按真假值取会把它们取成空串，
    投出不在权威错误表里的 `TASK_ID_REQUIRED`。

    **数值照上游转文本**：上游以 Jackson 读载荷、写回文本再交 Gson 解成字符串，布尔写小写，
    整数原样，小数按 Java 17 的 `Double.toString`（`1e7` 为 `1.0E7`、`0.0001` 为 `1.0E-4`、
    溢出为 `Infinity`）。Python `str` 写 `10000000.0`、`0.0001`、`inf`，同一报文两侧会查
    两个标识。沿革见台账 NAR-0483。
    """
    if value is None:
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        return _java_double_text(value)
    text = value if isinstance(value, str) else str(value)
    return "" if is_java_blank(text) else text


def _java_double_text(value: float) -> str:
    """使用上游工程支持的 Java 17 表示，不能替换为 19 起的最短表示。"""
    return java_double(value)


def _continued_task_id(payload: Mapping[str, Any]) -> str:
    """创建类请求续接的 Task 标识（`params.message.taskId`）；新建请求返回空串。

    上游 `RequestHandlerBusA2aBridge.requestedTaskId` 取的正是它（`params.message().taskId()`，空白视为没带）。
    """
    params = payload.get("params")
    message = params.get("message") if isinstance(params, Mapping) else None
    value = message.get("taskId") if isinstance(message, Mapping) else None
    return value if isinstance(value, str) and not is_java_blank(value) else ""


def _default_event_id(message_id: str, kind: str) -> str:
    """由消息标识与投影类别派生投影事件标识。

    **确定性的**：同一条消息的同一类投影总是同一个标识，这是发布幂等
    （`CL-8e50b0a83c6a`）的前提。随机值会让那条幂等整个不成立。

    **带类别**：同一条消息本就会发多类投影（接受 → 响应 → 终态），
    不带类别会让第二类被第一类的记录挡下。
    """
    seed = f"{message_id}:{kind}"
    return "evt-" + hashlib.sha256(seed.encode("utf-8", errors="replace")).hexdigest()[:24]


async def _fire_admitted(callback: Optional[Callable[[], Any]]) -> None:
    """调受理回调，**同步与异步两种都认**。

    **回调失败不牵连消费**：确认发不出去时总线会重投，而重投会撞上幂等表——
    那是可恢复的；反过来让整条事件因为确认失败而被拒绝，则要重跑整个执行。
    故这里只记录，不抛。
    """
    if callback is None:
        return
    try:
        result = callback()
        if inspect.isawaitable(result):
            await result
    except Exception:  # noqa: BLE001  见函数文档：确认失败不牵连消费
        _logger.warning("受理确认回调失败，消费继续（总线会重投并撞上幂等表）", exc_info=True)
