# coding: utf-8

"""审计决策分派器（Feat-DFX-003b §4.5.6 审计取回 / C15 身份 / C16 五字段 / C17 落地隔离）。

## 它解决什么

把护栏的审计决策（`GuardrailDecision`）经**有界队列**异步投递给审计落地实现
（`GuardrailAuditSink`），使落地**绝不能拖住工具调用**：`on_decision` 同步、在护栏回调
所在任务内调用，只入队（满则丢弃 + 计数告警）、不 await、不抛出；消费者任务在后台排空
队列、调落地实现（落地抛异常只记警告，不影响决策与执行）。

## 队列与关闭（§4.7 常量，不开放配置）

- `AUDIT_QUEUE_CAPACITY = 1024`（有界；满则丢弃 + 计数告警，T72）。
- `AUDIT_DRAIN_TIMEOUT_S = 5.0`（关闭排空时限；超时丢弃剩余 + 警告 + 消费者结束，T96）。
- 关闭（`close()`）：置已关、投哨兵、至多等 `drain_timeout_s` 排空；之后不再入队。

## 记录组装（§2.3.1 第 345 行：读身份 → 组记录 → 入队）

`on_decision` 收到的是裸决策，**在回调任务内**读出本次请求的审计身份（`identity_provider`，
缺省 `current_guardrail_identity`），补齐五个归属字段与会话标识，组
`RuntimeGuardrailAuditRecord` 再入队。读不到身份（未经入口绑定）时五个归属字段取空串、
`degraded` 列全部五个记录键名——不是整条丢弃，也不是拿空身份冒充正常记录。

## 缺省落地（§2.3.1 第 353 行）

`LoggingGuardrailAuditSink`：一条记录一行 JSON（键驼峰，见 §7.2），INFO 级，
**不含工具参数明文**（§4.5.4 禁止项）。只保证决策可见，不保证证据留存；有留存要求的
智能体自行覆盖。详设把这个类与分派器都排在 `audit.py` 一个文件里；本仓沿用既有模块名
`audit_dispatcher.py`（改名会牵动既有 import，结构合并到同一模块即可）。

## 依赖

出站适配层依赖 ports（允许）：`GuardrailAuditSink` Protocol 经 TYPE_CHECKING + 鸭子类型；
身份读取走同层的 `adapters.guardrail_identity`。
"""

from __future__ import annotations

import asyncio
import json
import logging
from typing import TYPE_CHECKING, Any, Callable, Optional, Protocol

from agent_runtime.adapters.guardrail_identity import current_guardrail_identity

logger = logging.getLogger(__name__)

if TYPE_CHECKING:
    from agent_runtime.adapters.guardrail_identity import GuardrailIdentity
    from agent_runtime.ports.guardrail import GuardrailDecision, RuntimeGuardrailAuditRecord

#: §4.7 队列容量（有界；不开放配置）。
AUDIT_QUEUE_CAPACITY: int = 1024
#: §4.7 关闭排空时限（秒；不开放配置）。
AUDIT_DRAIN_TIMEOUT_S: float = 5.0

#: 队列哨兵（消费者结束信号）。
_SENTINEL: Any = object()


#: 缺省落地（`LoggingGuardrailAuditSink`）的日志器名，设计字面（§2.3.1 第 353 行）。
LOGGING_SINK_LOGGER_NAME: str = "agent_runtime.guardrail.audit"

#: 身份读不到时被降级的五个归属字段（记录键名，蛇形；§2.3.1 第 345 行）。
_ATTRIBUTION_KEYS: tuple[str, ...] = ("tenant_id", "trace_id", "task_id", "runtime_id", "client_ref")

#: 记录键 → 线上驼峰键（§7.2 示例的字段名逐一对应）。
_CAMEL_KEYS: dict[str, str] = {
    "tool_name": "toolName",
    "tool_call_id": "toolCallId",
    "matched_rule": "matchedRule",
    "timestamp_ms": "timestampMs",
    "tenant_id": "tenantId",
    "trace_id": "traceId",
    "task_id": "taskId",
    "runtime_id": "runtimeId",
    "client_ref": "clientRef",
    "conversation_id": "conversationId",
}


