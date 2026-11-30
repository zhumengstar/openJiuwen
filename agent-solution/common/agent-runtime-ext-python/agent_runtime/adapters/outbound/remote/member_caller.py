# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""单成员调用器（Feat-Func-004b §3.4.2）。

## 它是什么

批次执行器与远端调用协调件之间的翻译件：**一个委托进去，一个成员结果出来**。

它不是协调件的别名——协调件产出的是**结果块流**（面向流式消费），
而批次要的是一个**落定的成员结果**。中间的翻译（消费流、判定远端终态、
归类为九个结果类别之一）正是本件的内容。

## 为什么拿到标识就回传，而不是调用结束后

远端在**受理时**分配任务标识，而调用可能持续很久。等结束再登记，
这段窗口内到达的异步回调全部落进早到表——虽不丢失但绕一圈，
且该副本若在此期间重启，回调就丢了。

对标为此在调用器契约上开了标识观察者参数
（`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/a2a/client/RemoteAgentCaller.java`
的 `callOutcome`：「一拿到远端任务标识就通知，供批次协调器落盘供续接」）。本件取同一形态。

## 结果类别不在这里定义

九个类别与其触发条件由详设 §4.6 定死，本件只做映射，不自造类别。
"""
from __future__ import annotations

import asyncio
import inspect
import logging
from collections.abc import Mapping
from typing import Any, Awaitable, Callable, Optional, Union, cast

from agent_runtime.adapters.outbound.remote.agent_event_rail import (
    AgentEventRail,
    RemoteProtocolError,
)
from agent_runtime.adapters.outbound.remote.batch_context import current_batch_context
from agent_runtime.adapters.outbound.remote.session_headers import (
    SessionHeaderMode,
    filter_session_headers,
)
from agent_runtime.application.remote_batch import RemoteMemberOutcomeRules
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.remote.delegation import (
    CATEGORY_LOCAL_CONFIG_ERROR,
    CATEGORY_PROTOCOL_ERROR,
    CATEGORY_TIMEOUT,
    CATEGORY_UNAVAILABLE,
    OUTCOME_CANCELED,
    OUTCOME_FAILED,
    REMOTE_RESPONSE_METADATA_FIELD,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import (
    QueryChunk,
    ResponseMetadataCyclicError,
    response_metadata_plain_copy,
)
from agent_runtime.ports.remote import CancellationSignal, RemoteAgentCaller
from agent_runtime.ports.session import SessionRequestStore

_logger = logging.getLogger(__name__)

# 两个错误类别常量**已下沉到领域层**（与 `OUTCOME_*` 同处）。此处再导出，
# 既有导入点不必改；新代码请直接从 `domain.remote.delegation` 取。


def build_event_rail_for(delegation: RemoteDelegation) -> Optional["AgentEventRail"]:
    """为本次委派建投射轨（FEAT-027）；建不出来时返回 None。

    父任务标识与本地智能体标识从批次上下文取（`batch_context`）：它们是批次级的事实，成员调用件
    只拿得到委派对象，与影子任务登记取同两项的做法一致。

    返回 None 有两种情形，都不是错误，也不抛（投射是可观测面，缺失不该让业务调用一起失败）：

    - 不在批次执行期内（父任务标识为空），例如单成员直调路径；
    - 本次委派没有配置 `agentName`：权威 `CL-7b37559001c3` 禁止用 tool name 回退
      `source.agentId`，配置缺失时不生成 delegation、不注入 outbound、不向父流投射并记日志。

    本地身份为空不在其列，回落到 `agent`：同一条 `CL-7b37559001c3` 规定本地身份「未配置或为空时
    使用合法默认值 agent」，远端 `agentName` 缺失则「按配置错误拒绝调用」、不得填补，两侧规定相反，
    故本地身份不与父任务标识并成一个判断。沿革见台账 NAR-0363。
    """
    context = current_batch_context()
    parent_task_id = str(context.get("parent_task_id", "") or "")
    if not parent_task_id:
        return None

    #: 本地身份的合法默认值，逐字取自 `CL-7b37559001c3`。**不要改成空串或主机名**：
    #: 条款点名了这个值，且多 Runtime 部署应显式配置可区分的应用名来避免都落到它。
    #: **全空白同样回落**：照上游 `RemoteInvocationBatchCoordinator` 的
    #: `agentId == null || agentId.isBlank() ? "agent" : agentId`。
    raw_local = str(context.get("agent_id", "") or "")
    local_agent_id = "agent" if is_blank_text(raw_local) else raw_local

    # 远端名同法：上游 `RemoteInvocationBatchMapper.parse` 以 `agentName.isBlank()` 判缺失，
    # 非空白时原样用、不去首尾空白（待修清单 N136；不换行空格不算空白）。沿革见台账 NAR-0364。
    raw_remote = delegation.agent_id or ""
    remote_agent_id = "" if is_blank_text(raw_remote) else raw_remote
    if not remote_agent_id:
        _logger.warning(
            "远端调用缺 agentName，本次不投射 agentEvent（委派 %s，工具 %s）——"
            "按 `CL-7b37559001c3` 不得用 tool name 回退填补 source.agentId",
            delegation.tool_call_id,
            delegation.tool_name,
        )
        return None
    return AgentEventRail(
        local_agent_id=local_agent_id,
        parent_task_id=parent_task_id,
        remote_agent_id=remote_agent_id,
        # 续轮带着首轮的远端标识建轨，轨据它校验续轮远端回来的标识；委派边照发一次（轨与调用一一对应）。
        remote_task_id=delegation.remote_task_id,
    )


def _message_of(delegation: RemoteDelegation) -> str:
    """从委托参数取出发给远端的消息文本。

    **键取 `query`**：这是委派轨产出委托时的既有约定
    （`adapters/outbound/remote/delegation_rail.py` 的委派中断轨把按上游 `extractMessage`
    取出的消息文本放在 `query` 下），
    不在此另立一套。

    取不到时退回工具名——**不发空消息**：远端收到空输入会产出一个无意义的答复，
    而那会被父智能体当作真实结果。工具名至少让远端知道被请求了什么，
    也让诊断时能看出是参数没传对，而不是远端出了问题。
    """
    arguments = delegation.arguments or {}
    text = arguments.get("query")
    if isinstance(text, str) and text:
        return text
    return delegation.tool_name or delegation.agent_id


def _is_business_text_frame(chunk, locked: bool) -> bool:
    if not chunk.content or locked:
        return False
    if _is_projection_frame(chunk):
        return False
    return not chunk.is_completion


class RemoteMemberCaller:
    """把一次委托翻译成一个成员结果。

    构造参数 coordinator：远端调用协调件，提供 `call(agent_id, message, context_id, metadata)`
        产出结果块流；远端任务标识经观察者回调上报，不经实例属性暴露。
    构造参数 on_remote_task_id：标识观察者，拿到远端任务标识时以 `(委托关联键, 远端任务标识)`
        调用它，批次执行器用它登记成员（§3.4.3）。不传则异步回调无法认领，故装配时必须传。
    沿革见台账 NAR-0365。
    """

    def __init__(
        self,
        # 声明端口类型而非 `Any`：静态检查才看得见这条依赖边，换实现时方法名写错不必等到运行期。
        # 沿革见台账 NAR-0366。
        coordinator: RemoteAgentCaller,
        *,
        on_remote_task_id: Optional[
            Callable[..., Awaitable[None]]
        ] = None,
        session_store: Optional[SessionRequestStore] = None,
        parent_conversation_id: str = "",
        #: 出站会话请求头的过滤模式（Feat-Func-043b §4.7）。缺省
        #: ``sensitive-excluded``：不经装配函数直接构造本类的宿主（参考宿主与
        #: 部署级脚本）也得到缺省过滤，不把敏感头整包发给远端。
        session_header_mode: Union[SessionHeaderMode, str] = "sensitive-excluded",
    ) -> None:
        self._coordinator = coordinator
        self._on_remote_task_id = on_remote_task_id
        self._init_observer_signature()
        # 会话上下文的读取件。**不注入即不发数据片段**——南向报文回落为单文本片段，
        # 与未接会话缓存的部署形态一致（Feat-Func-004b §2.3.1）。
        self._session_store = session_store
        self._session_header_mode = session_header_mode
        self._parent_conversation_id = parent_conversation_id
        # 批二挂载面（轨迹）：传播副索引与父 run 轮次查询。装配层经下面的公开
        # 入口挂入（set_propagation_index / set_parent_run_lookup），不再从
        # 外部直接写私有属性（门禁 G.CLS.11）。
        self._propagation_index: Optional[Any] = None
        self._parent_run_lookup: Optional[Any] = None

    def set_propagation_index(self, index: Any) -> None:
        """挂传播副索引（DFX-001 批二）：派发时登记成员 contextId 供出站 hook 直查。"""
        self._propagation_index = index

    @property
    def propagation_index_attached(self) -> bool:
        """传播副索引是否已挂（装配层的幂等判定用）。"""
        return self._propagation_index is not None

    def set_parent_run_lookup(self, lookup: Any) -> None:
        """挂父 run 轮次查询（X9：parent_run_id 的轮次来源）。"""
        self._parent_run_lookup = lookup

    @staticmethod
    def _forward(
        on_output: Optional[Callable[[RemoteDelegation, QueryChunk], None]],
        delegation: RemoteDelegation,
        chunk: QueryChunk,
    ) -> None:
        """把成员的这一帧转给父流的通道。

        **同步、不 await、不抛**：上游同位置也是同步观察者
        （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
        com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java` 的 `replayEarlyCallbacks`
        的 `memberOutputObserver.onNext`）。做成协程会让本层的消费循环等在转发上——
        而转发的下游是父流的队列，父流慢就会把远端调用一起拖慢。

        **转发失败不牵连成员执行**：本层的职责是把成员跑完并归档结果，
        转发是附带的可观察性；转发抛了就记一行，成员照常跑完。
        """
        if on_output is None:
            return
        try:
            on_output(delegation, chunk)
        except Exception:  # noqa: BLE001  见方法文档：转发失败不牵连成员执行
            _logger.warning(
                "转发成员中间输出失败：委托=%s", delegation.tool_call_id, exc_info=True
            )

    async def _register_propagation(self, member_context_id: str) -> None:
        """登记出站传播副索引：派生会话标识 → 本轮链路标识与父执行标识（DFX-001 批二）。"""
        # 批二：传播副索引登记（DFX-001）。出站 event hook 按请求体的
        # `params.message.contextId` 直查本索引决定是否注入 traceparent——
        # **登记不做字符串反解**：派生 contextId 与 conversationId+toolCallId
        # 两端在本点都是现成的。索引由装配层挂到本实例（`_propagation_index`），
        # 未挂即不登记（未启用批二时零行为）。
        _propagation_index = self._propagation_index
        if _propagation_index is not None and member_context_id:
            try:
                from agent_runtime.adapters.trajectory_context import (  # noqa: PLC0415
                    get_carrier,
                )

                _carrier = get_carrier()
                _trace_id = _carrier.trace_id if _carrier is not None else ""
                if not _trace_id:
                    from opentelemetry import trace as _ot_trace  # noqa: PLC0415

                    _sc = _ot_trace.get_current_span().get_span_context()
                    _trace_id = f"{_sc.trace_id:032x}" if _sc and _sc.is_valid else ""
                # X9：父 run_id 一并登记（hook 侧随报文体 metadata 传出）。
                # 轮次经装配层挂的 `_parent_run_lookup` 查（内存/Round 记录），
                # 查不到退 #1——首轮是绝大多数情形，且退错只影响精确父挂接。
                _parent_run_id = ""
                _lookup = self._parent_run_lookup
                if callable(_lookup):
                    try:
                        _parent_task_id = str(
                            (current_batch_context() or {}).get("parent_task_id", "") or ""
                        )
                        if _parent_task_id:
                            _parent_run_id = str(await _lookup(_parent_task_id) or "")
                    except Exception:  # noqa: BLE001
                        _parent_run_id = ""
                if _trace_id:
                    _propagation_index.register(
                        member_context_id, _trace_id, _parent_run_id
                    )
            except Exception as exc:  # noqa: BLE001 - 登记失败不阻断出站
                #: 只记类型：查父任务走任务存储，其异常正文可能带连接串、口令。
                _logger.warning("传播副索引登记失败（%s，%s）", member_context_id, type(exc).__name__)

    async def __call__(
        self,
        delegation: RemoteDelegation,
        member_context_id: str,
        *,
        on_output: Optional[Callable[[RemoteDelegation, QueryChunk], None]] = None,
        cancel_signal: Optional[CancellationSignal] = None,
    ) -> MemberOutcome:
        """执行一个委托。批次执行器按此签名调用。

        **不抛出**：任何异常都翻译为失败类的成员结果，单成员的失败不牵连同批，错误分类也不退化为
        批次执行器的笼统兜底码。

        **取消是唯一的例外**：`asyncio.CancelledError` 是控制流信号，吞掉它会让宿主的 `wait_for`／
        `task.cancel()`／`asyncio.timeout` 全部失效，本方法对它原样抛出。两种取消不是同一件事：

        - 宿主级撤销（`CancelledError`）：整条流被拆掉，不发边界帧——消费者已拆掉，帧到不了对外面。
        - 协作式取消（`cancel_signal` 置位）：流正常结束、消费侧仍在，该成员归结为取消态，批次照常
          收敛，与存量 `remote_agent_handler._build_sub_agent_card` 同形（落帧后返回、不抛）。

        参数 cancel_signal：本次调用的协作式取消标志，由调用方传入并原样透传给端口。
        不从协调件读属性：那不在 `RemoteAgentCaller` 方法面上，按端口写出的宿主实现没有它，
        取消会被报成「完成」、半截文本当完整答复送出（存量同情形报
        `{"event":"node_end","status":"cancelled","reason":"用户取消"}`）。沿革见台账 NAR-0367。
        """
        texts: list[str] = []
        final_text = ""
        status_text = ""
        terminal_seen = False
        response_metadata: dict[str, Any] = {}
        # **首个完成帧锁定元数据**（照上游 first-outcome-wins：`handleOutcomeStatus`／
        # `completeTaskOutcome` 均 `if (result.isDone()) return;`）：即便首帧无元数据键，
        # 后到的重复完成帧也不改写，与 `terminal_seen` 同帧触发一致。
        _completion_meta_locked = False
        # **本帧是否刚触发锁定**（照 Java：先通知观察者再落定，锁定本帧时仍转发本帧）。
        _lock_just_set = False
        error: Optional[QueryChunk] = None
        interrupt: Optional[QueryChunk] = None
        notified = False
        # 在 try 之外初始化：`finally` 要读它，而 try 的第一句就可能抛出；初始化放在 try 里时
        # `finally` 会先抛 `UnboundLocalError`，原文还会经收敛帧的 `error` 键上 wire。
        # 沿革见台账 NAR-0368。
        captured: list[str] = []

        # **配置错误在解析阶段就拒绝**（`CL-73a637c85d35`）：`agentName` 缺失时
        # 不生成 delegation、不注入 outbound、不向父流投射。
        #
        # **不能让它走到目录查找**：目录里查不到会落 `REMOTE_UNAVAILABLE`，
        # 那是「远端不可用」——运维照它去查远端，而远端好好的、坏的是本地配置。
        # 权威末句同时禁止用 tool name 回退填补 `source.agentId`。
        if is_blank_text(delegation.agent_id or ""):
            _logger.warning(
                "远端调用缺 agentName，按本地配置错误拒绝（工具 %s，委派 %s）",
                delegation.tool_name, delegation.tool_call_id,
            )
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content="远端调用未配置 agentName——属本地配置错误，不是远端故障",
                error_code=CATEGORY_LOCAL_CONFIG_ERROR,
            )

        try:
            # **只在取到时传**：未注入读取件时不传该参数，调用形态与不带上下文时
            # 完全一致。无条件传会要求所有编排件实现都接受该参数，把一个可选能力
            # 变成对协作方的强制签名要求。
            session_context = await self._read_session_context(delegation)
            # **显式标注值类型**：两个可选项的值形状不同（会话上下文是字典、
            # 片段是元组），不标注时会被推断成第一个放进去的那种，后放的判为类型冲突。
            extra: dict[str, Any] = (
                {} if session_context is None else {"session_context": session_context}
            )
            # **续轮携带原远端任务标识**，同样只在有值时传：首轮为空。
            # 对齐上游 `RemoteInvocationBatchCoordinator` 的 `start`——它以成员的
            # `remoteTaskId` 构造调用坐标，远端据此续接原 Task 而不是新建一个。
            if delegation.remote_task_id:
                extra["task_id"] = delegation.remote_task_id
            # 本次委派带的片段随调用交给协调件（Feat-Func-036b §4.8）。
            # **只在非空时传**，与上面的会话上下文同一纪律：无条件传会要求所有
            # 编排件实现都接受该参数，把一个可选能力变成对协作方的强制签名要求。
            #
            # 元数据那一路不带副本——附件在构造载荷时已从 `arguments` 摘出，
            # 故下面的 `metadata=delegation.arguments` 里没有文件字节。
            if delegation.parts:
                extra["parts"] = delegation.parts
            await self._register_propagation(member_context_id)
            # 标识经观察者接收、不在调用后读属性（§3.4.3），对齐上游同名接口的第三参与 MUST 条款
            # 「一知道就通知，以便批次协调件为续接持久化它」；读属性在并发调用时会被后一次覆盖。
            # FEAT-027 投射轨在这里建、经调用链传下去，不传则父流上看不到下游的踪迹；建不出来时为
            # `None`，见 `build_event_rail_for`。沿革见台账 NAR-0369。
            async for chunk in self._coordinator.call(
                delegation.agent_id,
                _message_of(delegation),
                context_id=member_context_id,
                metadata=delegation.arguments,
                on_remote_task_id=captured.append,
                cancel_signal=cancel_signal,
                event_rail=build_event_rail_for(delegation),
                **extra,
            ):
                if captured and not notified:
                    notified = await self._notify_remote_task_id(delegation, captured[-1])

                # 终态判据看帧的状态（`_is_terminal_status_frame`）或完成信号（`is_completion`），
                # 不看正文是否为空：「COMPLETED 但正文空」与「流静默结束、没有终态」须在归结处分开，
                # 上游 `handleOutcomeEvent` 对前者正文空即回落 statusText、状态仍是 COMPLETED。
                # 沿革见台账 NAR-0370。
                if _is_terminal_status_frame(chunk) or chunk.is_completion:
                    # **完成信号本身就是终态到达**（待修清单 N92）：远端完成（状态更新、任务对象、消息、查终态）
                    # 一律产完成信号，不论开没开事件投射。只认投射轨的状态帧时，投射关闭、完成而无文本的远端
                    # 被归成「流结束但未产出任何结果」；上游 `completeTaskOutcome` 对它给 COMPLETED、结果为空串。
                    terminal_seen = True

                # 完成帧的响应元数据在转发前取走（Feat-Func-001b §4.4 转发边界）：
                # 转发会把帧上剩余键平铺到自定义 REST 的对外帧顶层；取走是读出，
                # 剥键在转发前另做副本。首个完成帧同帧锁定正文与元数据，照上游
                # first-outcome-wins（`handleOutcomeStatus`／`completeTaskOutcome`
                # 的 `if (result.isDone()) return;`），后到的重复完成帧不覆盖。
                # 完成信号的正文就是上游的结果文本（待修清单 N94，
                # `taskText.isBlank() ? statusText : taskText`），空结果同样权威，
                # 不回落到旧流或被替换产物的正文。沿革见台账 NAR-0371。
                if chunk.is_completion:
                    if not _completion_meta_locked:
                        _completion_meta_locked = True
                        _lock_just_set = True
                        # **正文先取**（full-review 20261019 较重项一）：元数据复制崩溃（嵌套
                        # 只读映射、宿主遍历抛错）不得吞掉正文。正文与元数据同帧锁定，正文取值
                        # 不依赖元数据复制成功。
                        status_text = chunk.content
                        _meta = chunk.data.get(REMOTE_RESPONSE_METADATA_FIELD, None) if chunk.data else None
                        try:
                            response_metadata = cast(
                                "dict[str, Any]",
                                response_metadata_plain_copy(_meta)
                                if isinstance(_meta, Mapping)
                                else {},
                            )
                        except ResponseMetadataCyclicError as _meta_exc:
                            # 带环对象复制失败（进程内构造的带环对象）：显式失败，
                            # 不退化为空映射（001b 第 796 行；整改批 4 第 2 节裁定）。
                            # **按类型分流，不按文字**（lead-0394）：plain-copy 的五处带环
                            # raise 都抛本子类，改措辞不会让它静默变成功。
                            _logger.warning(
                                "远端成员元数据复制失败（循环引用），成员按失败处理",
                                exc_info=_meta_exc,
                            )
                            # 不覆盖已收到的远端失败：落定之前到的失败帧是首次落定结果，
                            # 照 Java `A2ARemoteAgentClient.handleOutcomeStatus` 保留它。
                            # 沿革见台账 NAR-0372。
                            if error is None:
                                error = QueryChunk.of_error("远端成员的响应元数据存在循环引用")
                            response_metadata = {}
                        except Exception as _meta_exc:  # noqa: BLE001
                            # 宿主映射遍历异常（含宿主自己抛的 ValueError）：元数据按空、
                            # 正文保留（001b 第 796 行），原文进服务端日志不外发。
                            _logger.warning(
                                "远端成员元数据复制失败，元数据按空处理", exc_info=_meta_exc
                            )
                            response_metadata = {}
                        final_text = ""
                        texts.clear()

                # **落定之后的失败帧／中断帧不改写结果与元数据**（照 Java：
                # `A2ARemoteAgentClient.handleOutcomeStatus` 对已完成的 `CompletableFuture`
                # 直接返回，流上后续异常对它也是空操作）。首个完成帧落定后，后到的失败帧
                # 与中断帧不再改写 `error`/`interrupt`（否则会覆盖已落定的成功结果并丢元数据）。
                # 它们上面的元数据键仍要剥离，不泄到转发面。落定**之前**到的失败帧／中断帧
                # 行为不变（此处不顺手改）。
                if chunk.type == QueryChunk.TYPE_ERROR:
                    if not _completion_meta_locked:
                        error = chunk
                elif chunk.type == QueryChunk.TYPE_INTERRUPT:
                    if not _completion_meta_locked:
                        interrupt = chunk
                    # 落定后的失败帧／中断帧仍剥离元数据键（不泄到转发面）
                if chunk.data and _completion_meta_locked:
                    # 先复制再剥离：不改调用器给的源对象（照 Java extractResponseMetadata 复制来源映射）
                    _stripped = {k: v for k, v in chunk.data.items() if k != REMOTE_RESPONSE_METADATA_FIELD}
                    chunk = QueryChunk(chunk.type, _stripped)
                elif chunk.is_answer and not _completion_meta_locked:
                    # **终答单独收，不进增量**（§8.2.0）：终答既作 artifact 出流、
                    # 又随完成终态上线（§2.3.2 的刻意双写），一起拼会让内容重复一遍。
                    # **完成信号锁定后不再改写**（DP-5 跟随 Java 首次完成即终值）：后到的终答
                    # 若仍能覆盖 `final_text`，首个完成正文为空时结果会与锁定的元数据错配。
                    final_text = chunk.content
                elif _is_terminal_status_frame(chunk):
                    # 投射轨的终态状态帧不是结果来源（待修清单 N94）：
                    # 状态消息为空时它的正文是状态名，拿它作结果会回灌「completed」这个词；
                    # 状态消息文本的回落由完成信号承担。沿革见台账 NAR-0373。
                    pass
                elif _is_business_text_frame(chunk, _completion_meta_locked):
                    # 投射帧不进业务正文聚合（`CL-87c456fb0999`：投射不得改变 FEAT-004
                    # 的 all-settled 汇聚）：委派边帧与状态帧带正文，
                    # 收进来会把「远端没产出任何结果」的失败掩盖成成功。完成帧也不进增量拼接：
                    # 它的正文已锁定为 `status_text`，收进来会让重复完成帧污染 `texts`，
                    # 使正文与锁定的元数据来自不同帧。沿革见台账 NAR-0374。
                    texts.append(chunk.content)
                if chunk.type != QueryChunk.TYPE_ERROR and (
                    not _completion_meta_locked or _lock_just_set
                ):
                    # **落定后不转发后到的帧**（lead-ruling-5，照 Java `handleOutcomeStatus`
                    # 与 `handleOutcomeTask` 对已落定结果直接返回、不通知事件观察者）：
                    # 重复完成帧、迟到中断帧不再转发给自定义 REST 的流式输出，避免结果
                    # 与转发帧不一致。本帧刚触发锁定时仍转发本帧（Java 先通知观察者再落定）。
                    self._forward(on_output, delegation, chunk)
                _lock_just_set = False
        except asyncio.CancelledError:
            # 宿主级撤销：原样抛出，且一帧不发。吞成 `cancelled` 结果会让
            # `wait_for`／`task.cancel()`／`asyncio.timeout` 失效；撤销已拆掉消费侧，
            # 发帧也到不了对外面。存量对取消发的 `cancelled` 收敛帧对应的是协作式取消，
            # 在本方法下方按落态归结，见方法文档。沿革见台账 NAR-0375。
            _logger.info(
                "远端成员调用被取消：委托=%s 目标=%s",
                delegation.tool_call_id, delegation.agent_id,
            )
            raise
        except Exception as exc:  # noqa: BLE001  见方法文档：不抛出
            # **完成帧已到达（锁定标志已置）后消费流抛的异常，按「流在完成之后结束」处理**
            # （lead-ruling-4，与「落定之后失败帧／中断帧不改写」同一规则）：用已锁定的
            # 结果与元数据正常归类，只记一条不含异常正文的 WARNING（异常类名即可）。
            # Java `A2ARemoteAgentClient` 对已完成 future 的后续流异常是空操作。
            # 完成帧未到达时抛出的异常仍归 OUTCOME_FAILED，元数据随 Member.fail 清空，
            # `__post_init__` 的归一不动。CancelledError／GeneratorExit 不在此列、照原样上抛
            # （上面的 `except asyncio.CancelledError` 已先接住 CancelledError）。
            if _completion_meta_locked:
                _logger.warning(
                    "远端成员调用在完成后异常（按流在完成后结束归类）：委托=%s 目标=%s（%s）",
                    delegation.tool_call_id, delegation.agent_id,
                    type(exc).__name__,
                )
                return RemoteMemberOutcomeRules.classify(
                    delegation, texts, error, interrupt, status_text or final_text,
                    terminal_seen=terminal_seen, answer=final_text,
                    response_metadata=response_metadata or None,
                )
            _logger.error(
                "远端成员调用异常：委托=%s 目标=%s（%s: %s）",
                delegation.tool_call_id, delegation.agent_id,
                type(exc).__name__, exc,
            )
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content=str(exc),
                # **超时单独归类**：存量对成员超时与其他异常发不同的收敛边界
                # （`applications/a2a_service/orchestrator/handlers/
                # remote_agent_handler.py` 的 `_drive_workflow_va` 分别报 `timeout` 与 `failed`）。
                # 归成一类之后，按存量词表分流的集成方分不出这两种。
                # **三类各归各位**（`CL-73a637c85d35` 要求它们可分辨）：
                # 超时是远端太慢、协议错误是远端送来的东西不合规、
                # 不可用是远端够不着。三者的排查方向完全不同——
                # 归成一类之后，按码位分流的集成方分不出该去查谁。
                #
                # 本地配置错误（缺 agentName）在解析阶段就拦掉了，不走到这里。
                error_code=(
                    CATEGORY_TIMEOUT
                    if isinstance(exc, (asyncio.TimeoutError, TimeoutError))
                    else CATEGORY_PROTOCOL_ERROR
                    if isinstance(exc, RemoteProtocolError)
                    else CATEGORY_UNAVAILABLE
                ),
            )
        finally:
            # 流结束时若还没回传过标识，补一次——远端可能只在终态事件里带标识，
            # 而观察者是在调用收尾时才被通知的（协调件的 finally 里）。
            if not notified and captured:
                await self._notify_remote_task_id(delegation, captured[-1])

        if cancel_signal is not None and cancel_signal.cancelled:
            # 协作式取消：流已正常结束，该成员归结为取消态、
            # 批次照常收敛（与存量 `remote_agent_handler._build_sub_agent_card` 同形）。
            # 首个完成帧已锁定时，取消不抹掉已收到的结果与元数据，
            # 按锁定值归类（与异常出口同一规则）。`asyncio.CancelledError` 已在上面原样上抛。
            # 沿革见台账 NAR-0376。
            if _completion_meta_locked:
                return RemoteMemberOutcomeRules.classify(
                    delegation, texts, error, interrupt, status_text or final_text,
                    terminal_seen=terminal_seen, answer=final_text,
                    response_metadata=response_metadata or None,
                )
            # 本层只产领域落态，不发边界帧：边界帧由落定路径统一产（`application/serve.py`
            # 的 `_lifecycle_end_frame`），再经 `adapters/inbound/rest/projection.py`
            # 的 `project_end_frame` 投射成存量词表。出站适配层自行发帧会把 `cancelled`
            # 硬编码在出站侧、绕过投射函数，且 `of_event` 帧与生命周期帧不同族，会被 REST
            # 出口包成智能体信封、漏上标准 A2A 出口。沿革见台账 NAR-0377。
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_CANCELED,
                content="用户取消",
            )
        return RemoteMemberOutcomeRules.classify(
            delegation, texts, error, interrupt, status_text or final_text,
            terminal_seen=terminal_seen, answer=final_text,
            response_metadata=response_metadata or None,
        )

    _observer_accepts_member_agent_id: bool = False

    def _init_observer_signature(self) -> None:
        """构造时判一次：观察者能否接收关键字 `member_agent_id`（Feat-Func-001b §4.5.1、详设案例 56）。

        拿真实调用形状 `sig.bind(工具调用标识, 远端标识, member_agent_id=委托目标)` 试绑一次：
        绑得上就追加关键字，抛 `TypeError` 就按旧式两参调用；取不到签名（内建等）也按旧式两参调用。
        不手写「看参数名与种类」的规则：签名形态多，`obs(member_agent_id, remote_task_id)`
        与 `obs(member_agent_id, remote_task_id, /, **kwargs)` 都会被手写规则误判。
        沿革见台账 NAR-0378。
        """
        if self._on_remote_task_id is None:
            return
        try:
            sig = inspect.signature(self._on_remote_task_id)  # type: ignore[arg-type]
            sig.bind("tool_call_id", "remote_task_id", member_agent_id="member_agent_id")
        except (TypeError, ValueError):
            return
        self._observer_accepts_member_agent_id = True

    async def _notify_remote_task_id(
        self, delegation: RemoteDelegation, remote_task_id: str
    ) -> bool:
        """把远端任务标识回传给观察者；返回是否真的通知了。

        标识由调用方传入、不从协调件读属性，这条路径因此与调用一一对应，并发调用不互相覆盖。
        标识为空时不通知：空标识登记进快照会占一个永远匹配不到的位置。沿革见台账 NAR-0379。
        """
        if self._on_remote_task_id is None:
            return False
        if not remote_task_id:
            return False
        try:
            if self._observer_accepts_member_agent_id:
                await self._on_remote_task_id(
                    delegation.tool_call_id, remote_task_id,
                    member_agent_id=delegation.agent_id,
                )
            else:
                await self._on_remote_task_id(delegation.tool_call_id, remote_task_id)
        except Exception:  # noqa: BLE001  登记失败不该让调用失败
            _logger.warning(
                "登记远端任务标识失败，异步回调将无法认领该成员：委托=%s",
                delegation.tool_call_id, exc_info=True,
            )
            return False
        return True

    async def _read_session_context(self, delegation: RemoteDelegation) -> Optional[dict]:
        """取会话上下文五字段（Feat-Func-004b §2.3.1）。

        **取不到时发空结构，不阻断调用**：前四项取空、`sub_task_path` 仍为本次真实路径。
        存量在缓存缺失时同样照常发起——在此阻断会把「上下文没写上」升级成「调用失败」。

        未注入读取件时返回 None，南向报文回落为单文本片段。
        """
        if self._session_store is None:
            return None
        # 父会话标识：构造期给了就用它（探针与单测形态），否则从批次上下文取——经组合根装配的
        # 调用器只能从随流的上下文知道自己在为哪个会话发起（G-01）。沿革见台账 NAR-0380。
        conversation_id = (
            self._parent_conversation_id
            or current_batch_context().get("parent_context_id", "")
        )
        cached = {}
        if conversation_id:
            try:
                cached = await self._session_store.get_request(conversation_id) or {}
            except Exception:  # noqa: BLE001  取数失败不该让调用失败
                _logger.warning("会话上下文读取失败，按空结构发起", exc_info=True)
                cached = {}
        batch = current_batch_context()
        return {
            # **转发时按模式过滤，快照本身不改**（Feat-Func-043b §4.7）：
            # 敏感头（缺省 6 个）不进南向片段；过滤是纯函数，作用在本次读到的
            # 副本上，会话键面与其他读取方不受影响。
            "headers": filter_session_headers(
                cached.get("headers", {}), self._session_header_mode
            ),
            "params": cached.get("params", {}),
            # 本轮的链路标识优先，首跳快照只作回落（需求九）：首跳快照只写一次，取它会让第二轮起
            # 南向仍带首轮的值。这是订正存量缺陷而非取兼容，已登记于问题台账。沿革见台账 NAR-0381。
            "trace_id": batch.get("turn_trace_id") or cached.get("trace_id", ""),
            "body": cached.get("body", {}),
            # 父路径 + 本次目标（§6.3.1.1）：下游据此算深度，写死单元素会让深度收敛静默失效。
            # 沿革见台账 NAR-0382。
            "sub_task_path": list(delegation.sub_task_path),
            # 存量 `_drive_sub_agent` 的会话上下文是七键：另两键是本会话标识与 W3C 链路头。
            # 存量功能特性不能丢（用户裁定），故补齐键名。沿革见台账 NAR-0383。
            "session_id": conversation_id,
            "traceparent": _current_traceparent(),
        }


