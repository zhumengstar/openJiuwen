# coding: utf-8

"""消费循环：取事件 → 交用例 → 按结论确认或重投。

## 它不做决策

决策全在 `agent_runtime/application/bus_consume.py` 的用例里。本件只做两件事：
按背压闸取事件，以及**按用例的结论调对投递端口的哪个方法**。

那第二件事看着琐碎，但它有独立的失守形态：确认与重投调反时，用例层的判据一条都不会
红——那一层只看返回值，看不见谁被调用。故本件有自己的判据
（`agent_runtime/tests/test_bus_adapters.py` 的 `TestConsumerLoop`）。

## 不确认要显式 reject，不是什么都不做

什么都不做时 broker 要等投递超时才重投，而超时窗口通常远长于存储抖动的持续时间——
一次几百毫秒的抖动会让那条消息卡上几十秒。显式 `reject(requeue=True)` 让它立刻回队。

## 一条毒消息不停掉整个消费

用例抛出未预期的异常时，本件记一行、把那条消息交回重投、**继续下一条**。
不这样做的话，一条能触发用例内部缺陷的消息会让整个 runtime 的总线消费停摆。
"""
from __future__ import annotations

import asyncio
import logging
from typing import Any, Awaitable, Callable, Mapping, Optional, Tuple

from agent_runtime.adapters.log_call_identity import (
    bind_agent_identity,
    bind_call_identity,
    reset_call_identity,
)
from agent_runtime.domain.bus.envelope import envelope_text

_logger = logging.getLogger(__name__)


def _field_text(fields: Mapping[str, Any], key: str) -> str:
    """轨迹入口、确认与日志关联用的信封字段原值，缺失为空串；转文本走 `envelope_text`（这几处在确认保护圈之外，
    `str` 抛出会越过确认、中断本轮消费；确认键要是原文，取空串定位不到原投递）。"""
    return envelope_text(fields.get(key) or "")