def _camel(key: str) -> str:
    """记录键名转线上驼峰；未列出的键原样返回（新增字段不至于写不出来）。"""
    return _CAMEL_KEYS.get(key, key)


class _SinkProtocol(Protocol):
    """鸭子类型协议（运行时不强校验，避免 ports 导入）。"""

    async def write(self, record: "RuntimeGuardrailAuditRecord") -> None:  # pragma: no cover
        ...


class LoggingGuardrailAuditSink:
    """缺省审计落地：一条记录一行 JSON（键驼峰、INFO 级、不含工具参数明文）。

    §4.5.4 的禁止项「审计缺省落地写出工具参数明文」由本类守住：记录里本来就没有
    工具参数（`GuardrailDecision` 只带工具名、调用标识与命中串），本类也不去别处取。
    """

    def __init__(self, logger_name: str = LOGGING_SINK_LOGGER_NAME) -> None:
        #: 设计字面给的是固定日志器名（不是在哪个模块里就用 `__name__`）：
        #: 部署方按这个名字配日志级别，改名等于让既有配置失效。
        # 日志器名由构造参数传入、不在本模块用 `logging.getLogger(__name__)` 取，属
        # 统一注入的包根日志器（`agent_runtime`）：层级判据按设计字面放行并另有一条
        # 判据钉住这个名字。
        self._logger = logging.getLogger(logger_name)

    @staticmethod
    def _line(record: "RuntimeGuardrailAuditRecord") -> str:
        """把记录摊成一行 JSON：决策摘要 + 五个归属字段 + 会话标识 + 降级标记。"""
        decision = record.decision
        payload: dict[str, Any] = {
            "decision": decision.kind.value,
            "origin": decision.origin,
            "toolName": decision.tool_name,
            "toolCallId": decision.tool_call_id,
            "matchedRule": decision.matched_rule,
            "timestampMs": decision.timestamp_ms,
        }
        for key in ("tenant_id", "trace_id", "task_id", "runtime_id", "client_ref", "conversation_id"):
            payload[_camel(key)] = getattr(record, key)
        payload["degraded"] = [_camel(name) for name in record.degraded]
        return json.dumps(payload, ensure_ascii=False)

    async def write(self, record: "RuntimeGuardrailAuditRecord") -> None:
        self._logger.info("%s", self._line(record))


def _is_blank(value: object) -> bool:
    """``None``、空串或全空白视为「未给」（身份字段是头/元数据值）。"""
    if value is None:
        return True
    if isinstance(value, str):
        return value.strip() == ""
    return False