def _current_traceparent() -> str:
    """取当前 W3C 链路头；取不到就空串。

    ## 为什么是受保护的导入

    存量在同一处也这么写（`.legacy-oracle/applications/a2a_service/orchestrator/
    handlers/remote_agent_handler.py` 的 `_drive_sub_agent`：`try: from
    opentelemetry.propagate import inject ... except ImportError: pass`）。
    **本仓的依赖面没有 opentelemetry**，宿主装了才有——受保护导入使两种部署
    都得到与存量相同的结果：装了则填、没装则空串。

    ## 与权威的分歧（已登记）

    权威 `Feat-DFX-001` §2.2 把「跨进程 traceparent 传播」列为**显式排除**
    （客户决策：主子 Agent 经 dispatch 属性关联即可），`CL-3ff45bd6b82f` 亦写
    「不要求主子 Agent 共享 trace」。而**存量确实注入它**，且该值出现在南向报文里，
    是对外可观察的。按根设计 §1.1「对外兼容与遵从上位冲突时一律取兼容存量并登记冲突」，
    此处取存量。

    ## 失败一律吞掉

    采集失败不得影响执行（权威 `CL-cdcbfa53e0a8` 的 MUST）。这里连告警都不打——
    没装 OTel 是本仓的常态部署形态，为常态打告警等于把日志噪声当成信号。
    """
    try:
        from opentelemetry.propagate import inject  # noqa: PLC0415
    except ImportError:
        return ""
    carrier: dict = {}
    try:
        inject(carrier)
    except Exception:  # noqa: BLE001  采集失败不得影响执行（CL-cdcbfa53e0a8）
        _logger.warning("链路头注入失败，南向按空串发起", exc_info=True)
        return ""
    return str(carrier.get("traceparent", "") or "")