class BusEventConsumer:
    """总线事件的消费循环。

    构造参数 delivery：投递端口（`agent_runtime/ports/bus.py` 的 `BusDeliveryPort`）。
    构造参数 use_case：消费用例，只用它的 `consume_once`。
    构造参数 max_in_flight：**背压闸**。它传给投递端口的 `poll`，让 broker 的投递窗口
        自然收敛，而不是在进程内堆积——进程内排队会让「已收下」这个事实变成谎话：
        消息确认了但还没进控制面，此时进程挂掉那些消息就丢了。
    """

    def __init__(
        self,
        *,
        delivery: Any,
        use_case: Any,
        max_in_flight: int = 32,
        idle_s: float = 0.05,
        #: 批二（X7）：轨迹 tracer。给了则每条事件产 `bus.request` SERVER 根 span
        #: （信封 traceId 合成 remote parent 续根），并把归一后的标识写入载体；
        #: 不给则只写载体（批二执行树/审计仍能取到信封标识），不产 span。
        tracer: Any = None,
    ) -> None:
        if max_in_flight <= 0:
            raise ValueError(f"在处理事件数上限须为正数，实为 {max_in_flight}")
        self._delivery = delivery
        self._use_case = use_case
        self._max_in_flight = max_in_flight
        self._tracer = tracer
        #: 空轮的等待时长。短是因为它只是「没事件时别空转」，不是轮询间隔——
        #: 有事件时根本走不到这里。
        self._idle_s = idle_s
        self._stopped = asyncio.Event()

    async def run(self) -> None:
        """持续消费，直到 `stop()` 被调用。

        **每一轮都重新 `poll`**：投递端口据此知道本 runtime 还在消费。
        """
        while not self._stopped.is_set():
            handled = await self.run_once()
            if handled == 0:
                # **空轮必须让出**：投递端口没事件时立刻重来会把事件循环占满，
                # 同一循环里的其他协程（含关停信号）永远得不到调度——
                # 「启动后立刻停」会挂死，`task.cancel()` 都插不进去。沿革见台账 NAR-0105。
                await self._idle()

    async def run_once(self) -> int:
        """取一批事件并逐条处理，**返回处理条数**。判据驱动的是它，不是 `run`——

        `run` 是一个不会自己结束的循环，判据驱动它就要靠超时或外部信号收尾，
        而那会让判据的失败读数混进「等超时了」这一类。
        """
        handled = 0
        async for raw in self._delivery.poll(max_items=self._max_in_flight):
            await self._handle(raw)
            handled += 1
        return handled

    def stop(self) -> None:
        self._stopped.set()

    async def _idle(self) -> None:
        """空轮的等待。**可被停止信号唤醒**，不是死等一个固定时长——

        用裸 `sleep` 时关停要等这一觉睡完，而宿主的关停超时通常比它短。
        """
        try:
            await asyncio.wait_for(self._stopped.wait(), timeout=self._idle_s)
        except asyncio.TimeoutError:
            pass

    async def _handle(self, raw: Mapping[str, Any]) -> None:
        # N3：归一入口自身也在「毒消息不停消费」的兜底圈内——tracer/span 构造
        # 一旦抛出，逸出这里会杀死整个消费循环（`_handle_inner` 的兜底管不到它）。
        try:
            trace_ctx = self._enter_trace(raw)
        except Exception:  # noqa: BLE001
            _logger.warning("总线轨迹归一失败，按无轨迹处理本条", exc_info=True)
            trace_ctx = None
        try:
            await self._handle_inner(raw)
        finally:
            self._exit_trace(trace_ctx)

    # ── 批二：总线入口的标识归一与根 span（X7）──
    #
    # 总线是三条入站入口之一，但它是**唯一不经过 HTTP 中间件**的一条——
    # 标识归一若只在 TraceRootMiddleware 做，这条路径上的执行树/审计拿到的
    # 全是降级生成的新标识，与事件源头的信封 traceId 对不上（跨节点断链）。
    # 故本入口自建归一点：信封 traceId → 合成 remote parent（非 hex 经
    # SHA-256 确定性映射，与 HTTP 侧同一函数）→ `bus.request` SERVER 根 span
    # → 载体（执行树/审计/出站传播共用）。
    def _enter_trace(self, raw: Mapping[str, Any]) -> Any:
        from agent_runtime.adapters.trajectory_context import (  # noqa: PLC0415
            TraceCarrier,
            set_carrier,
        )

        #: 信封不是映射时关联字段取空串（同 `_handle_inner`），不在轨迹入口抛出。
        fields: Mapping[str, Any] = raw if isinstance(raw, Mapping) else {}
        envelope_trace_id = _field_text(fields, "traceId")
        correlation_id = _field_text(fields, "correlationId")
        tenant_id = _field_text(fields, "tenantId")
        if self._tracer is None:
            if not envelope_trace_id:
                return None
            # 无 tracer（未装批一）：仍把信封标识写入载体——
            # 批二执行树/审计经它取标识，不产 span。
            return ("carrier", set_carrier(TraceCarrier(
                conversation_id=correlation_id,
                trace_id=envelope_trace_id,
                tenant_id=tenant_id,
            )))

        from opentelemetry import trace as ot_trace  # noqa: PLC0415

        from agent_runtime.adapters.inbound.trajectory.identity import (  # noqa: PLC0415
            synthesize_remote_parent,
        )

        parent_context = None
        if envelope_trace_id:
            parent = synthesize_remote_parent(envelope_trace_id)
            if parent is not None:
                parent_context = ot_trace.set_span_in_context(
                    ot_trace.NonRecordingSpan(parent)
                )
        attributes = {
            "openjiuwen.bus.message_id": _field_text(fields, "messageId"),
        }
        if correlation_id:
            attributes["session.id"] = correlation_id
        if not envelope_trace_id:
            # 与 http 根 span 同一标记词表（middleware._traced_call）——
            # 两条入口的降级标记在 span 面上对齐（N5）。
            attributes["trace.degraded"] = True
        cm = self._tracer.start_as_current_span(
            "bus.request",
            kind=ot_trace.SpanKind.SERVER,
            context=parent_context,
            attributes=attributes,
        )
        span = cm.__enter__()
        token = set_carrier(TraceCarrier(
            otel_context=ot_trace.set_span_in_context(span),
            conversation_id=correlation_id,
            # 归一后的 OTel hex trace_id（合成父的映射结果），出站传播与
            # 执行树索引都用它——与原信封值的映射关系由 span 的 trace 承载。
            trace_id=format(span.get_span_context().trace_id, "032x"),
            degraded=not envelope_trace_id,
            tenant_id=tenant_id,
        ))
        return ("span", cm, token)

    @staticmethod
    def _exit_trace(trace_ctx: Any) -> None:
        if trace_ctx is None:
            return
        from agent_runtime.adapters.trajectory_context import reset_carrier  # noqa: PLC0415

        try:
            if trace_ctx[0] == "carrier":
                reset_carrier(trace_ctx[1])
            else:
                _, cm, token = trace_ctx
                reset_carrier(token)
                cm.__exit__(None, None, None)
        except Exception:  # noqa: BLE001 - 收尾失败不影响消费结论
            _logger.warning("总线轨迹收尾失败（忽略）", exc_info=True)

    async def _handle_inner(self, raw: Mapping[str, Any]) -> None:
        #: **信封不是映射时关联字段取空串，照常交用例**：用例判 `ENVELOPE_NULL`、只确认不发投影（上游
        #: `BrokerDeliveryLoop.tick` 对 `ACK_REJECTED` 提交）。在这里直接 `.get` 会在进用例之前抛出、中断本轮消费
        #: （镜像检视 2026-10-27 实测）。
        fields: Mapping[str, Any] = raw if isinstance(raw, Mapping) else {}
        message_id = _field_text(fields, "messageId")
        tenant_id = _field_text(fields, "tenantId")
        # **受理即绑关联字段**（`CL-d8f7165a3839`）：总线是三条入站入口之一，
        # 不在这里绑，只跑总线消费的宿主三个字段一个都没有，而日志照常输出、不报错。
        #
        # **本入口用信封上的标识**：`correlationId` 是这一族事件的关联键，
        # 落到 context 位；agent 位取目标服务标识——本消费者服务哪个 Agent
        # 由它决定。task 位在这里还没有（Task 由桥接送进标准入口时才建）。
        # **先清再绑**：本消费者在同一个协程里连跑多条消息，而上下文变量不随
        # 消息边界复位。`bind_call_identity` 的语义是「空值不覆盖已有值」——
        # 那对单次 HTTP 请求是对的（一次调用里先拿会话标识、后拿 Task 标识），
        # 放在这里却让**第二条信封为空的消息读到上一条的标识**。
        # 运维按会话捞日志时，第二条消息的日志挂在第一条的会话上，违背「runtime 实例对外无状态」。
        # 沿革见台账 NAR-0106。
        reset_call_identity()
        bind_agent_identity(_field_text(fields, "targetServiceId"))
        # **`traceId` 一并绑**：信封本来就带这个字段（`domain/bus/envelope.py` 的
        # `trace_id`），不传则总线路径上每条日志的链路位恒空，需求九「链路标识贯穿」
        # 在这一条入口上不成立。沿革见台账 NAR-0107。
        bind_call_identity(
            context_id=_field_text(fields, "correlationId"),
            trace_id=_field_text(fields, "traceId"),
        )

        # 在可能抛错的步骤前初始化：异常分支要读它，不能因赋值尚未执行而未绑定；try 本身不建立局部作用域。
        acked = False
        try:
            # **受理即确认**（`CL-212432c8c82b`）：确认要的 messageId 与 tenantId
            # 只有本件有，故回调在这里按条绑定，交给用例在预检/准入通过后、桥接执行之前调。
            #
            # 不这样做的话确认只能等 `consume_once` 整个返回——而它内部
            # 同步跑完执行（A2A 阻塞式发送语义本身如此，不是包装层造成的），
            # 一条五分钟的任务要五分钟后才确认，总线那一侧看到「迟迟不确认」多半会重投。
            # 受理点确认只解决确认时机：本循环逐条处理，这条执行期间后一条消息仍在等。

            async def _ack_now() -> None:
                nonlocal acked
                if acked:
                    return
                acked = True
                await self._acknowledge(message_id, tenant_id)

            outcome = await self._use_case.consume_once(raw, on_admitted=_ack_now)
        except Exception as exc:  # noqa: BLE001  见模块文档：一条毒消息不停掉整个消费
            _logger.exception(
                "总线事件处理抛出未预期异常，交回重投：消息=%s 租户=%s（%s）",
                message_id, tenant_id, exc,
            )
            # **已确认过就不再退回**：受理点确认说的是「这条消息我收下了」，
            # 退回说的是「我没处理成，你再投一次」——同一条消息不能两者都做。
            # 总线会重投一条**已经在执行的**事件，第二次靠幂等兜住是巧合，
            # 而幂等兜不住的那部分（执行已产生的对外投影）会重复。
            #
            # 上游没有这个矛盾：它的确认在处理返回之后按结论分派
            # （`BrokerDeliveryLoop`：`ACK_CONSUMED`／`ACK_REJECTED` 才提交、
            # `RETRY` 才退回），确认与退回天然互斥。我方把确认提到受理点之后，
            # 互斥性要自己维持：收尾路径与这条异常路径都判 `acked`。沿革见台账 NAR-0108。
            if not acked:
                await self._reject(message_id, tenant_id, "用例抛出未预期异常")
            return

        if acked:
            # **受理点已确认过：收尾时既不重复确认，也不退回**。
            #
            # 退回会让总线重投一条**已经在执行的**事件——第二次撞上幂等表
            # 才被拦下，那是靠幂等兜住的巧合。而重复确认多数 broker 容忍，
            # 但会让「确认了几次」这个读数失去意义。
            #
            # **但结论不能丢**：用例判了 retry（例如受理之后投影发布失败）
            # 而消息已确认、退不回去时，两边说的是相反的事。静默是最坏的一种——
            # 读日志的人会以为它被重投了。留一条 error 级痕迹让运维看得见。
            # `outcome` 可能为空（用例在受理后直接收束的路径），空即无结论可丢。
            # 沿革见台账 NAR-0109。
            if outcome is not None and not outcome.acknowledge:
                _logger.error(
                    "用例判「交给重投」但消息已在受理点确认，退不回去："
                    "消息=%s 租户=%s 原因=%s。这一条不会被总线重投，"
                    "其副作用（若有）需人工核对",
                    message_id, tenant_id, outcome.reason,
                )
            return
        if outcome.acknowledge:
            await self._acknowledge(message_id, tenant_id)
        else:
            await self._reject(message_id, tenant_id, outcome.reason)

    async def _acknowledge(self, message_id: str, tenant_id: str) -> None:
        try:
            await self._delivery.acknowledge(message_id, tenant_id=tenant_id)
        except Exception:  # noqa: BLE001  确认失败只能记一行
            # **确认失败不改变已发生的事**：Task 已建、投影已发。broker 会重投，
            # 而重投会被准入记录判成复用、补发等价投影。故这里不重试、不回滚。
            _logger.warning(
                "总线消费确认失败，等待重投并复用：消息=%s", message_id, exc_info=True
            )

    async def _reject(self, message_id: str, tenant_id: str, reason: str) -> None:
        try:
            await self._delivery.reject(message_id, tenant_id=tenant_id, requeue=True)
        except Exception:  # noqa: BLE001
            _logger.warning(
                "总线消息退回失败：消息=%s（%s）", message_id, reason, exc_info=True
            )


