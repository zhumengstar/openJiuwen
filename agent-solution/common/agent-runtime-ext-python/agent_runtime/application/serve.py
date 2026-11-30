# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""用例编排 ServeOrchestrator（application 层，ServeOrchestrator 语义沿用 L1）。

把一次标准调用编排为对**单 Agent** handler 的执行 + 结果流中继。同步与流式共享同一
执行路径（FEAT-001 §2.4）：handler 恒以流产出，query 由本层聚合（drain），stream_query
直接中继。单 Agent（FEAT-002）：handler 在装配期选定并注入（依赖倒置，只依赖 port）。

并发（L2-overview §9.2）：每请求独立 ctx、不共享可变执行态；取消标记按会话取消（同一 conversation_id 的所有任务）。
"""
from __future__ import annotations

import asyncio
import contextlib
import logging
from collections.abc import Mapping
from dataclasses import replace

#: `Any` 只出现在字符串形式的注解里（`"dict[str, Any] | None"`），
#: pylint 的未用导入判定看不进字符串，故显式留注说明它并非多余。
from typing import (  # noqa: F401
    Any,
    AsyncGenerator,
    AsyncIterator,
    Awaitable,
    Callable,
    Iterable,
    Optional,
    cast,
)

from agent_runtime.application.active_streams import (
    ActiveStreamRegistry,
    StreamHandle,
    notify_interrupt,
)
from agent_runtime.application.guardrail_confirmation import (
    GuardrailConfirmationHandoff,
    is_confirm_fragment,
)
from agent_runtime.application.remote_batch import RemoteBatchSettlement
from agent_runtime.domain.aggregate import (
    aggregate_stream,
    handle_stream_close_failure,
)
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.message_part import MessagePart
from agent_runtime.domain.remote.delegation import (
    DEFAULT_INPUT_PROMPT,
    OUTCOME_CANCELED,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    REMOTE_BATCH_SHADOW_UNAVAILABLE,
    MemberOutcome,
    RemoteContinuationRejected,
    RemoteDelegation,
)
from agent_runtime.domain.result import (
    QueryChunk,
    QueryResponse,
    ResponseMetadataRuleViolation,
    validate_response_metadata,
)
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.ports.callback import CallbackSink
from agent_runtime.ports.conversation_cleanup import ConversationTaskCleanup
from agent_runtime.ports.guardrail import HandoffOutcome
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.interrupt import InterruptReason
from agent_runtime.ports.remote_batch import ReadyBatchResume, RemoteBatchRunner
from agent_runtime.ports.task_agent import TaskAgentRejected, TaskScopedHandler

_logger = logging.getLogger(__name__)

#: 同一轮既有远端委派、又有别的中断（端侧工具、用户交互、部署方审批）时失败原因的**缺省值**：
#: 上游 `A2AEnabledServeOrchestrator` 的错误码常量 `MIXED_INTERRUPT_ERROR` 本身。上游对外的整句是
#: 这个码再接一段说明文字，说明文字里有协议名，内层不写协议名——整句由装配层经构造参数
#: `mixed_interrupts_error` 注入（标准协议入口的组合根注入上游原文）。本帧不带码，上游 A2A 执行件
#: 经 `failAndDrain` 以异常原文作失败状态消息、以兜底码作错误码。
MIXED_DELEGATION_INTERRUPTS_CODE = "CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED"


def _correlation_error(pending: "list[RemoteDelegation]") -> str:
    """一轮委派的关联标识不合法时的失败正文；合法时为空串。

    逐项照上游 `RemoteInvocationBatchMapper.parse` 的次序判：某一项的 `toolCallId` 为空白（照 Java `isBlank`，
    `is_blank_text`：只由不换行空格组成的标识不算空白，待修清单 N136）即
    `CORE_INTERRUPT_CORRELATION_MISSING`；与前面某一项相同即 `CORE_INTERRUPT_CORRELATION_CONFLICT: <标识>`。
    **按出现次序判第一个不合法的**：上游在第一个不合法项上抛出，后面的项不再看。
    """
    seen: set[str] = set()
    for delegation in pending:
        tool_call_id = str(delegation.tool_call_id or "")
        if is_blank_text(tool_call_id):
            return "CORE_INTERRUPT_CORRELATION_MISSING"
        if tool_call_id in seen:
            return f"CORE_INTERRUPT_CORRELATION_CONFLICT: {tool_call_id}"
        seen.add(tool_call_id)
    return ""


def _parent_task_id(ctx: ServeRequest) -> str:
    """远端委派批次的父任务标识：本轮请求带任务标识即用它，缺（空或全空白）时回落会话标识。

    照上游 `RemoteInvocationBatchCoordinator.parentTaskId`：元数据里的 `runtime.parentTaskId`
    非空白即用，否则取 `request.getConversationId()`。空白照 Java `isBlank` 判（`is_blank_text`）。
    批次影子、续接查等待点、还回等待点都按这个值定位，故本模块凡传 `parent_task_id` 处
    一律经此取值，不直接读 `ctx.task_id`。

    缺任务标识的是自定义 REST 入口不接任务存储的降级形态：入口不建 Task，请求上没有任务标识。
    传空串时执行端口见空即不写影子、续接查不到等待点，远端成员要求输入后的下一条消息
    会被续进本地智能体、远端收不到回答。沿革见台账 NAR-0497。
    """
    task_id = ctx.task_id
    return ctx.conversation_id if is_blank_text(task_id) else task_id


def _schedule_detached(coro: Awaitable[object], what: str, holder: "set[asyncio.Future]") -> None:
    """调度一个不等待的收尾协程：留引用防回收，失败记错误日志（不抛——调用方在收尾路径上）。

    参数 holder：持有这些任务引用的集合，由编排器实例提供。**必须留引用**：事件循环对任务
    只持弱引用，没人引用的任务可能在跑完前被回收，等待点就停在排队或运行中、且不留日志。
    完成即移出。放在实例上而不是模块级，是不让进程内出现跨实例共享的可变状态。
    """
    fut = asyncio.ensure_future(coro)
    holder.add(fut)

    def _done(f: "asyncio.Future") -> None:
        holder.discard(f)
        if not f.cancelled() and f.exception() is not None:
            _logger.error("收尾任务失败：%s", what, exc_info=f.exception())

    fut.add_done_callback(_done)


#: 确认片段的映射形与 `MessagePart` 之间的两个转换。
#:
#: 受理件按**映射**读片段（它是应用层纯函数，不认识领域值对象），而请求里的片段是
#: `MessagePart`。转换只此一处，别处不得各写一份——两份转换迟早对不上，而症状是
#: 「剥除不生效」，看起来像受理件的错。
def _parts_as_mappings(parts: "list[MessagePart]") -> tuple[dict[str, Any], ...]:
    return tuple(
        {
            "kind": part.kind,
            "text": part.text,
            # **raw 必须带过去**：剥除是「去掉确认片段」，不是「重建请求」。丢了它，
            # 带文件的请求在编排层就被掏空。沿革见台账 NAR-0498。
            "raw": part.raw,
            "data": part.data,
            "url": part.url,
            "filename": part.filename,
            "media_type": part.media_type,
            "metadata": dict(part.metadata),
        }
        for part in parts
    )


def _part_from_mapping(mapping: Mapping[str, Any]) -> MessagePart:
    return MessagePart(
        kind=str(mapping.get("kind", "")),
        text=str(mapping.get("text", "") or ""),
        raw=mapping.get("raw") or b"",
        data=mapping.get("data"),
        url=str(mapping.get("url", "") or ""),
        filename=str(mapping.get("filename", "") or ""),
        media_type=str(mapping.get("media_type", "") or ""),
        metadata=dict(mapping.get("metadata") or {}),
    )


def _is_confirm_part(part: object) -> bool:
    """消息里的一个片段是不是确认载荷片段（与受理件剥除同一条判据）。"""
    return isinstance(part, MessagePart) and is_confirm_fragment(_parts_as_mappings([part])[0])


def _without_confirm_parts(request: ServeRequest) -> ServeRequest:
    """剥除请求每条消息里的确认片段（DFX-003 §4.6.3 清洗落点 ①）；无片段可剥时原样返回。

    受理件只看最后一条用户消息；续接请求由 `for_resume` 在原消息后追加一条，原请求那条的
    确认片段要在这里一并剥掉，否则处理器与远端批次影子（`_request_snapshot`）都还读得到它。
    片段被剥光时去掉片段键，与 `with_last_message_content` 同一形状。
    """
    parts_key = ServeRequest.MESSAGE_PARTS_KEY
    messages: list[Any] = []
    stripped = False
    for message in request.messages:
        parts = message.get(parts_key) if isinstance(message, dict) else None
        if not isinstance(parts, (list, tuple)):
            messages.append(message)
            continue
        kept = [part for part in parts if not _is_confirm_part(part)]
        if len(kept) == len(parts):
            messages.append(message)
            continue
        stripped = True
        copied = {key: value for key, value in message.items() if key != parts_key}
        if kept:
            copied[parts_key] = kept
        messages.append(copied)
    return replace(request, messages=messages) if stripped else request


#: 护栏确认处选「取消」时补发的取消帧原因（§4.6.5；只进日志，不上 wire）。
_GUARDRAIL_CANCEL_REASON = "cancelled at a guardrail confirmation"
#: 一轮里出现即决定了 Task 去向的帧类型：取消接力不得覆盖它们（§4.6.5）。
_TURN_DECIDING_TYPES = frozenset(
    {QueryChunk.TYPE_INTERRUPT, QueryChunk.TYPE_ERROR, QueryChunk.TYPE_CANCEL}
)


class _ResponseMetadataBox:
    """一次编排调用的响应元数据收集盒（Feat-Func-001b §4.2）。

    **入口方法调用内的局部量，不是实例属性**：同一实例被并发调用时每次调用各一份，
    映射不跨请求串（用例 35）。生命周期跨一次入口调用内的各轮处理器流——
    每轮处理器流开始时清空（续跑轮取续跑轮的值，首轮的不得残留，用例 17）；
    「见过错误／中断／异常」的标记跨轮累积。
    """

    def __init__(self) -> None:
        self.metadata: dict[str, Any] = {}
        self.error_seen = False
        self.interrupt_seen = False
        self.cancel_seen = False
        self.failed = False

    def clear(self) -> None:
        """一轮处理器流开始时清空：覆盖同次调用内上一轮的。"""
        self.metadata = {}

    @property
    def withheld(self) -> bool:
        """交出过错误帧、中断帧、取消帧，或生成器因异常结束：这一次调用不回调元数据。"""
        return any((self.error_seen, self.interrupt_seen, self.cancel_seen, self.failed))


def _note_box_flags(box: _ResponseMetadataBox, chunk: QueryChunk) -> None:
    """收集盒的「见过错误帧／中断帧／取消帧」标记按帧记（Feat-Func-001b §4.2、Feat-DFX-003b §4.6.5）。

    含扣住后放出的中断帧：它们在交出那一帧时记，不在扣住时记。取消帧（处理器自产的，
    或确认处选取消后本层补发的）落取消终态，取消终态不携带响应元数据（T99）。
    """
    if chunk.type == QueryChunk.TYPE_ERROR:
        box.error_seen = True
    elif chunk.type == QueryChunk.TYPE_INTERRUPT:
        box.interrupt_seen = True
    elif chunk.type == QueryChunk.TYPE_CANCEL:
        box.cancel_seen = True


def _deliver_response_metadata(
    box: _ResponseMetadataBox,
    handle: StreamHandle,
    on_response_metadata: Optional[Callable[[dict[str, Any]], None]],
) -> None:
    """编排层完成回调：至多一次、在最后一帧之后、入参为副本（Feat-Func-001b §4.2）。

    成功且非空才回调；交出过错误帧、交出过中断帧、交出过取消帧、协作式取消、生成器因异常
    结束——五种都不回调。调用方没传回调时只拦不回调。
    """
    if on_response_metadata is None:
        return
    if not box.metadata:
        return
    if box.withheld:
        return
    if handle.cancelled:
        return
    #: **回调失败不掩盖请求结果**（!865 检视警告）：本函数在生成器 `finally` 里调用，宿主回调抛错会在
    #: 消费方最后一次取帧处冒出，把一次已走完的请求翻成异常（还可能掩盖在途的主异常）。与处理器对
    #: `on_request_done` 的处置同法：捕获、记警告带堆栈，宿主原文只进服务端日志。
    try:
        on_response_metadata(dict(box.metadata))
    except Exception:  # noqa: BLE001  收尾回调失败不掩盖请求结果
        _logger.warning("on_response_metadata 异常（已忽略，不掩盖请求结果）", exc_info=True)


@contextlib.asynccontextmanager
async def _closing_if_possible(obj: object) -> AsyncIterator[None]:
    """退出时若对象有可调用的 aclose 则关，没有就什么都不做。

    端口只保证 stream_query 返回 AsyncIterator，普通迭代器类没有 aclose；
    无条件 aclosing 会在正常耗尽后抛 AttributeError。

    **关闭失败不改变已正常走完的请求结果**（已裁定）：循环体无异常、流已正常走完时，
    `aclose()` 抛出的异常只记警告日志（带 `exc_info`，不外发），不把成功请求改成失败——
    「对外兼容」要求阻塞在存量行为上，而存量在关闭失败时仍返回成功。循环体本就有异常
    （含取消）时照旧交给 `handle_stream_close_failure`。沿革见台账 NAR-0499。
    """
    main_exc: BaseException | None = None
    try:
        yield
    except BaseException as exc:
        main_exc = exc
        raise
    finally:
        aclose = getattr(obj, "aclose", None)
        if callable(aclose):
            try:
                await aclose()
            except Exception as close_exc:  # noqa: BLE001
                if main_exc is None:
                    # 已正常走完：只记警告（详设 §1.2 兼容承诺）。
                    # 抛出会把一个已成功返回给客户端的请求翻成失败，与存量行为不符。
                    # 沿革见台账 NAR-0500。
                    _logger.warning(
                        "源流关闭失败（流已正常走完，仅记录，不改变请求结果）",
                        exc_info=close_exc,
                    )
                else:
                    handle_stream_close_failure(close_exc, main_exc)


class ServeOrchestrator(CallbackSink):
    """标准调用 → 单 Agent handler 执行 + 结果流编排。

    **显式声明 `CallbackSink`**：「谁实现了这份契约」写在继承链上，不靠鸭型满足——
    与 `adapters/outbound/remote/card_resolver.py` 对 `RemoteAgentCardResolver` 的处置同形。
    沿革见台账 NAR-0501。
    """

    def __init__(
        self,
        handler: AgentHandler,
        *,
        batch_runner: Optional[RemoteBatchRunner] = None,
        streams: Optional[ActiveStreamRegistry] = None,
        mixed_interrupts_error: str = MIXED_DELEGATION_INTERRUPTS_CODE,
        confirmation_handoff: Optional[GuardrailConfirmationHandoff] = None,
        local_agent_id: Optional[str] = None,
        conversation_cleanup: Optional[ConversationTaskCleanup] = None,
    ) -> None:
        self._handler = handler
        # 会话 Task 清理件（照上游 `A2AEnabledServeOrchestrator.resetConversation`）：注入即在重置时清掉
        # 会话名下的父 Task 与影子 Task；未注入时行为与此前相同，对应上游 `DefaultServeOrchestrator`。
        self._conversation_cleanup = conversation_cleanup
        # 确认载荷的受理件（DFX-003 §4.6）：**每个编排器都有**——未注入时自建
        # 「仅剥除」实例（无受理实现），所以剥除无条件、与上游处理器入口无条件
        # `apply` 同形；未启用护栏的部署只是不受理，不是不剥除。
        self._confirmation_handoff = confirmation_handoff or GuardrailConfirmationHandoff()
        # 本地标识显式值（影子任务键、批次端口、审计事件均用它）。`None` 表示
        # 未指定：用的时候才读 `handler.agent_id`——旧入口不传，且读点与抽取前
        # 逐字相同（只在实际发批次调用时才读；FEAT-037 §4.3.2）。托管入口传
        # 注册 ID，与 handler 自身身份解耦。
        self._local_agent_id_explicit = local_agent_id
        # 同一轮委派与别的中断并存时失败帧的正文（见 `MIXED_DELEGATION_INTERRUPTS_CODE`）。
        self._mixed_interrupts_error = mixed_interrupts_error
        # 在途流登记表。编排器**不再自持取消状态**——单一键集合无法表达同会话并发，
        # 后启动的执行会清掉前者的取消标记（Feat-Func-002b §4.3.1）。可注入以便宿主
        # 复用同一张表做关停排水。
        self._streams = streams or ActiveStreamRegistry()
        # 远端委派批次执行器（FEAT-004，端口）。未注入=未配远端编排，收到委派即报可见错误
        # （不静默吞掉——没配却收到委派是装配错误，吞掉会让智能体永远等不到结果）。
        self._batch = batch_runner
        #: 只调度不等待的收尾任务的引用（见 `_schedule_detached`）。
        self._detached: "set[asyncio.Future]" = set()

    @property
    def local_agent_id(self) -> str:
        """本地标识的解析结果（与影子任务键、批次端口用的是同一规则）。"""
        return self._local_agent_id()

    @property
    def conversation_cleanup(self) -> Optional[ConversationTaskCleanup]:
        """注入的会话 Task 清理件（装配判据核它持有的是批次执行件同一个原始存储）；未注入为 None。"""
        return self._conversation_cleanup

    def _local_agent_id(self) -> str:
        """本地标识：显式值优先，未指定时读 handler 身份（读点与抽取前相同，仅在用它的调用路径上发生）。"""
        if self._local_agent_id_explicit is not None:
            return self._local_agent_id_explicit
        return self._handler.agent_id

    @property
    def guardrail_enabled(self) -> bool:
        """护栏是否启用（DFX-003 §4.4）：等于受理件的 `accepting`。

        **它是运行期「护栏是否启用」的唯一来源**：入站执行器与 REST 路由据它决定
        是否绑定审计身份，不另设构造形参（详设 §2.3.1/§4.8.1）。
        """
        return bool(self._confirmation_handoff.accepting)

    @property
    def active_streams(self) -> ActiveStreamRegistry:
        """供关停编排器做排水与全量取消。"""
        return self._streams

    @staticmethod
    def _key(ctx: ServeRequest) -> str:
        """取消与隔离的键 = **会话标识**。

        对标的两条取消通道（标准协议入口取消、生命周期中断）都用会话维度的键，
        无一用任务标识；标准协议入口详设 §4.1 亦明确禁止任务标识优先。
        """
        return ctx.conversation_id or ""

    def _apply_confirmation_handoff(self, ctx: ServeRequest) -> "tuple[ServeRequest, HandoffOutcome]":
        """剥除最后一条用户消息里的确认载荷；受理成功则把确认终局写进续接块。

        纯函数式：不碰存储、不碰协议库，只改这一份请求的两处——最后一条主消息的
        正文与片段、以及续接块里的 `confirmations`。

        **受理结局不改这一轮的走向**：`HandoffOutcome` 是给入站层读的（客户端被告知
        受理与否），编排层只消费 `confirmations` 与清洗后的请求。取消是否补发取消帧
        是编排层自己的判断（§4.6.5），不在这一步。
        """
        result = self._confirmation_handoff.apply(
            text=ctx.last_user_query(),
            parts=_parts_as_mappings(ctx.last_user_parts()),
            is_resume=ctx.is_resume,
            pending=ctx.resume_permission_pending,
        )
        cleaned = _without_confirm_parts(ctx.with_last_message_content(
            content=result.text,
            parts=[_part_from_mapping(part) for part in result.parts],
        ))
        # 写进 metadata 的副本，不动调用方那份。
        metadata = dict(cleaned.metadata)
        block = dict(metadata.get(ServeRequest.RESUME_META_KEY) or {})
        changed = False
        # **续接块的 `user_supplement` 同样封堵**（§4.6.6）：续接轮交给框架的是它，
        # 不是最后一条消息正文——只清正文时，形如确认的 JSON 文本照样被框架当恢复应答消费。
        # 沿革见台账 NAR-0502。
        supplement = block.get("user_supplement")
        if isinstance(supplement, str) and supplement:
            sealed = self._confirmation_handoff.seal_text(supplement)
            if sealed != supplement:
                block["user_supplement"] = sealed
                changed = True
        if result.confirmations:
            # 确认终局经续接块交给处理器（§4.6.5）：处理器在 `_build_resume_inputs` 里
            # 把它翻成框架的定向恢复输入。
            block["confirmations"] = {
                str(key): dict(value) for key, value in result.confirmations.items()
            }
            changed = True
        if not changed:
            return cleaned, result.outcome
        metadata[ServeRequest.RESUME_META_KEY] = block
        return replace(cleaned, metadata=metadata), result.outcome

    async def stream_query(
        self,
        ctx: ServeRequest,
        *,
        on_cooperative_cancel: Optional[Callable[[Optional[InterruptReason]], None]] = None,
        on_response_metadata: Optional[Callable[[dict[str, Any]], None]] = None,
    ) -> AsyncGenerator[QueryChunk, None]:
        """驱动 handler.stream_query，中继 QueryChunk 流；协作式取消即停止消费本流。

        `on_cooperative_cancel` 在本流因协作式取消而收束时回调。注意：`run_batch` 里
        `mark_cancelled` 后返回待输入时会调两次（基线已有行为）。**本层只报告
        事实，不决定处置**——那一轮的状态该落成什么（或不落）属入口层的语义，
        由入口层按各自的对外契约决定。

        **为什么要有这个出参**：协作式取消的收束形态是生成器**正常退出**
        （`_relay` 见到 `handle.cancelled` 即 `break`），入口层的 `finally` 只看到
        「两个失败标志皆假」，会把被关停掐断的在途轮次结算成完成态，与
        `bootstrap/lifespan.py` 排水日志声明的「不写 Task 终态」相反。取消这件事必须在
        收束时可辨认，否则它与「跑完了」在入口层完全同形。

        不用异常表达：`stream_query` 的消费点遍布两个入口与聚合路径，
        改成抛异常会波及全部消费者，而它们中绝大多数与关停无关。沿革见台账 NAR-0503。
        """
        # **确认载荷在一切消费者之前剥除**（DFX-003 §4.6.1）：这一步排在登记流与
        # 续接路由之前，之后没有任何一处再看到 `guardrail_confirm`。非续接请求同样走
        # 这里（`is_resume=False`、待决为空）——只剥除、一律不受理，与上游处理器入口
        # 无条件 `apply` 同形。**每个请求恰好一次**。
        ctx, handoff_outcome = self._apply_confirmation_handoff(ctx)
        # **取消接力**（§4.6.5）：受理结论为取消时，这一轮正常收尾后补发一帧取消，
        # 经入口层的统一分派把 Task 迁到取消终态。取消由受理件记下、不从智能体输出识别。
        # 沿革见台账 NAR-0504。
        cancel_after_turn = handoff_outcome is HandoffOutcome.CANCELLED
        turn_decided = False
        handle = self._streams.register(self._key(ctx))
        # 响应元数据收集盒：本次调用局部，跨轮共享（Feat-Func-001b §4.2）。
        box = _ResponseMetadataBox()
        try:
            # **取／还任务对象包住整个中继循环**（详设 §4.1.1 第 8 步）：一个任务的
            # 多轮（含批次回灌续跑）共用同一个对象，所以它的边界是「本轮流」而不是
            # 「一轮本地执行」。取消落在销毁等待期间时 `complete_task` 抛
            # `CancelledError`，它从内层 `finally` 逸出后**外层 `finally` 照样注销句柄**
            # ——写成同一 `finally` 里的顺序语句会漏注销，关停排水永远等不到零
            # （上游 `9d18ef48` 同形修法）。
            async with contextlib.aclosing(
                self._run_with_task_agent(ctx, handle, _resp_meta_box=box)
            ) as _s_result:
                async for result in _s_result:
                    _note_box_flags(box, result)
                    # **让出之前把取消事实同步反映给报告**。下面 `finally` 里那次报告
                    # 发生在生成器结束之后，而入口层是在 `async for` 循环体内读这个事实
                    # 的——它据「本轮是否已被取消」决定中断锚点落不落，那个判断发生在
                    # 每一帧到达时，收束时才报告等于永远读不到。
                    #
                    # **这里守的是「入口层读到的值」，与帧从哪一处 `yield` 出来无关**：
                    # 取消置位后仍可能有帧到达，例如远端委派屏障未满足时直接产出的中断帧
                    # 不经中继循环的取消判断；本文件其余无守护的 `yield` 也由这一处兜住。
                    #
                    # 重复报告安全：报告件只记「被取消了、理由是什么」，同一理由重复置位
                    # 不改变结果。沿革见台账 NAR-0505。
                    if handle.cancelled and on_cooperative_cancel is not None:
                        on_cooperative_cancel(handle.reason)
                    if result.type in _TURN_DECIDING_TYPES:
                        turn_decided = True
                    yield result
            # 补发条件三项同时满足（照上游 `GuardrailCancelSignal`）：本轮没出现过中断／错误／取消帧
            # （Task 去向已由它决定）、没被协作式取消、流正常收尾（走到这里即帧迭代无异常结束）。
            # 位置在帧迭代之后、收尾处的响应元数据回调与句柄注销之前；同样经 `_note_box_flags`，
            # 盒因此记下取消、收尾不回调响应元数据（T99）。
            if cancel_after_turn and not turn_decided and not handle.cancelled:
                cancel_chunk = QueryChunk.of_cancel(_GUARDRAIL_CANCEL_REASON)
                _note_box_flags(box, cancel_chunk)
                yield cancel_chunk
        except (Exception, asyncio.CancelledError, GeneratorExit):
            # 生成器因异常（含取消）结束：不回调（Feat-Func-001b §4.2），异常照旧上抛。
            # **含 aclose 注入的 GeneratorExit**（镜像评审 262e23ddb 较重项一）：消费者提前关闭时，
            # 若不含这条，box.failed 不置位、finally 仍交出首轮残留且尚未完成调用的元数据。置位后
            # _deliver_response_metadata 因 box.failed 不再回调；GeneratorExit 照旧上抛、不被吞。
            box.failed = True
            raise
        finally:
            # **先报告再注销**：注销后句柄仍可读，但顺序反过来会让人以为
            # 报告读的是注销后的残值。
            # **两种理由都报告，处置交给入口层**——本层只报事实。只报关停一种时，
            # 标准协议入口收不到显式取消的信号：取消端点先落 `CANCELED`，执行侧随后照常补
            # `COMPLETED` 把它覆盖掉，客户端按最后一个事件读到的是「完成」。
            #
            # 两种理由的处置本就不同，但那是**入口层的判断**：
            # 自定义 REST 入口按理由决定落不落终态；标准协议入口两种都不补帧
            # （关停时不补是因为轮次未完成，显式取消时不补是因为取消端点已经落过了）。
            # 沿革见台账 NAR-0506。
            if handle.cancelled and on_cooperative_cancel is not None:
                on_cooperative_cancel(handle.reason)
            # 响应元数据回调（Feat-Func-001b §4.2）：至多一次、在最后一帧之后；
            # 成功且非空才回调，入参为副本。
            try:
                _deliver_response_metadata(box, handle, on_response_metadata)
            finally:
                # 注销必须无条件执行，异常路径同样走到——句柄泄漏会让排水永远等不到零。
                self._streams.unregister(handle)

    def _task_scoped_handler(self) -> Optional[TaskScopedHandler]:
        """处理器是否声明了任务作用域的「取与还」（`TaskScopedHandler`）。

        **按协议探测、不按具体类**：技能中心代理包装过的普通处理器、各类替身都不实现它，
        未配工厂的处理器也不实现——那时取／还都不发生，既有行为逐字不变（判据 F28）。
        """
        handler = self._handler
        return handler if isinstance(handler, TaskScopedHandler) else None

    def _inner_relay(
        self,
        ctx: ServeRequest,
        handle: StreamHandle,
        batch: "tuple[ReadyBatchResume, ...]",
        box: Optional[_ResponseMetadataBox],
    ) -> AsyncGenerator[QueryChunk, None]:
        """一轮任务的中继本体：批次续跑走 `_resume_with_batch`，否则走 `_relay`。

        响应元数据收集盒原样透传（Feat-Func-001b §4.2）；调用方用 `aclosing` 包住，
        使中继生成器在消费方任务里确定收尾（同 `stream_query` 的 W1）。
        """
        if batch:
            return self._resume_with_batch(ctx, batch[0], handle, _resp_meta_box=box)
        return self._relay(ctx, handle, _resp_meta_box=box)

    async def _run_with_task_agent(
        self,
        ctx: ServeRequest,
        handle: StreamHandle,
        *,
        batch: "tuple[ReadyBatchResume, ...]" = (),
        _resp_meta_box: Optional[_ResponseMetadataBox] = None,
    ) -> AsyncIterator[QueryChunk]:
        """包住一轮任务：取任务对象 → 中继执行 → 还任务对象（`task` 为批次续跑形态）。

        **取失败转错误帧、不启动执行**：`TaskAgentRejected` 是结构化拒绝（忙冲突、创建失败、
        卡片标识不符），它的码与可重试位要原样上线；异常逸出会让入口层看到 500 而不是
        FAILED 终态（判据 F25）。

        **还的时候令牌仍是 `None`**：取失败那条路上没有令牌可还，但 `complete_task(None)`
        照样要调一次——协议规定还的调用恒有，处理器按空操作处理；不调会让「取的次数等于
        还的次数」这个不变式在拒绝路径上破掉，而处理器正是靠配对的还来清条目。
        """
        handler = self._task_scoped_handler()
        if handler is None:
            async with contextlib.aclosing(self._inner_relay(ctx, handle, batch, _resp_meta_box)) as _inner:
                async for result in _inner:
                    yield result
            return
        token: Optional[object] = None
        try:
            # **只把「取」这一步的拒绝当拒绝**：`TaskAgentRejected` 的语义是「本轮没有启动」，
            # 它的文案与码都是给「取不到执行对象」用的。异常处理若覆盖整个中继，执行到一半
            # 逸出的同型异常也会被说成「本轮不启动执行」——那时内容帧可能已经发出去了，
            # 文案与事实都对不上。故 try 只包 `prepare_task`，中继的异常照原样上抛。
            try:
                token = await handler.prepare_task(ctx)
            except TaskAgentRejected as rejected:
                _logger.warning(
                    "取任务对象被拒，本轮不启动执行：会话=%s 码=%s 可重试=%s",
                    ctx.conversation_id or "", rejected.code, rejected.retryable,
                )
                yield QueryChunk.of_error(
                    rejected.message,
                    code=rejected.code,
                    numeric_code=rejected.numeric_code,
                    retryable=rejected.retryable,
                )
                return
            if handle.cancelled:
                # **取消落在「取任务对象」这段窗口里：这一轮不进入框架执行**（详设 §4.1.3
                # 第 3 条、判据 F43）。判在这里而不是指望处理器自己停：只置位不通知的取消
                # （`mark_cancelled`，取消端点在落终态前用的就是它）根本到不了处理器，而处理器
                # 的取消事件要到框架调用**之前**才登记——创建窗口里的取消没有任何人接手。
                # 流照常结束、`finally` 照样还对象，入口层在收束时收到协作式取消的报告。
                return
            async with contextlib.aclosing(self._inner_relay(ctx, handle, batch, _resp_meta_box)) as _inner:
                async for result in _inner:
                    yield result
        finally:
            await handler.complete_task(token)

    async def _release_wait_points(
        self, batch: RemoteBatchRunner, ctx: ServeRequest, held_points: Iterable[Any]
    ) -> None:
        """逐个还回本次认领住的远端等待点；执行端口只释放仍是这次认领的那一条。"""
        for held in held_points:
            await batch.release_wait_point(
                parent_task_id=_parent_task_id(ctx),
                agent_id=self._local_agent_id(),
                tool_call_id=held.tool_call_id,
                claim=held.claim_token,
            )

    async def _relay(
        self,
        ctx: ServeRequest,
        handle: StreamHandle,
        *,
        resumed_batch: tuple[str, ...] = (),
        _resp_meta_box: Optional[_ResponseMetadataBox] = None,
    ) -> AsyncGenerator[QueryChunk, None]:
        """中继一轮 handler 流；遇远端委派则拦截、跑批次、单次回灌后**续跑下一轮**。

        委派不上线给客户端（FEAT-004 §4.2）——它是 runtime 内部的编排事实，
        客户端看到的仍是 Agent 的内容/中断/错误——委派本身不上线。（远端成员的业务输出
        另有 `remote_agent_output` 类型承载，其转发链路已接线（remote_agent_output 已出现在最终 artifacts），见 ISSUE-LEDGER 的 E1b。）

        参数 resumed_batch：本轮是以批次结果续跑本地智能体时，该批次全部成员的委托关联键；
        其余情形为空。本地智能体这一轮正常结束后据它删批次影子（见下方 `complete_resume` 处）。
        """
        pending: list = []
        # 本轮本地智能体流里有没有出现委派之外的中断（端侧工具、用户交互、部署方审批）：
        # 与委派同在一轮即按不支持的混合中断失败，见下方处置委派之前那一段。
        other_interrupt_seen = False
        #: 装配了批次执行器时扣住的委派之外的中断，本轮流结束后再定放出还是丢弃。
        held_interrupts: list[QueryChunk] = []
        #: 本轮本地智能体流里出过错误帧：扣住的中断不再放出（上游 `onError` 置 `callbackFailed`、不转发 holder）。
        error_seen = False
        #: 本轮本地智能体流里出过取消帧：扣住的中断同样不再放出（Feat-DFX-003b §4.2.5 第 16 行）。
        #:
        #: 与 `error_seen` 的差别：错误帧**本身**由入口层换成失败终态、取消帧**照常向下游放行**——
        #: 处置在入口层（Task 迁取消终态、取消帧不投影），本层只负责别把已取消的交互
        #: 当提问交出去。交出去之后客户端会去回答一个已取消的交互，而那个等待点不会再被续接。
        cancel_seen = False
        resp_meta_failed = False
        # **续接先续远端等待点，再续本地智能体**（上游 L2 `Feat-Func-008` §1.2（能力对齐矩阵）「同 Task 续接」行：
        # 「Runtime 必须先恢复原本地或远端等待链」；上游 `A2AEnabledServeOrchestrator` 的
        # `tryResumePending` 先于 `runAgentAndCaptureInterrupt`）。
        #
        # 命中远端等待点时本轮**不先调本地智能体**：客户端这句补充是回答远端的，
        # 先交给本地智能体，它会被当成远端结果回灌给挂起的委派工具，
        # 而远端原 Task 永远停在要求输入态。远端落定后，下面的批次流程照常回灌、续本地智能体。
        continuation = await self._remote_continuation(ctx)
        if isinstance(continuation, RemoteContinuationRejected):
            # **有远端等待点却不能续发：报错，不交本地智能体**（`CL-2a45c69a3c42`：
            # 恢复上下文不可用、远端续接失败等运行时事实必须映射为可区分的错误表面，MUST）。交给本地智能体，这句补充会被当成远端结果回灌给挂起的
            # 委派工具——正是续接要消除的那种静默。码写进正文，见 `RemoteContinuationRejected.text`。
            yield QueryChunk.of_error(continuation.text, code=continuation.code)
            return
        if isinstance(continuation, ReadyBatchResume):
            # **批次成员已全部落定、影子还在：以快照里同一份结果重新恢复本地智能体，不调远端**
            # （上游 `tryResumePending` → `resume` → `resumeReadyBatch` → `streamBatchResolution` 以
            # `buildBatchResumeRequest` 恢复 Core；权威 L2 `Feat-Func-019`：Core 报错时保留快照，
            # 后续「使用该快照中的同一 `batchId` 和结果集合重新执行 Core resume，不重新调用已完成的远端成员」）。
            # 回灌映射的键与续轮补齐同批结果同一规则；续跑正常结束后照常删影子（下方 `complete_resume` 处）。
            async with contextlib.aclosing(self._resume_with_batch(ctx, continuation, handle, _resp_meta_box=_resp_meta_box)) as _s_result:
                async for result in _s_result:
                    yield result
            return
        if continuation is not None:
            pending.extend(continuation)
        else:
            # 一轮处理器流开始：清空收集盒（Feat-Func-001b §4.2）——续跑轮只取续跑轮的值。
            if _resp_meta_box is not None:
                _resp_meta_box.clear()
            _handler_stream = self._handler.stream_query(ctx)
            async with _closing_if_possible(_handler_stream):
                async for result in _handler_stream:
                    if handle.cancelled:
                        break  # 停止消费本流；底层的停止由中断通知契约尽力达成（FEAT-002 §4.3）
                    if result.is_response_metadata:
                        # **编排层拦截尾帧（Feat-Func-001b §4.2）**：只入收集盒、永不交出；
                        # 识别以载荷类型为准（框架原生事件构造不出 `ResponseMetadataPayload`），
                        # 不论调用方是否传了回调都拦。
                        # **取值也在这个保护块里**（镜像评审 3351d38e9 严重项一）：
                        # `result.response_metadata` 属性内部对 `payload.metadata` 递归复制（`response_metadata_plain_copy`），
                        # 宿主顶层映射的 `__iter__`／`keys()` 一抛错就绕过了下面的错误帧转换——
                        # 异常直接逸出编排层（`SendMessage` 因此回 `-32603`、`query` 把宿主原文
                        # 抛给调用方）。写在 `try` 外是上一批整改留下的位置：那条只管了校验。
                        try:
                            meta = result.response_metadata
                            # 校验点在编排层接收尾帧处，所有处理器共用一次（详设 §4.2）。
                            # 校验不过产错误帧，不入收集盒，后续不回调。
                            # 空尾帧不校验、不入盒（与既有一致）。
                            # **先判形态，再校验原值**：先 `dict(meta)` 会把非映射
                            # （`[['k', 1]]`）转成合法映射而放行，`if meta` 会把假值
                            # （`[]`、`False`、空串）直接跳过——提供者给了错东西，请求却成功。
                            # `None` 表示没有元数据（不是缺陷）；任何不是 `Mapping` 的值
                            # 按提供者缺陷使请求失败，文案统一带「响应元数据提供者：」前缀。
                            # 沿革见台账 NAR-0507。
                            _bad_meta_type = ""
                            if meta is None:
                                _validated = None
                            elif not isinstance(meta, Mapping):
                                _validated = None
                                _bad_meta_type = type(meta).__name__
                            else:
                                _validated = validate_response_metadata(meta)
                        except ResponseMetadataRuleViolation as _vm_err:
                            # **规则违规**：错误文案以「响应元数据提供者：」开头，后接
                            # 校验器给的违规描述与违反位置（不含元数据的值）——与处理器
                            # 那一处同一规则（详设 §8「所有入口」），自定义处理器交出的
                            # 尾帧走这里。校验器给的串本身不带前缀，此处补上、不双前缀。
                            error_seen = True
                            resp_meta_failed = True
                            if _resp_meta_box is not None:
                                _resp_meta_box.error_seen = True
                            _logger.warning(
                                "响应元数据校验失败，产错误帧：%s", _vm_err,
                            )
                            yield QueryChunk.of_error(
                                f"响应元数据提供者：{str(_vm_err)}"
                            )
                        except Exception as _host_err:  # noqa: BLE001
                            # **遍历宿主对象时宿主自己抛错**（详设案例 57，与处理器里的
                            # g6 同一类，落点在编排层）：取值那一步与 `dict(meta)`、校验遍历
                            # 都会调宿主的 `keys()`／`items()`／`__iter__`，那里抛出的原文
                            # （内部地址、凭据）不得随失败消息外发——对外文案的四个来源
                            # （本流的错误帧、`query` 抛的 `ExecutionFailed`、A2A 执行器的
                            # FAILED 事件、协议库兜底的 `-32603`）都不取宿主原文。
                            # 原文带 `exc_info` 进服务端日志。
                            error_seen = True
                            resp_meta_failed = True
                            if _resp_meta_box is not None:
                                _resp_meta_box.error_seen = True
                            _logger.error(
                                "响应元数据提供者：取值异常", exc_info=_host_err,
                            )
                            yield QueryChunk.of_error("响应元数据提供者：取值异常")
                        else:
                            if _bad_meta_type:
                                # 提供者缺陷（不是规则违规）：固定文案、不带宿主给的值，
                                # 类型名进文案足以定位，值本身不外发。
                                error_seen = True
                                resp_meta_failed = True
                                if _resp_meta_box is not None:
                                    _resp_meta_box.error_seen = True
                                _logger.warning(
                                    "响应元数据提供者：尾帧不是映射，实得 %s",
                                    _bad_meta_type,
                                )
                                yield QueryChunk.of_error(
                                    f"响应元数据提供者：期望映射，实得 {_bad_meta_type}"
                                )
                            elif _validated and _resp_meta_box is not None:
                                _resp_meta_box.metadata = _validated
                        continue
                    delegation = result.delegation
                    if delegation is not None:
                        pending.append(delegation)
                        continue  # 拦下，不投影给客户端
                    if result.type == QueryChunk.TYPE_INTERRUPT:
                        other_interrupt_seen = True
                        if self._batch is not None:
                            # **装配了批次执行器时，委派之外的中断扣到本轮流结束再定**：
                            # 照上游 `A2AEnabledServeOrchestrator.runAgentAndCaptureInterrupt`
                            # 用 `interruptHolder` 扣住一轮的中断、由 `handleInterrupt` 决定
                            # 转发、派发还是失败。当场转出时，逐帧转发的入口（自定义 REST）在
                            # 混合的一轮里先把中断交给了客户端：客户端照提示回答后，从未派发的
                            # 远端委派会以这句回答作远端结果回灌。标准 A2A 执行器本来就把中断
                            # 收齐到流结束，扣住对它不改任何读数。沿革见台账 NAR-0508。
                            held_interrupts.append(result)
                            continue
                    if result.type == QueryChunk.TYPE_ERROR:
                        error_seen = True
                    if result.type == QueryChunk.TYPE_CANCEL:
                        # 取消帧**照常放行**（入口层据它迁终态），只是扣住的中断不再放出。
                        cancel_seen = True
                    yield result
            # **`cancel_seen` 与 `handle.cancelled` 都要看**：两者是两个不同的取消源——前者是
            # 执行方在流里产的取消帧（本特性新引入），后者是编排层被 `cancel_active` 置位的句柄。
            # 阻塞路径先 drain 完整条流再逐帧处置，`cancel_active` 要到入口层之后才执行：
            # 只判后者时，续跑轮遇取消帧会照常调 `complete_resume` 删掉批次影子，
            # 而这一轮的真意是「被取消、不删」（上游 `abortResume`）。
            # 元数据管线失败同样不算完成（Feat-Func-001b：失败不派发新委派）。
            resumed_to_the_end = (
                resumed_batch
                and not handle.cancelled
                and not cancel_seen
                and not error_seen
                and not resp_meta_failed
            )
            if resumed_to_the_end and self._batch is not None:
                # 续跑那一轮出过错误帧（处理器把框架异常翻成带内错误帧、不上抛）不算完成，
                # 影子保留，照上游对错误帧走 `onError` → `abortResume`。
                # **本地智能体以批次结果续跑完成：删批次影子**（上游 `A2AEnabledServeOrchestrator`
                # 在续跑流的 `onComplete` 里调 `completeResume`）。结束于终答或结束于本地智能体自己的
                # 又一次中断都算；被取消时不删（上游 `abortResume`），抛错时走不到这里。
                # **放在处置新委派之前**：续跑若又产生委派，下面跑的是下一个批次，它的影子不能被删。
                # 不删的后果：迟到的「要求输入」回调把失败或超时的成员改回等输入，
                # 下一次对本地中断的续接被路由到远端。沿革见台账 NAR-0509。
                await self._batch.complete_resume(
                    parent_task_id=_parent_task_id(ctx),
                    agent_id=self._local_agent_id(),
                    tool_call_ids=resumed_batch,
                )

        # **取消帧与句柄取消同等对待**：本轮已见取消帧即不再处置新委派。阻塞路径上
        # `handle.cancelled` 要到入口层执行 `_perform_cancel` 才置位，而那时本循环早已跑完；
        # 只判句柄会让两条入口分叉——流式入口见帧即停（走不到这里），阻塞入口却照常派发。
        # 元数据管线失败不派发、普通错误帧仍派发（test_rest_error_then_delegation 钉住后一条）。
        turn_stopped = handle.cancelled or cancel_seen or resp_meta_failed
        if not pending or turn_stopped:
            # 本轮没有委派（或已被取消）：扣住的中断按原次序放出，排在本轮非中断帧之后（上游同：
            # 非中断帧即时转发，中断最后由 `handleInterrupt` 发出）。本轮出过错误帧、或本地智能体流抛错
            # （走不到这里）时不放出：上游 `runAgentAndCaptureInterrupt` 在 `onError` 里置 `callbackFailed`，
            # 被扣住的中断不再转发，消费方只见失败。
            for held_interrupt in () if (error_seen or cancel_seen) else held_interrupts:
                yield held_interrupt
            if continuation is not None and self._batch is not None:
                # **占住了等待点却没有续发：还回去**。远端没收到补充、本地智能体也没被恢复，
                # 不还回，这个等待点此后恒被判「已被另一条续接推进」（`CL-c9a64a25cfd9`）。
                # 定向续轮一次占住多个成员，逐个还回；它们共用同一个认领标记。
                await self._release_wait_points(self._batch, ctx, continuation)
            return
        if self._batch is None:
            # 装配错误可见化：收到委派却没配协调器，不静默丢弃（丢弃会让 Agent 永远等不到结果）。
            _logger.error(
                "收到远端委派但未装配批次执行器：%d 个委派无法执行", len(pending)
            )
            yield QueryChunk.of_error(
                "远端编排未装配", code="REMOTE_ORCHESTRATION_NOT_CONFIGURED"
            )
            return
        if other_interrupt_seen:
            # **同一轮委派与别的中断并存 → 本轮失败，不派发远端、不续跑本地智能体**：照上游
            # `A2AEnabledServeOrchestrator.handleInterrupt`——一轮的中断收齐后，不全是远端委派、
            # 其中却有远端委派（`hasRemoteDelegateItem`），即以「CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED」
            # 接一段说明文字交 `onError`，A2A 执行件经 `failAndDrain` 落失败终态。判定放在缺标识检查
            # 之前：上游混合的一轮不进批次映射，缺标识只在全是委派时才由批次映射判出。未装配批次
            # 执行器的编排器照旧先报装配错误（上游没有这一支，行为不变）。权威详设 FEAT-009
            # §2.3.4（Task 等待投影）：端侧工具的一轮混入远端委派时按不支持的混合中断失败，
            # 不能静默过滤。本帧正文是构造时注入的整句，未注入时只有错误码
            # （`MIXED_DELEGATION_INTERRUPTS_CODE`）。
            #
            # 放行的后果：远端照常派发、回灌后本地智能体续跑，框架对仍待决的端侧工具调用
            # 再中断一次，入站层把两次内部轮次的中断合成一个等待点，同一调用标识出现两次，
            # 客户端交回结果时续接被拒。
            #
            # 别的中断帧在上面已被扣住、这里丢弃：消费方只见到本帧，任一入口都结算为失败，
            # 不会先把中断交给客户端（见上面扣住中断那段说明）。沿革见台账 NAR-0510。
            _logger.warning(
                "同一轮委派与别的中断并存，按不支持的混合中断失败：%d 个委派未派发", len(pending)
            )
            yield QueryChunk.of_error(self._mixed_interrupts_error)
            return
        correlation_error = _correlation_error(pending)
        if correlation_error:
            # **缺工具调用标识或标识重复的委派整批拒绝、不发任何远端调用，父任务落失败**：照上游
            # `RemoteInvocationBatchMapper.parse`（空白 `toolCallId` 抛 `CORE_INTERRUPT_CORRELATION_MISSING`，
            # 重复抛 `CORE_INTERRUPT_CORRELATION_CONFLICT: <标识>`，不建批次），经 `A2AEnabledServeOrchestrator`
            # 的 `handleInterrupt` 交 `onError`，执行件以异常原文加兜底码落失败——本帧不带码。
            # 放行空标识的后果：回灌只能按空键交回，框架按空标识取不到值，每次续接都再委派一次；
            # 放行重复标识的后果：两次都发往远端，回灌表按标识作键，后一个结果把前一个顶掉（待修清单 N59）。
            _logger.warning(
                "委派的工具调用标识缺失或重复，整批拒绝：%d 个委派（%s）", len(pending), correlation_error
            )
            yield QueryChunk.of_error(correlation_error)
            return

        # 三个标识各有用途，不可省：
        #   父会话标识 —— 单成员与多成员都按「父会话-sub-目标标识」派生远端会话，
        #     同一父会话内指向同一目标的成员共用派生值（见 member_context_id）；
        #   父任务标识 + 智能体标识 —— 定位承载批次快照的影子任务，使批次标识跨轮保持
        #     （Feat-Func-004b §5.1）。批次标识用于快照与续轮关联，不参与远端会话标识派生。
        # 本节点的入站层级路径：**长度即当前调用深度**，路径本身要随南向报文传下去
        # （Feat-Func-004b §6.3.1.1）。取不到按首跳处理——纯本版部署下无人写入（§13 已登记），
        # 首跳本来也没有父路径，两者都不该让调用失败。
        parent_path = ctx.sub_task_path
        pending = [replace(d, parent_path=parent_path) for d in pending]
        # ── 成员中间输出的转发通道（FEAT-004；上游 `RemoteInvocationBatchCoordinator.java`
        # 的 `replayEarlyCallbacks` 的 `memberOutputObserver`、存量 `remote_agent_handler.py`
        # 的 `_run_one_workflow` 的逐帧上抛）──
        #
        # **三条约束写死在这里**，对应 `adapters/outbound/interruptible.py` 记录的
        # 两类失败：
        #
        # 1. 入队用 `put_nowait`、队列不设上限——生产者永不阻塞在入队。
        #    否则消费方关闭时泵还阻塞在入队，形成死锁。
        # 2. 批次仍在**本协程起的任务**上跑，不把取值搬到另一个上下文——
        #    令牌创建于另一个上下文会让整条执行链失败。
        # 3. 收尾只做 `task.cancel()`，它是同步的——生成器被关闭时不能再 `await`。
        # 沿革见台账 NAR-0511。
        outputs: "asyncio.Queue[QueryChunk]" = asyncio.Queue()

        # 收到过发起边界帧的成员。**「已发起」不能靠 pending 推断**——
        # 深度超限与预算超限的成员根本没被发起，存量对它们一帧不发。
        #
        # **它是每请求的局部量，不是跨请求状态**：本方法是异步生成器，每次调用各有一份，
        # 随本轮执行结束即回收；副本间不共享、也无需共享，故不存在「换个副本就查不到」
        # 这个失效形态。依据是根设计 L2-overview.md 的 §8.1（实例亲和裁定）：事件队列、
        # 流取消句柄、临时连接表均为进程内运行态、**不得外置**，同会话续接靠 sticky routing；
        # 本表与那三样同类，绑在这一次执行上、随它生灭。
        #
        # **不引原则表述本身**：引一条原则来豁免这条原则是自指，门禁会拦。
        # 沿革见台账 NAR-0512。
        started: set[str] = set()

        def _forward(delegation: RemoteDelegation, chunk: QueryChunk) -> None:
            # **整帧带过去，不只带正文**：远端帧的事件名、其余载荷与插件位已在
            # `adapters/outbound/remote/client.py` 解析出来，只传 `chunk.content` 时，自定义 REST
            # 出口的内层事件名恒落到兜底值 `thought`、`data` 恒空，与存量逐帧转发原始帧的形态
            # 每一帧都不同。路径同理：存量是「父路径 + 本跳标识」，只带本跳会让层级信息在出口处
            # 丢一半。沿革见台账 NAR-0513。
            frame = _remote_frame_of(chunk)
            # **只据事件名记账，不产出对外键集**。
            #
            # `node_start` 这个事件名是端口契约层面的约定
            # （`agent_runtime/ports/remote_batch.py` 的必须保证清单第五条写明用
            # `QueryChunk.of_event("node_start", …)` 构造），本层据它判「谁真的被发起」；
            # 而 `{"event": …, "entity_name": …}` 那套**键集**是对外 wire 形态，
            # 归一在适配层（`agent_runtime/adapters/inbound/rest/projection.py`
            # 的 `normalize_boundary_frame`），对外形态的字面量不进 application 层。
            # 沿革见台账 NAR-0514。
            if frame.get("type") == "node_start":
                started.add(delegation.tool_call_id)
            outputs.put_nowait(
                QueryChunk.of_remote_agent_output(
                    chunk.content,
                    batch_id=ctx.task_id,
                    tool_call_id=delegation.tool_call_id,
                    target=delegation.agent_id,
                    source=frame,
                    sub_task_path=delegation.sub_task_path,
                    # **FEAT-027 的生产者标签跟着帧走**：成员帧上的标签由投射轨贴，
                    # 本层重建对外帧时不带上就在这一跳丢掉——对外表现是
                    # 「帧到了，只是看不出是哪个下游产的」。
                    agent_event=(chunk.data or {}).get("agentEvent"),
                    artifact_id=str((chunk.data or {}).get("artifactId", "") or ""),
                )
            )

        # **生命周期帧：每个成员一个 `node_start`，落定后一个 `node_end`**。
        #
        # 存量对子智能体族发这两个边界事件，共 13 个产出点分属 `remote_agent_handler.py` 的
        # `_run_one_workflow` 与 `_run_one_sub_agent` 两个函数（各一个 `node_start`，`node_end`
        # 分别有 6 种与 5 种落态）；集成方依赖 `node_end` 判子智能体是否收敛。
        #
        # **两个边界各在一处产出，不在同一层**：
        #
        # - `node_start` 由**执行件**发（`adapters/outbound/remote/batch_runner.py` 的
        #   `_lifecycle_start_chunk`，经 `on_member_output` 送来）。只有它知道谁**真正被发起**
        #   ——深度与预算超限的成员根本走不到那一行，存量对它们一帧不发。
        #   该义务已写进 `ports/remote_batch.py` 的必须保证清单第五条。
        # - `node_end` 由**本层**发：它要的是落定后的成员结果，那正是 `run_batch` 的返回值。
        #
        # 按真实发起记账（见 `started`），不对全部 pending 发 `node_start`。
        # 沿革见台账 NAR-0515。
        batch_task = asyncio.ensure_future(self._batch.run_batch(
            pending,
            parent_context_id=ctx.conversation_id,
            parent_task_id=_parent_task_id(ctx),
            # 原请求随批次存进影子，推送回调触发的自动续跑据它恢复身份、流式标记与消息（待修清单 N134）。
            parent_request=ctx,
            # **本轮的链路标识，不是首跳那个**（需求九）。存量把它从会话快照里取
            # （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
            # remote_agent_handler.py` 的 `_drive_sub_agent`：`cached.get("trace_id", "")`），
            # 而快照只在首跳写一次——于是续轮南向带的是首轮的值，
            # 下游按它记的日志与本轮日志串不起来。这里取本次执行请求上的那一个。
            parent_trace_id=str(ctx.metadata.get("trace_id") or ""),
            # **直接取，不做属性探测**：`agent_id` 是端口 `ports/handler.py` 声明的数据成员，
            # 装配期的 `require()` 已校验处理器提供了它。用 `getattr` 探测时落空即静默取空串，
            # 而这个值是影子任务的定位键之一：**它一变，批次快照就找不回来，且无任何信号**。
            # 沿革见台账 NAR-0516。
            agent_id=self._local_agent_id(),
            call_depth=len(parent_path),
            on_member_output=_forward,
            # **本轮的在途流句柄即协作式取消标志**：它已被上面的消费循环用作
            # 「停止消费本流」的判据（`handle.cancelled`）。批次这一段不看它时，取消发生在
            # 批次执行期的远端成员会照跑到完并各自归结为**完成**，而存量在同一情形报
            # `status=cancelled`。
            #
            # 传的是同一个句柄对象，不是它的当前取值：取值在传参那一刻恒为假，
            # 传取值等于把「取消发生在批次开始之后」这一整类情形排除在外，
            # 而那恰是唯一需要它的情形。沿革见台账 NAR-0517。
            cancel_signal=handle,
        ))
        try:
            while True:
                drain = asyncio.ensure_future(outputs.get())
                done, _ = await asyncio.wait(
                    {batch_task, drain}, return_when=asyncio.FIRST_COMPLETED
                )
                if drain in done:
                    yield drain.result()
                    continue
                drain.cancel()  # 批次先结束：取消这次等待，转去排空剩余的帧
                break
            while not outputs.empty():
                yield outputs.get_nowait()
            outcomes = batch_task.result()
            # 落定即发收敛边界——**每个成员都发，含跳过与失败**：
            # 存量的 5 种 `node_end` 落态覆盖的正是这些，只发成功的等于让集成方
            # 在失败成员上永远等不到收敛信号。
            #
            # **成员失败与批次异常是两回事**：前者在这里照发（`outcome` 带 `failed`
            # 或 `skipped`），后者（`batch_task.result()` 自身抛出）不发——那时整条流
            # 以错误终态结束，客户端收到的是失败帧而不是「某个成员收敛了」。
            # 帧序因此恒为：**每个被发起的成员**一个 `node_start` → 过程输出 →
            # 一个 `node_end`，前者由执行件经队列送来、后者在此直接产出，
            # 两条路不会交错（队列在此之前已排空）。
            # **未被发起的成员两头都没有**（深度超限，存量对它们零帧）。
            #
            # **按「真的被发起过」判，不按落态判**：队列已满与排队超时的成员落态是失败
            # （过载，照上游），却从没被发起、没有 `node_start`。只按落态判，
            # 它们会各得一个没有开头的 `node_end`——存量对超限项一帧不发，上游这一族帧没有。
            # 与下方批次异常那条路用同一个判据。
            for delegation in pending:
                if delegation.tool_call_id not in started:
                    continue
                end_frame = _lifecycle_end_frame(outcomes.get(delegation.tool_call_id))
                if end_frame is not None:
                    yield _lifecycle_chunk(ctx, delegation, end_frame)
        except Exception as exc:
            # **批次整体异常时也发收敛边界**——存量对每个已发起的成员各发一个
            # `node_end status=failed`（`remote_agent_handler.py` 的 `_drive_workflow_va`
            # 在每个成员自己的执行函数里，故批次层面的异常同样落到每个成员上）。
            # 不发时，靠 `node_end` 判子智能体是否收敛的集成方会一直等下去。
            # 发完再把异常抛出去，本轮仍以失败终态结束。沿革见台账 NAR-0518。
            for delegation in pending:
                if delegation.tool_call_id not in started:
                    continue  # 从未发起过的成员不发收敛边界——它没有可收敛的东西
                # **走与正常落定同一条构造**，不在此处手写对外取值：载荷是领域落态，
                # 存量 wire 取值（键名、落态、情境键）由适配层投射；存量该位是异常原文。
                # 沿革见台账 NAR-0519。
                aborted = _lifecycle_end_frame(
                    MemberOutcome(
                        tool_call_id=delegation.tool_call_id,
                        outcome=OUTCOME_FAILED,
                        content=str(exc),
                    )
                )
                if aborted is not None:
                    yield _lifecycle_chunk(ctx, delegation, aborted)
            raise
        finally:
            # 父流被提前关闭时批次仍在跑——取消它。**同步调用**，
            # 生成器关闭时无法再 `await`（见上方第 3 条）。
            if not batch_task.done():
                batch_task.cancel()
                # **批次任务可能还没被调度就被取消**：那时执行端口自己的收尾
                # （`run_batch` 结束时释放续轮认领）一行都没跑到，这个等待点在本进程里就永远被判
                # 「已被另一条续接推进」。这里补一次还回；执行端口只释放仍是本次认领的那一条，
                # 已经释放过或已被别的续接认领时是空操作。定向续轮一次占住的多个成员共用一条认领，
                # 逐个还回时第一个即释放整条，其余为空操作。
                # 生成器正在关闭、不能 `await`，故只调度不等待。
                for held in continuation or ():
                    _schedule_detached(self._batch.release_wait_point(
                        parent_task_id=_parent_task_id(ctx),
                        agent_id=self._local_agent_id(),
                        tool_call_id=held.tool_call_id,
                        claim=held.claim_token,
                    ), f"还回远端等待点 {held.tool_call_id}", self._detached)
        # **定向续轮只回应了部分成员时，屏障看整个批次**：本轮只重跑了被定向的成员，
        # 同批其余成员仍在等输入，由执行端口从快照还原、随委派带来。只看本轮的结果，屏障会判
        # 「全部落定」，本地智能体就以半个批次被恢复（上游 `resolveSettledBatch` 按整个批次判
        # 有没有成员在等输入；上游 L2 `Feat-Func-019` §6.3 第 6 条：只命中 B 时 C 保持 `INPUT_REQUIRED`）。
        # 暴露顺序：本轮重跑后仍等输入的成员在前（按定向顺序），其余在后（按快照条目顺序）；
        # 上游按成员原始序号排——本仓快照不存序号。
        settlement = dict(outcomes)
        for waiting_sibling in (continuation[0].waiting_siblings if continuation else ()):
            settlement.setdefault(
                waiting_sibling.tool_call_id,
                MemberOutcome(
                    tool_call_id=waiting_sibling.tool_call_id,
                    outcome=OUTCOME_PENDING_INPUT,
                    content=waiting_sibling.prompt or DEFAULT_INPUT_PROMPT,
                ),
            )
        if not RemoteBatchSettlement.barrier_satisfied(settlement):
            # 屏障未满足：有成员在等客户端输入 → 父 Task 挂起并**并列**暴露全部 pending
            # member（§4.4），不带半个批次去恢复 core。
            #
            # **一个批次只出一帧，中断值照上游 `publicInterrupt`**：客户端据 `toolCallId` 定向
            # 回答，单个成员时同样是这个信封。信封本身照上游不带锚点键；入口判续接用的锚点由
            # 领域层 `recovery_point_of` 从信封读出（最后一个等输入成员），帧上的 `interaction_id`
            # 是同一个值。续接找等输入成员仍靠批次快照（`waiting_member`）。沿革见台账 NAR-0520。
            waiting = RemoteBatchSettlement.pending_members(settlement)
            tool_names = {
                sibling.tool_call_id: sibling.tool_name
                for sibling in (continuation[0].waiting_siblings if continuation else ())
            }
            tool_names.update({d.tool_call_id: d.tool_name for d in pending})
            envelope = RemoteBatchSettlement.public_interrupt(waiting, tool_names)
            # 帧上的锚点取最后一个等输入成员：逐帧转发的入口（自定义 REST 不接任务存储的一支）据它判
            # 下一条消息是续接；接了存储的入口从中断键读回同一个值（`recovery_point_of` 认这个信封）。
            yield QueryChunk.of_interrupt(
                content=envelope["message"], interaction_id=waiting[-1].tool_call_id,
                public_interrupt=envelope,
            )
            return

        if handle.cancelled:
            # **批次落定时本流已被取消：不以批次结果恢复本地智能体**（镜像评审 8e45b1788 第 2 条）。
            # 照上游 `A2AEnabledServeOrchestrator.streamQuery`：`handleInterrupt` 交回续跑请求后，
            # 循环条件 `!handle.isCancelled() && !observer.isCancelled()` 不成立即退出、不再调 Core，
            # `finally` 里 `abortResume` 只释放认领、影子保留。此处同形：各成员的落态与回灌值已由
            # 执行端口写进快照（取消态为结构化失败，见 `MemberOutcome.to_backfill_value`），
            # 下一次续接经 `ReadyBatchResume` 以同一份结果恢复本地智能体。照常续跑会把取消态
            # 成员的原因文本当作远端答复回灌给本地智能体。沿革见台账 NAR-0521。
            return
        backfill = RemoteBatchSettlement.build_backfill(outcomes, pending)
        if continuation:
            # **续轮补齐整个批次**：本轮只重跑了被续发的成员，同批其他成员在首轮已落定，
            # 结果由执行端口从批次快照还原、随委派带来（同一次认领的各委派带的是同一份）。不补齐，
            # 本地智能体只拿到半个批次、已完成成员的结果丢失（上游 `RemoteInvocationBatchMapper` 的
            # `resolution` 遍历全部成员组结果）。
            for sibling in continuation[0].batch_siblings:
                backfill.setdefault(sibling.node_id or sibling.tool_call_id, sibling.value)
        # 批次回灌的响应元数据：本轮落定的完成成员加更早轮次的已落定同伴（Feat-Func-001b §4.5.1，用例 45）。
        # `keyed_results` 照旧只含回灌值；元数据不进 `metadata`、`_resume` 载荷或回灌值。
        remote_meta = RemoteBatchSettlement.build_response_metadata(
            settlement, continuation[0].batch_siblings if continuation else ()
        )
        resume_request = ctx.for_resume(keyed_results=backfill, remote_response_metadata=remote_meta)  # 单次回灌恢复 core
        # 这个批次的全部成员：本轮跑的，加续轮从快照还原的同批已落定成员。
        members = tuple(d.tool_call_id for d in pending) + tuple(
            sibling.tool_call_id for sibling in (continuation[0].batch_siblings if continuation else ())
        )
        async with contextlib.aclosing(self._relay(resume_request, handle, resumed_batch=members, _resp_meta_box=_resp_meta_box)) as _s_result:
            async for result in _s_result:
                yield result

    def _resume_with_batch(
        self,
        ctx: ServeRequest,
        ready: ReadyBatchResume,
        handle: StreamHandle,
        *,
        _resp_meta_box: Optional[_ResponseMetadataBox] = None,
    ) -> AsyncGenerator[QueryChunk, None]:
        """以已全部落定的批次结果恢复本地智能体：回灌映射的键与续轮补齐同批结果同一规则，续跑正常结束后删影子。"""
        backfill = {settled.node_id or settled.tool_call_id: settled.value for settled in ready.results}
        # 就绪批次全部成员早已落定：元数据从快照的已落定同伴读出（Feat-Func-001b §4.5.1，用例 34）。
        remote_meta = RemoteBatchSettlement.build_response_metadata({}, ready.results)
        return self._relay(
            ctx.for_resume(keyed_results=backfill, remote_response_metadata=remote_meta),
            handle,
            resumed_batch=ready.tool_call_ids,
            _resp_meta_box=_resp_meta_box,
        )

    async def claim_ready_batch(self, ctx: ServeRequest) -> Optional[ReadyBatchResume]:
        """推送回调触发的自动续跑入口的第一步：这个父任务有没有已全部落定、可以恢复本地智能体的批次（待修清单 N62）。

        有即返回它，调用方随后以 `resume_ready_batch` 恢复本地智能体；没有（影子已被删掉——首轮、客户端续接或
        续轮已经以批次结果恢复过本地智能体——，或还有成员在等输入）返回 `None`，调用方什么都不做、不产任何帧。
        照上游 `A2ATaskContinuation` 重入父任务后经 `tryResumePending` → `resumeReadyBatch` 以批次结果恢复 Core。

        **防重复恢复靠三件事，不另设标记**：自动续跑与客户端续接经协议库同一个在途任务对象按到达先后串行执行
        （见 `A2ATaskContinuation`）；执行时以最新的任务状态判父任务是否仍在要求输入；以批次结果恢复本地智能体
        正常结束即删影子（`complete_resume`），之后这里答 `None`。上游在影子已删、或有成员在等输入时仍照常跑
        （前者以续跑请求带着的原请求消息再跑本地智能体一轮，后者以原请求消息续发等输入的成员），本仓不跑。
        """
        if self._batch is None or not _parent_task_id(ctx):
            return None
        try:
            verdict = await self._batch.waiting_member(
                parent_task_id=_parent_task_id(ctx), agent_id=self._local_agent_id(), tool_call_id="",
            )
        except Exception:  # noqa: BLE001  读快照失败：不续跑，影子留着、等客户端再发一轮
            _logger.error("自动续跑读批次快照失败，不续跑：父任务=%s", _parent_task_id(ctx), exc_info=True)
            return None
        if isinstance(verdict, tuple):
            # 有成员在等输入：不是自动续跑该推进的（那要客户端的输入）。执行端口已为它登记了认领，还回去。
            await self._release_wait_points(self._batch, ctx, verdict)
            return None
        return verdict if isinstance(verdict, ReadyBatchResume) else None

    async def resume_ready_batch(
        self,
        ctx: ServeRequest,
        ready: ReadyBatchResume,
        *,
        on_cooperative_cancel: Optional[Callable[[Optional[InterruptReason]], None]] = None,
        on_response_metadata: Optional[Callable[[dict[str, Any]], None]] = None,
    ) -> AsyncIterator[QueryChunk]:
        """以 `claim_ready_batch` 拿到的批次结果恢复本地智能体（推送回调触发的自动续跑，待修清单 N62）。

        与客户端续接拿到 `ReadyBatchResume` 走同一条恢复（`_resume_with_batch`）；在途流登记、协作式取消的
        报告与 `stream_query` 同法。响应元数据拦截与回调同 `stream_query`（Feat-Func-001b §4.2）：
        尾帧不泄出，成功且非空时回调一次。
        """
        box = _ResponseMetadataBox()
        handle = self._streams.register(self._key(ctx))
        try:
            # 推送回调触发的自动续跑同样是一轮任务：取／还任务对象与 `stream_query` 同法
            # （详设 §4.1.3 第 3 条、判据 F26）。
            async with contextlib.aclosing(
                self._run_with_task_agent(ctx, handle, batch=(ready,), _resp_meta_box=box)
            ) as _s_result:
                async for result in _s_result:
                    _note_box_flags(box, result)
                    if handle.cancelled and on_cooperative_cancel is not None:
                        on_cooperative_cancel(handle.reason)
                    yield result
        except (Exception, asyncio.CancelledError, GeneratorExit):
            # 同 stream_query：含 aclose 注入的 GeneratorExit，提前关闭不交出首轮残留元数据（较重项一）。
            box.failed = True
            raise
        finally:
            if handle.cancelled and on_cooperative_cancel is not None:
                on_cooperative_cancel(handle.reason)
            try:
                _deliver_response_metadata(box, handle, on_response_metadata)
            finally:
                self._streams.unregister(handle)

    async def _remote_continuation(
        self, ctx: ServeRequest
    ) -> "tuple[RemoteDelegation, ...] | ReadyBatchResume | RemoteContinuationRejected | None":
        """本轮续接是否指向远端等待点：返回续轮委派（一至多个）、已全部落定的批次（以其结果恢复本地智能体）、
        拒绝结论，或 None（续接交给本地智能体）。

        三态的判法在执行端口（`RemoteBatchRunner.waiting_member`）：看批次快照里有没有等输入的成员，
        不看续接锚点。锚点原样传下去，只作「等待点已被占住」的判据，可为空。

        **端侧工具的续接最先分流、不查**（上游 `tryResumePending` 第一步 `isClientToolResume`，
        先于 `RemoteInvocationBatchCoordinator.resume`）：原 Task 上的中断项全部是端侧工具时
        （`resume_pending_calls` 非空，由入站层从原 Task 的中断键找回），客户端文本片段上的
        `metadata.toolCallId` 指的是本地智能体自己挂起的工具调用，不是远端成员——交给执行端口，
        没有远端批次时会被拒为 `REMOTE_BATCH_PARENT_MISMATCH`，本地智能体永远续不上。
        判据只取原 Task 上恢复出的中断类别，不凭定向输入猜（上游详设 `Feat-Func-009` 同写）。

        **只看客户端发起的请求**：本层自己派生的回灌续接（`keyed_results` 非空）是远端落定之后
        续本地智能体的那一轮，不再查远端等待点。客户端的请求里，续接照查；**不是续接但带了定向输入**
        的也照查——上游 `tryResumePending` 对不是端侧工具续接的每个请求都调 `resume`，没有可续的批次
        而带定向输入即拒 `REMOTE_BATCH_PARENT_MISMATCH`（执行端口的判定表），不把回应远端的输入当成
        一轮新的本地请求。不是续接也不带定向输入时不查，与改动前同形。

        **续轮的调用输入是客户端这一轮的补充**，替换首轮的调用输入；本轮带定向输入时，
        每个被定向的成员各取自己那一段（上游 `resumeWaitingBatch` 的 `member.message = input`）。
        原远端任务标识由执行端口从批次快照还原，随委派传下去。

        **读快照失败不当作没有等待点**：那会把续接静默交给本地智能体。存储异常投成拒绝结论，
        码是本仓自定的 `REMOTE_BATCH_SHADOW_UNAVAILABLE`（上游读影子失败直接上抛、不归码）。
        """
        if ctx.resume_pending_calls:
            return None
        if self._batch is None or ctx.resume_keyed_results:
            return None
        targeted = ctx.remote_tool_inputs
        if not ctx.is_resume and not targeted:
            return None
        try:
            waiting = await self._batch.waiting_member(
                parent_task_id=_parent_task_id(ctx),
                agent_id=self._local_agent_id(),
                tool_call_id=ctx.resume_recovery_point_id,
                targeted_inputs=targeted,
            )
        except Exception as exc:  # noqa: BLE001  存储故障投成可区分的错误帧，见方法文档
            _logger.error(
                "续接时读批次快照失败，本轮不续接：父任务=%s（%s）",
                _parent_task_id(ctx), type(exc).__name__, exc_info=True,
            )
            return RemoteContinuationRejected(
                code=REMOTE_BATCH_SHADOW_UNAVAILABLE,
                message=f"批次快照读取失败（{type(exc).__name__}），无法判断是否有远端等待点",
            )
        if not isinstance(waiting, tuple):
            return waiting
        supplement = ctx.resume_user_supplement
        return tuple(
            replace(member, arguments={"query": targeted.get(member.tool_call_id, supplement)})
            for member in waiting
        )

    #: 回调回灌是否**真的可用**。
    #:
    #: **调用方须据此判断，而不是据「有没有回灌方法」**：本类始终有那个方法
    #: （它承担「记录收到但未处理」这件事），故属性探测必然成功。两者分叉时，
    #: 接收器会对外报告已回灌，而实际只落了一行日志——投递方据此停止重试，
    #: 结果永久丢失。
    #:
    #: **定为可写字段而非只读属性**：装配处按注入事实置真，只读属性会让那行赋值
    #: 直接崩溃。默认假——分派需要读取任务状态，而编排层不持有任务存储
    #: （见 Feat-Func-001b §13）；接入该通道后由装配处置真。沿革见台账 NAR-0522。
    can_backfill_callback: bool = False

    async def accept_push_callback(self, task_id: str, payload: dict) -> bool:
        """接收完成回调的回灌（Feat-Func-001b §4.6 第五步）。

        参数 task_id：回调关联的本地父任务标识，由接收器从载荷定位后传入。
        参数 payload：回调载荷。**本层不解析其业务内容**——它是远端产出的结果表面，
            语义归产生它的那一方。

        **本方法是适配层向内的唯一回灌入口**。鉴权、受信来源校验、幂等判重、
        本地关联四步都已在接收器完成，本层只做「交回执行链路」这一件事。

        **当前为登记态**：回灌的目标执行链路取决于该任务当时在等什么——
        等远端委派结果、等客户端输入、还是已终结。这三种情形的分派需要读取任务状态，
        而编排层不持有任务存储。故本版只记录事实、不做分派，待任务状态的读取通道
        接入后补齐（见 Feat-Func-001b §13）。

        **不静默吞掉**：记录足以定位的事实，使「回调到了但没被处理」这件事可被发现。
        """
        _logger.info(
            "收到完成回调回灌：task=%s 载荷键=%s",
            task_id, sorted(payload.keys()) if isinstance(payload, dict) else "非映射",
        )
        # **返回假**：登记态没有把结果交回执行链路。返回类型与装配处注入的实现一致，
        # 两者分叉时静态检查会报。沿革见台账 NAR-0523。
        return False

    async def query(self, ctx: ServeRequest) -> QueryResponse:
        """非流式路径：走**同一条编排链路**，聚合为 `QueryResponse{result, conversation_id}`。

        **返回类型对齐上游 SPI**（agent-service-spec 的 `ServeOrchestrator` 的
        `QueryResponse query(ServeRequest request)`）与根设计 §2.1（`QueryResponse` 登记为
        active、语义「非流式 query 聚合响应」；本类契约登记为
        query/stream_query/cancel_active/reset_conversation）。宿主按上游语义嵌入本 SDK、
        调 `orchestrator.query()` 拿到的是 `{result, conversation_id}`，聚合责任不推给入站适配件。

        **聚合规则不是在这里发明的**，直接用出站三个处理器共用的那一份
        （`domain/aggregate.py`）：终答优先，**没有终答就拼增量**。只取终答块时，
        「只发增量、不发终答」的框架会让非流式拿到空串，而同一次执行的流式看得到全部内容。

        **走 `stream_query` 而不是直接调处理器的非流式方法**：编排层的委派拦截与
        远端回灌都在 `stream_query` 里，绕过它会让非流式路径拿到未经编排的结果。
        上游在其 A2A 版编排器里同样要在处理器返回之后再做一轮中断处置
        （`A2AEnabledServeOrchestrator.java` 的 `A2AEnabledServeOrchestrator`），两者要达成的是同一件事。

        **响应元数据用回调收集**（Feat-Func-001b §4.2）：传一个字典的 `update` 作回调，
        聚合正文（`aggregate_stream`）后用字典构造 `QueryResponse(metadata=...)`，字典空则
        `metadata` 为 `None`。尾帧在 `_relay` 已被拦下、不进入这条流，故正文聚合用
        `aggregate_stream`（它跳过尾帧），元数据走回调；`aggregate_response` 留给处理器
        自身的非流式 `query`（那里尾帧未被拦）。沿革见台账 NAR-0524。
        """
        collected: dict[str, Any] = {}
        text = await aggregate_stream(self.stream_query(ctx, on_response_metadata=collected.update))
        return QueryResponse(
            result=text,
            conversation_id=ctx.conversation_id,
            metadata=collected or None,
        )

    async def resume_query(
        self,
        ctx: ServeRequest,
        resume: ResumeInput,
        *,
        on_cooperative_cancel: Optional[Callable[[Optional[InterruptReason]], None]] = None,
        on_response_metadata: Optional[Callable[[dict[str, Any]], None]] = None,
    ) -> AsyncIterator[QueryChunk]:
        """续接路径（Feat-Func-008b §4.2）：**不新增 handler SPI**——把 ResumeInput 投影进续接
        ServeRequest（`for_resume`），重走 `stream_query`。

        **本层不直接读写存储**：可续接性已由调用方按 Task 状态判定。续接是否指向远端等待点，
        经批次执行端口的 `waiting_member` 查询（`_relay` 开头），本层不碰快照形态。
        **两条入站适配器现在都按 Task 状态判**——协议入口在
        `adapters/inbound/a2a/executor.py`，自定义 REST 入口在
        `adapters/inbound/rest/task_binding.py`，两侧读写同一个位置。

        上游 `A2AEnabledServeOrchestrator.tryResumePending` 只对**端侧工具的续接**直接把
        当前请求交回执行链路、不查等待点——判据是执行器从原 Task 恢复出的 `_interrupt`
        全部是端侧工具项（`isClientToolResume`）。本侧对应的是 `resume.pending_calls`：
        入站层从原 Task 的中断键找回，随续接请求带下去，`_remote_continuation` 据它分流。
        其余续接照查远端等待点。取消语义同 stream_query——
        **续接轮次同样会被关停掐断**，取消报告必须透传，否则续接那一轮仍会
        在入口层被结算成完成态。
        """
        resume_request = ctx.for_resume(
            user_supplement=resume.user_supplement,
            recovery_point_id=resume.recovery_point_id,
            # 续接轮本轮消息自带的 Part（FEAT-036 R-RT-1）——漏传这一项，
            # 续接请求的 `last_user_parts()` 就是空的，见 `for_resume` 的说明。
            parts=resume.parts,
            # 端侧工具的待决集合与按调用标识定向交回的结果（FEAT-009）。**两项一起传**：
            # 只传结果不传集合，出站适配件无从校验对应关系；只传集合不传结果，
            # 多个待决时每一个都取不到自己那一份。漏传待决集合，端侧工具的定向续接还会被
            # 当成回应远端成员的定向输入，见 `_remote_continuation`。
            keyed_results=resume.keyed_results,
            pending_calls=resume.pending_calls,
            # 待决的护栏权限确认（DFX-003 §4.6.2 校验 b 的事实来源）：漏传它，
            # 「挂起的须是权限确认」这条校验恒取空映射，受理永远不成立。
            permission_pending=resume.permission_pending,
        )
        async with contextlib.aclosing(self.stream_query(
            resume_request,
            on_cooperative_cancel=on_cooperative_cancel,
            # 客户端续接也拦尾帧、也回调（Feat-Func-001b §4.2：三入口同法）；
            # 但续接请求不继承远端元数据——`for_resume` 在此不传 `remote_response_metadata`。
            on_response_metadata=on_response_metadata,
        )) as _s_result:
            async for result in _s_result:
                yield result

    def mark_cancelled(
        self, conversation_id: str, *, reason: InterruptReason = InterruptReason.USER_REQUEST
    ) -> int:
        """只置位取消标志，不通知处理器。返回置位的流数。

        ## 这是对权威 SPI 面的方法级增补（R43）

        权威 SPI 附录只有 `void cancelActive(String conversationId)` 一个取消入口，
        **没有「只置位、不通知」这一档**；上游两个实现（默认编排器与 A2A 编排器）
        与之一致。本方法是我方新增。

        **为什么需要它**：上游的取消端点不落 Task 终态（那由取消链路自己推进），
        我方自定义 REST 入口须落（`FEAT-022` 要求复用标准取消语义），而落终态那步
        带 `await`——在那个让出点上在途轮次可能收到中断帧，却读不到取消标志。
        上游没有这个问题，所以不需要拆出置位这一档。

        **形态上是纯增补**：`cancel_active` 的签名与行为不变，本方法只是把它内部
        那一步同步置位单独暴露出来；按权威签名调用的代码照常工作。

        **同步方法，没有让出点**——这是它存在的全部理由。

        `cancel_active` 的两步里，置位是同步的、通知带 `await`。取消端点必须
        **先落 Task 终态、后取消在途流**（次序依据见其调用点说明），
        而落终态那一步本身带 `await`：在那个让出点上，在途轮次可能收到中断帧，
        此时取消标志尚未置位，入口层据它判断「本轮是否已被取消」就会判错，
        于是中断锚点照落——**取消之后会话仍显示要求输入态**。

        把置位提到端点最前面即可消掉这个窗口：置位是同步的，不改变
        「先落终态、后通知」这条次序，只是让在途轮次能立刻看到取消这件事。
        通知仍由随后的 `cancel_active` 发出（对已置位的流重复置位是幂等的）。
        沿革见台账 NAR-0525。
        """
        return self._streams.cancel(conversation_id, reason)

    async def cancel_active(
        self, conversation_id: str, *, reason: InterruptReason = InterruptReason.USER_REQUEST
    ) -> int:
        """协作式取消：停掉该会话下**全部**在途流，并尽力通知底层。返回置位的流数。

        ## 理由参数是对权威 SPI 面的增补（R43 标注）

        权威 SPI 附录的签名是 `void cancelActive(String conversationId)`，**无理由参数**；
        上游两个实现（默认编排器与 A2A 编排器）与之一致，理由走另一条接口——
        中断通知契约的 `interrupt(conversationId, reason)`，其关停中断件传
        `LIFECYCLE_INTERRUPT`。

        **我方为什么需要它**：那条接口通知的是**处理器**，不是入口层；而我方入口层
        要据理由决定落不落终态。上游不需要这个信息，是因为它的取消路径最终都落终态
        （协作式取消经编排器折算成流的正常完成信号、落完成态；显式取消落取消态）；
        我方按上位 L1 物理视图对关停后在途 Task 的「未完成」定性**不落终态**，
        就必须能分辨是哪一种取消。

        **形态上是向后兼容的增补**：仅关键字、带默认值，按权威签名调用照常工作。

        **键必须是会话标识**（标准协议入口详设 §4.1 的约束）：入口若传任务标识，
        打到的是登记表里根本不存在的位置——取消调用成功返回而执行照跑，两端都不报错。

        两件事都要做，缺一条即为失效（权威 `CL-8617f01064a7`）：

        1. **停止消费**——按会话取出全部句柄置位，消费循环下一轮即停止迭代
        2. **尽力通知底层**——处理器若实现了中断通知契约，通知它去停底层执行；
           远端服务代理实现该契约即构成存量取消时的级联取消

        是否真能打断已进入底层模型或远端的阻塞调用，由适配器能力决定，
        **不夸大为强制中断**（权威 `:38`；强制取消属 OUT，见 `:169`）。沿革见台账 NAR-0526。
        """
        # **理由必须传下去**：句柄据它区分「调用方主动取消」与「进程关停」，
        # 而入口层据句柄的理由决定要不要落终态。不传时句柄拿到的永远是默认值，
        # 生命周期中断经此入口会被当成主动取消。沿革见台账 NAR-0527。
        cancelled = self._streams.cancel(conversation_id, reason)
        # 通知即便在零在途时也发——执行可能刚结束但底层资源仍在释放中，
        # 且实现方被契约要求对未知会话做空操作。
        await notify_interrupt(self._notify_targets(), conversation_id, reason)
        return cancelled

    def _notify_targets(self) -> tuple:
        """可能实现中断通知契约的对象。

        当前只有处理器一个；远端代理经处理器链路间接接入。批次执行器不在其中——
        它在适配层，取消经端口调用链传导，本层只做句柄置位。
        """
        return (self._handler,)

    async def reset_conversation(self, conversation_id: str, *, call_context: Any = None) -> None:
        """重置会话：取消该会话在途流、交处理器清理框架侧会话态，再清掉会话名下的 Task（权威 SPI）。

        次序照上游 `A2AEnabledServeOrchestrator.resetConversation`：`cancelActive` → `clearSession` →
        收齐并删除该会话的 Task。上游详设 `Feat-Func-004` §3.6 要求清理父 Task 与影子 Task；此前这里不碰
        Task 存储，重置返回成功后会话下的 Task 仍可按标识查到、REST 绑定件仍判可续接
        （agent-runtime-java #129 在 Python 上的判定，三个版本两种存储 100% 复现）。
        清理件未注入时只做前两步（上游 `DefaultServeOrchestrator` 同形）；清理失败原样上抛，不当成功。

        参数 call_context：清理 Task 时用的调用上下文，原样交给清理件。协议库的存储按它解析属主分区，
        开了认证的宿主须传发起重置那次请求的上下文，否则清理落在另一分区、清不到用户名下的 Task；
        不传时清理件取装配默认值（未认证形态）。上游签名只有会话标识——上游存储不按属主分区。
        """
        await self.cancel_active(conversation_id, reason=InterruptReason.LIFECYCLE_INTERRUPT)
        await self._handler.clear_session(conversation_id)
        if self._conversation_cleanup is not None:
            await self._conversation_cleanup.purge_conversation_tasks(conversation_id, call_context=call_context)


def _lifecycle_chunk(
    ctx: ServeRequest, delegation: RemoteDelegation, frame: dict
) -> QueryChunk:
    """成员的生命周期边界帧（`node_start` / `node_end`）。

    **走与过程输出同一条帧类型**（`remote_agent_output`），两条入口各自决定投射：
    自定义 REST 的内层渲染对这两个事件名走「生命周期派」
    （`agent_runtime/adapters/inbound/rest/projection.py` 的 `render_sub_task_inner`，
    其中 `node_end` 再经 `project_end_frame` 投射成存量词表）；
    **标准 A2A 出口不发这一族**——上游 Java 两仓零此类帧，
    见 `agent_runtime/adapters/inbound/a2a/executor.py` 的 `_is_lifecycle`。

    ## 两个边界各由谁产出

    - `node_start`：**执行件**（`adapters/outbound/remote/batch_runner.py`），
      只有它知道谁真正被发起；载荷 `{"event": "node_start", "entity_name": …}`
      照存量 `remote_agent_handler.py` 的 `_get_sub_agent_client`。该义务已写进
      `ports/remote_batch.py` 的契约。
    - `node_end`：**本层**，两个产出点——正常落定（据 `run_batch` 的结果字典）
      与批次异常（对已发起的成员各发一个）。两处都走 `_lifecycle_end_frame`，
      载荷是**领域落态**，对外词表由适配层投射。
      成员调用那一侧**不发边界帧**：协作式取消只归结落态，帧仍由本层统一产，
      同一族对外词表不分居两个方向。沿革见台账 NAR-0528。
    """
    return QueryChunk.of_remote_agent_output(
        "",
        batch_id=ctx.task_id,
        tool_call_id=delegation.tool_call_id,
        target=delegation.agent_id,
        source=frame,
        sub_task_path=delegation.sub_task_path,
    )


#: 会产出收敛边界的成员落态。**只判「发不发」，不定对外取值**——
#: `done`／`timeout`／`failed`／`cancelled` 这套词表是存量的**对外 wire 形态**，
#: 按根设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` 的 `§3.2` 的分层裁定（切口落在
#: 「碰不碰外部世界」），投射规则属适配层，本层不持有它。
#: 映射落在 `agent_runtime/adapters/inbound/rest/projection.py` 的 `_END_STATUS`。
#:
#: **两种取消分属两侧，只有一种进这张表**：
#:
#: - **宿主级撤销**（`asyncio.CancelledError`）不在这里：它是控制流信号，成员调用收到时
#:   原样抛出（吞掉会让宿主的 `wait_for`／`task.cancel()` 全部失效），根本走不到落态字典
#:   这一步，**且对外一帧不发**——取消同时拆掉了唯一的消费者，发出去的帧到不了。
#: - **协作式取消**（`cancel_signal` 置位）**就在这里**：流正常结束、消费侧仍在，
#:   成员调用把它归结为 `OUTCOME_CANCELED` 并返回，经本表判定发收敛边界，
#:   再由适配层投射成存量词表的 `cancelled`。
#:
#: 早先这里写「取消不在这里……收敛边界由 `member_caller.py` 直接送出」，
#: 那是把两种取消合成一件事的旧模型：出站适配层直接发帧那一处已被删除
#: （它把对外取值硬编码在出站侧，与其余三个落态分居两个方向），
#: 而协作式取消的链路当时尚未接通、`OUTCOME_CANCELED` 是死枚举值——
#: 那句话与紧邻的这行常量正面冲突，照它理解代码会得出相反的结论。
#:
#: **跳过与等待客户端输入不发帧**：前者存量把它拦在派发之外、一帧不发；
#: 后者是假收敛信号——该成员并没有收敛，而集成方正是靠这一帧判收敛。
_EMITS_END_FRAME = frozenset({OUTCOME_COMPLETED, OUTCOME_FAILED, OUTCOME_CANCELED})


def _lifecycle_end_frame(outcome: "MemberOutcome | None") -> "dict[str, Any] | None":
    """成员落定的边界帧体；该落态在存量上不发帧时返回 `None`。

    ## 哪些落态不发

    - **超限未发起**（`skipped`）：存量把它拦在派发之外，一帧都不发
      （`remote_agent_handler.py` 的 `_handle_delegate` 起的 `_handle_sub_agent_dispatch`，
      它与 `_handle_multi_delegate` 只把它记进跳过清单）。发了就等于凭空多出一对边界帧。
    - **等客户端输入**（`pending_input`）：存量无此落态。发 `node_end` 是
      **假收敛信号**——该成员并没有收敛，它在等输入，而集成方正是靠这一帧判收敛。
    - 拿不到落态（批次异常）：同理不发。

    **队列已满与排队超时的成员不在这里挡**：它们的落态是失败（过载，照上游），
    本函数只看落态、会给它们产帧。它们从没被发起，由调用处按「收到过 `node_start`」过滤。

    ## 键集照存量

    `{event, status}` 加情境键：成功带 `content`、失败带 `error`。
    **不带 `entity_name`**——那是 `node_start` 才有的键（`:816`），
    存量的 `node_end` 一处都没有它。
    """
    if outcome is None or outcome.outcome not in _EMITS_END_FRAME:
        return None
    # **产领域落态与领域字段**，对外词表与情境键由适配层投射（见常量说明）。
    return {
        "event": "node_end",
        "outcome": outcome.outcome,
        "error_code": outcome.error_code,
        "content": outcome.content,
    }


def _remote_frame_of(chunk: QueryChunk) -> dict:
    """把远端成员的结果块还原成**远端原始帧**的形态。

    出站客户端收到远端 artifact 后拆成结果块
    （`agent_runtime/adapters/outbound/remote/client.py` 的
    `frame.pop("type"/"content"/"plugin")`，剩余键进 `data`）；本函数是那一步的逆。
    还原出的形态与存量逐帧转发的 `frame` 同构——存量把它整个作为
    `sub_task` 事件的内层载荷（`applications/a2a_service/orchestrator/handlers/
    remote_agent_handler.py` 的 `_run_one_sub_agent`），内层各键的读法见
    `.legacy-oracle/applications/a2a_service/channels/mobile_bank_channel.py` 的 `_extract_inner_meta`。

    **剩余键平铺回顶层，不留在 `data` 下**：存量的原始帧本就是平的，
    投射时 `payload.pop("type"/"content"/"plugin")` 之后剩下的才是内层 `data`。
    多包一层会让每个剩余键在对外报文里下沉一级。
    """
    payload = dict(chunk.data or {})
    nested = payload.pop("data", None)
    frame: dict = {
        "type": str(payload.pop("event_type", "") or ""),
        "content": chunk.content,
        "plugin": str(payload.pop("plugin", "") or ""),
    }
    payload.pop("content", None)
    frame.update(payload)
    if isinstance(nested, dict):
        frame.update(nested)
    return frame