def _is_projection_frame(chunk: object) -> bool:
    """这一帧是不是投射帧——**带 `agentEvent` 标签的一律是**（上游同法）。

    上游 `A2aPartContent.extractTaskResult` 对带 `agentEvent` 标签的 artifact 一律 `continue`、
    不看 `type`，靠另一级回落兜住业务结果：`taskText.isBlank() ? outcome.statusText() : taskText`。
    我方的回落由完成信号承担（正文空白取状态消息文本，`client.py` 的 `_status_text`），两侧同构，
    故不按 `type` 区分投射帧。存量没有 `agentEvent` 标签面，不涉及兼容。沿革见台账 NAR-0384。
    """
    from agent_runtime.domain.agent_event import AGENT_EVENT_KEY

    data = getattr(chunk, "data", None)
    #: 按键在不在判，照上游 `A2aPartContent.extractTaskResult` 的 `containsKey`——
    #: 与投射轨判「已有标签」用的 `existingEvent == null` 是上游两处不同的判法，各照各的出处。
    return isinstance(data, dict) and AGENT_EVENT_KEY in data


def _is_terminal_status_frame(chunk: object) -> bool:
    """这一帧是不是**终态**的状态投射帧。

    只认终态（`completed` / `failed` / `canceled` 等）：中间状态的文本
    是过程描述，拿它当业务结果会把「正在查询」当成答案。
    """
    from agent_runtime.domain.agent_event import AGENT_EVENT_KEY, AgentEventType

    data = getattr(chunk, "data", None)
    if not isinstance(data, dict):
        return False
    label = data.get(AGENT_EVENT_KEY)
    if not isinstance(label, dict):
        return False
    if str(label.get("type", "")) != AgentEventType.STATUS.value:
        return False
    return str(label.get("state", "")).lower() in _TERMINAL_STATE_NAMES


#: 终态名（小写）。取自 A2A 的 Task 状态机终态集。
_TERMINAL_STATE_NAMES = frozenset({"completed", "failed", "canceled", "rejected"})