class GuardrailAuditDispatcher:
    """审计决策分派器：有界队列 + 后台消费者任务 + 同步非阻塞入队 + 排空关闭。

    - `on_decision`：同步、非阻塞、不抛出（§4.5.6）；入队，满则丢弃 + 计数告警（T72）。
    - 消费者任务：后台排空队列，调落地实现；落地抛异常只记警告（T71）。
    - `close`：置已关 + 投哨兵 + 至多等 `drain_timeout_s` 排空；超时丢弃剩余 + 警告（T96）。
    - 消费者任务惰性创建（首个 `on_decision` 在回调任务内创建，保证事件环可用）。

    **宿主约束**：消费者任务与 `close()` 必须在同一事件环内。若宿主跨事件环
    （如在事件环 A 创建消费者、在事件环 B 调 `close()`），`close()` 无法排空
    事件环 A 的队列，哨兵不会被消费，`close()` 超时后丢弃剩余。接线时宿主应
    在同一事件环内创建分派器、注册 rail、执行 handler、最后 `close()`。
    """

    def __init__(
        self,
        sink: Optional["_SinkProtocol"] = None,
        *,
        identity_provider: Callable[[], Optional["GuardrailIdentity"]] = current_guardrail_identity,
        capacity: int = AUDIT_QUEUE_CAPACITY,
        drain_timeout_s: float = AUDIT_DRAIN_TIMEOUT_S,
    ) -> None:
        self._sink = sink
        #: 身份读取口：缺省读协程上下文里的身份载体（§4.8.1），测试与 T55 的真接线可注入。
        self._identity_provider = identity_provider
        self._capacity = capacity
        self._drain_timeout_s = drain_timeout_s
        self._queue: "asyncio.Queue[Any]" = asyncio.Queue(maxsize=capacity)
        self._consumer_task: Optional["asyncio.Task[Any]"] = None
        self._closed = False
        self._dropped = 0
        self._dispatched = 0

    def on_decision(self, decision: "GuardrailDecision") -> None:
        """同步、非阻塞、不抛出：读身份 → 组记录 → 入队（满则丢弃 + 计数告警）。

        消费者任务惰性创建（首个调用在回调任务内，事件环可用）。已关闭时丢弃该条、计数并记警告
        （§4.7.1「满了或已关闭则丢弃该条并记警告」；上游 `onDecision` 在审计工作线程不可用时同样
        丢弃并记警告）。
        """
        if self._closed:
            self._dropped += 1
            logger.warning("审计分派器已关闭，丢弃决策（累计 %d）", self._dropped)
            return
        try:
            self._queue.put_nowait(self._enrich(decision))
        except Exception as exc:  # noqa: BLE001 - on_decision 不抛出（§4.5.6）
            if isinstance(exc, asyncio.queues.QueueFull) or type(exc).__name__ == "QueueFull":
                self._dropped += 1
                logger.warning("审计队列满（容量 %d），丢弃决策（累计 %d）", self._capacity, self._dropped)
            else:
                logger.warning("审计入队异常，忽略（on_decision 不抛出）", exc_info=True)
            return
        if self._consumer_task is None:
            try:
                loop = asyncio.get_running_loop()
                self._consumer_task = loop.create_task(self._consume())
            except RuntimeError:
                # 无运行事件环（同步上下文）：不创建消费者，入队即可（关闭时排空）。
                pass

    def start(self) -> None:
        """装配期启动：幂等创建消费者任务（§4.9.6 上下文干净）。

        必须在事件环内调用（应用启动钩子）。若消费者任务已存在，幂等返回。
        无事件环时只记警告（裸用法）；wiring 场景由调用方检查 `started`。
        """
        if self._consumer_task is not None:
            return
        try:
            loop = asyncio.get_running_loop()
            self._consumer_task = loop.create_task(self._consume())
            logger.debug("护栏审计消费者任务已启动（装配期）")
        except RuntimeError:
            logger.warning("护栏审计 start() 无运行事件环，消费者将由首个 on_decision 惰性创建")

    @property
    def started(self) -> bool:
        """消费者任务是否已成功创建（wiring 场景检查用）。"""
        return self._consumer_task is not None

    def _enrich(self, decision: "GuardrailDecision") -> "RuntimeGuardrailAuditRecord":
        """把裸决策补成审计记录：五个归属字段 + 会话标识 + 降级标记（§2.3.1 第 345 行）。

        **读不到身份不丢记录**：没有身份就没有证据链，比留着一条降级记录更糟。五个归属
        字段取空串，`degraded` 列出这五个记录键名，落地那一行照旧写出——于是「哪个请求
        的审计缺身份」在日志里看得见，而不是静默少一条。
        """
        from agent_runtime.ports.guardrail import RuntimeGuardrailAuditRecord  # noqa: PLC0415

        identity: Optional["GuardrailIdentity"] = None
        try:
            identity = self._identity_provider()
        except Exception:  # noqa: BLE001 - 身份读取失败按「读不到」处置，不拖住工具调用
            logger.warning("审计身份读取抛异常，按未绑定处置（记录降级，不丢）", exc_info=True)
            identity = None
        if identity is None:
            return RuntimeGuardrailAuditRecord(
                decision=decision,
                tenant_id="",
                trace_id="",
                task_id="",
                runtime_id="",
                client_ref="",
                conversation_id="",
                degraded=_ATTRIBUTION_KEYS,
            )
        # **逐字段降级**（§4.8.1，T55）：登记里的这份身份本身也可能有空格——入口漏绑
        # （如退化装配下取不到任务标识）不会把记录丢掉，也不会静默写成空值。空的那个
        # 记录键名与身份构造时记下的降级键**合并**（并集、按固定次序），并记一条警告，
        # 于是「哪个请求的审计缺哪个字段」在日志里看得见。
        values = {
            "tenant_id": identity.tenant_id,
            "trace_id": identity.trace_id,
            "task_id": identity.task_id,
            "runtime_id": identity.runtime_id,
            "client_ref": identity.client_ref,
        }
        missing = tuple(name for name in _ATTRIBUTION_KEYS if _is_blank(values.get(name)))
        degraded = tuple(
            name for name in _ATTRIBUTION_KEYS if name in set(identity.degraded) | set(missing)
        )
        # **告警只给「应有而缺失」的字段**：`trace_id` 在轨迹链关闭时恒空（E7、E10），
        # 那是常态而非异常——对它记 warning 等于每次工具调用刷一条日志。空 trace 记
        # debug；租户/任务这类入口保证非空的字段缺失才 warning（真漏绑）。
        alarming = tuple(name for name in missing if name not in ("trace_id", "client_ref"))
        if alarming:
            logger.warning(
                "护栏审计身份缺字段，按空值记录并标记降级：字段=%s 会话=%s",
                ",".join(alarming),
                identity.conversation_id or "-",
            )
        elif missing:
            logger.debug(
                "护栏审计身份可空字段为空（轨迹关闭等常态）：字段=%s 会话=%s",
                ",".join(missing),
                identity.conversation_id or "-",
            )
        return RuntimeGuardrailAuditRecord(
            decision=decision,
            tenant_id=values["tenant_id"],
            trace_id=values["trace_id"],
            task_id=values["task_id"],
            runtime_id=values["runtime_id"],
            client_ref=values["client_ref"],
            conversation_id=identity.conversation_id,
            degraded=degraded,
        )

    async def _consume(self) -> None:
        """消费者任务：排空队列，调落地实现（落地抛异常只记警告）。"""
        while True:
            record = await self._queue.get()
            if record is _SENTINEL:
                break
            self._dispatched += 1  # 已取出即计投递数（落地异常不影响计数，T71）
            try:
                if self._sink is not None:
                    await self._sink.write(record)
            except Exception:  # noqa: BLE001 - 落地隔离：决策与执行不受影响（T71）
                logger.warning("审计落地实现抛异常，忽略（决策与执行不受影响）", exc_info=True)

    async def close(self) -> None:
        """关闭：置已关 + 投哨兵 + 至多等 `drain_timeout_s` 排空。

        超时丢弃剩余 + 警告；之后不再入队（T96）。无消费者任务时直接清空队列。
        """
        if self._closed:
            return
        self._closed = True
        if self._consumer_task is not None:
            self._queue.put_nowait(_SENTINEL)
            try:
                await asyncio.wait_for(self._consumer_task, timeout=self._drain_timeout_s)
            except asyncio.TimeoutError:
                remaining = self._queue.qsize()
                logger.warning("审计队列排空超时（%.1fs），丢弃剩余 %d", self._drain_timeout_s, remaining)
                self._consumer_task.cancel()
                try:
                    await self._consumer_task
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
        else:
            # 无消费者任务（从未入队或无事件环）：清空队列。
            while True:
                try:
                    self._queue.get_nowait()
                except asyncio.QueueEmpty:
                    break

    @property
    def dropped(self) -> int:
        """累计丢弃数（测试判据）。"""
        return self._dropped

    @property
    def dispatched(self) -> int:
        """累计投递数（详设 Feat-DFX-003b 声明的只读属性；落地异常不影响计数）。"""
        return self._dispatched

    @property
    def closed(self) -> bool:
        return self._closed