class BusConsumerLifecycle:
    """把消费循环挂进宿主的启停。

    **开关关闭时本类根本不被构造**——不是「构造了但不订阅」。后者会让 broker 侧
    仍然认为本 runtime 在消费，于是发给它的事件堆在队列里没人处理
    （详设 §11.2：关闭时不订阅、不消费、不发布）。
    """

    def __init__(
        self,
        consumer: BusEventConsumer,
        *,
        repair: Optional[Callable[[], Awaitable[Any]]] = None,
        repair_interval_s: float = 5.0,
        relays: Tuple[Any, ...] = (),
    ) -> None:
        """
        参数 repair：投影修复扫描的一轮（待修清单 N100）；给了即与消费循环同起同停，每隔
            `repair_interval_s` 秒跑一轮（上游 `BusProjectionRepairScheduler`）。一轮失败只记日志，下一轮照跑。
        参数 relays：发布中继。停机时关掉它们：已排的重试跑完（有上限），此后不再排新的。
        """
        self._consumer = consumer
        self._task: Optional[asyncio.Task] = None
        self._repair = repair
        self._repair_interval_s = repair_interval_s
        self._repair_task: Optional[asyncio.Task] = None
        self._relays = relays

    async def start(self) -> None:
        if self._task is not None:
            return
        self._task = asyncio.create_task(self._consumer.run())
        if self._repair is not None:
            self._repair_task = asyncio.create_task(self._repair_loop())

    async def stop(self) -> None:
        """停消费循环与修复扫描、关中继，状态复位。

        **消费循环已因异常结束时照样收尾**：那个异常在收尾之后再抛给调用方。
        它若在第一个 `await` 处逸出，修复扫描不停、中继不关、状态不复位，再调一次仍抛同一个异常、
        永远收不回。

        **没启动过也关中继**：中继的重试协程由发布动作排出，
        与消费循环启没启动无关——宿主不调 `start` 而直接用用例层消费、随后停机时，
        不关中继会让未到点的重试协程留在事件循环里。上游 `BusResponseRelay` 注册为
        `destroyMethod = "close"` 的 bean，容器关闭时总会调，与消费生命周期无关。
        沿革见台账 NAR-0110。
        """
        if self._task is not None:
            self._consumer.stop()
        tasks = (self._task, self._repair_task)
        self._task = None
        self._repair_task = None
        try:
            for task in tasks:
                if task is not None:
                    task.cancel()
            await asyncio.gather(*(t for t in tasks if t is not None), return_exceptions=True)
        finally:
            for relay in self._relays:
                await relay.aclose()
        loop_task = tasks[0]
        crashed = loop_task.exception() if loop_task is not None and not loop_task.cancelled() else None
        if crashed is not None:
            raise crashed

    async def _repair_loop(self) -> None:
        """每隔一个修复间隔跑一轮（首轮也等一个间隔，上游 `scheduleNext` 同）。"""
        repair = self._repair
        if repair is None:
            return
        while True:
            await asyncio.sleep(self._repair_interval_s)
            try:
                await repair()
            except Exception:  # noqa: BLE001  一轮失败下一轮照跑（上游同）
                _logger.warning("投影修复扫描一轮失败，下一轮重试", exc_info=True)
