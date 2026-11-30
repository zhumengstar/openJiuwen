# coding: utf-8

"""A2AAgentExecutor：a2a-sdk AgentExecutor 桥接 application（FEAT-001 §4.1/§4.3）。

execute(context, event_queue)：
  RequestContext →(protocol_adapter) ServeRequest →(ServeOrchestrator.stream_query)
  QueryChunk 流 →(chunk_mapper) A2A 事件 → event_queue。完成=流正常结束后补终态。

runtime 只实现 executor 桥接 + 装配，Task 生命周期/队列/事件由 a2a-sdk 承载（不重定义 wire）。
"""
from __future__ import annotations

import asyncio
import logging
import uuid
from contextlib import aclosing
from typing import Any, Optional

from a2a.server.agent_execution import AgentExecutor, RequestContext
from a2a.server.events import EventQueue
from a2a.utils.errors import A2AError, InternalError

from agent_runtime.adapters.inbound.a2a.admission_lease import lease_of
from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
    canceled_status_event,
    completed_status_event,
    output_to_artifact_event,
    pending_calls_from_task,
    permission_pending_from_task,
    recovery_point_from_task,
    remote_output_to_artifact_event,
    result_to_status_event,
    submitted_task,
    wait_status_event,
    working_status_event,
)
from agent_runtime.adapters.inbound.a2a.protocol_adapter import (
    RemoteToolInputTargetMixed,
    _headers_of,
    client_ref_of,
    session_context_of,
    to_execution_context,
)
from agent_runtime.adapters.inbound.a2a.state_bridge import task_domain_state, to_domain_state
from agent_runtime.adapters.inbound.cooperative_cancel import CooperativeCancelReport
from agent_runtime.adapters.inbound.session_context import (
    record_inbound_request,
    snapshot_from_session_context,
)
from agent_runtime.adapters.log_call_identity import (
    bind_agent_identity,
    bind_call_identity,
)
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import PendingItemsMalformed, ResultTargetMixed
from agent_runtime.domain.result import (
    CANCEL_REASON_LOG,
    QueryChunk,
    ResponseMetadataRuleViolation,
    check_a2a_capacity,
)
from agent_runtime.domain.task.state_machine import TaskState as DomainTaskState
from agent_runtime.domain.task.state_machine import check_transition, is_terminal
from agent_runtime.domain.waiting.continuation import ResumeInput, can_continue
from agent_runtime.ports.interrupt import InterruptReason
from agent_runtime.ports.task_admission import ActiveTaskTracker, TaskAdmissionGate

_logger = logging.getLogger(__name__)

#: 未处理异常的对外固定文案（§10.5 裁定，对齐上游 Java 的 `Internal error`）。
#: **不写入异常原文**：处理器抛出的文本常含内部实现细节，而协议库会把它原样透传给调用方。
#: 原文只进日志。
INTERNAL_ERROR_MESSAGE = "Internal error"

#: 准入拒绝的固定文案，与准入中间件 503 响应体 `message` 逐字相同（详设 §4.5 第 5 点：
#: 晚到的执行器额度满时抛携带本文案的 `InternalError`，对应上游 Java
#: `A2AAgentExecutor.ADMISSION_REJECTED_MESSAGE`，`84cc33d6` 起取值如下）。
#: 文案是不透露内部细节的中性句，机器可读的拒绝原因只在 `businessCode`（§4.4）。
ADMISSION_REJECTED_MESSAGE = "Agent Runtime is temporarily unavailable"

#: 准入拒绝的机器可读原因，对齐 Java `TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED`。
#: 本侧额度只在执行器 `execute` 结束时归还，没有 Java 的「执行已结束、后果尚未落地」中间态，
#: 也没有事件安全检查，故另两个 businessCode（`EVENT_QUEUE_OVERLOADED`、
#: `EVENT_QUEUE_STATE_UNAVAILABLE`）在本侧不出现（详设 §4.4、§13）。
ADMISSION_REJECTED_BUSINESS_CODE = "CONCURRENCY_LIMIT_REACHED"

#: 执行器抛出的非协议异常被上游协议库包成内部错误时的正文前缀，逐字取自 a2a-java
#: 1.0.0.Final `DefaultRequestHandler` 执行体（`new InternalError("Agent execution failed: " + 原文)`）。
#: 本侧只在定向片段混用这一支照此包装（见 `_execute`）；其余未处理异常仍按
#: `INTERNAL_ERROR_MESSAGE` 兜底，不透传原文。
AGENT_EXECUTION_FAILED_PREFIX = "Agent execution failed: "


def _is_lifecycle(chunk: QueryChunk) -> bool:
    """是不是成员的生命周期边界帧（`node_start` / `node_end`）。

    ## 这一族**不上标准 A2A 出口**

    它是存量自定义 REST 那条 wire 上的形态（`.legacy-oracle/applications/
    a2a_service/orchestrator/handlers/remote_agent_handler.py` 的 `_emit_sub_task`），
    **上游 Java 两仓（`agent-runtime-java` 与 `agent-solution`）没有此类帧**。

    不滤掉，每次委派在本出口多出 2N 个正文为空的产物事件，彼此不可区分——那一侧既不像
    存量（存量的 A2A 面带全载荷），也不像上游（上游没有）。「生态融入」要的是同一份客户端
    换个 runtime 行为不变。

    **两条出口分别对齐各自有基线的那一方**：自定义 REST 照存量（发），
    标准 A2A 照上游（不发）。领域帧仍然带着它——投射规则属适配层，各自决定。
    沿革见台账 NAR-0029。
    """
    source = chunk.data.get("source")
    if not isinstance(source, dict):
        return False
    # **两个键位都认**：经转发钩子来的帧带 `type`、编排层直接构造的带 `event`；
    # 只认 `event` 会让协作式取消那一帧（走转发钩子、带 `type`）漏上这条 wire。
    # 沿革见台账 NAR-0030。
    return (source.get("event") or source.get("type")) in ("node_start", "node_end")


def _guarded(src, dst, task_id: str):
    """按领域状态机核对一次转移，返回新状态。

    ## 为什么是「记录」而不是「阻断」

    这道守卫的价值在于**让非法转移可见**：判定不被执行时，偏离会静默存在。

    **不阻断**：状态事件已经入队，此时抛错只会把一次可交付的执行变成一次失败，
    而对外兼容是首要原则。守卫的产出是日志读数，由它驱动修复，
    合法序列由判据（`test_a2a_executor.py`）锁住。

    `src` 为 `None`（新轮尚无状态，或协议状态翻译不出来）时不判——
    **无从判定不等于非法**，把它当非法会造出一片假告警。沿革见台账 NAR-0031。
    """
    if src is not None and dst is not None and not check_transition(src, dst):
        _logger.warning(
            "Task 状态转移不合法（已按既定语义放行，仅记录）：%s -> %s（任务=%s）",
            src.value, dst.value, task_id,
        )
    return dst if dst is not None else src


#: 自动续跑请求在服务端调用上下文里的标记键（`ServerCallContext.state`）。**只在服务端设**：客户端请求的
#: 调用上下文由协议库在服务端构造，客户端写不进这个键，冒充不了自动续跑。
BATCH_CONTINUATION_STATE_KEY = "runtime.remoteBatchContinuation"


#: 自动续跑等父任务停在要求输入的上限与轮询间隔，照上游 `A2ATaskContinuation` 的
#: `INPUT_REQUIRED_WAIT`（10 秒）与 `INPUT_REQUIRED_POLL_MS`（20 毫秒）。
CONTINUATION_INPUT_REQUIRED_WAIT_S = 10.0
CONTINUATION_INPUT_REQUIRED_POLL_S = 0.02
CONTINUATION_RETRY_BASE_DELAY_S = 1.0
CONTINUATION_MAX_ADMISSION_RETRIES = 5


def _is_batch_continuation(context: Any) -> bool:
    """这次执行是不是推送回调触发的自动续跑（调用上下文带 `BATCH_CONTINUATION_STATE_KEY`）。"""
    call_context = getattr(context, "call_context", None)
    state = getattr(call_context, "state", None)
    return isinstance(state, dict) and state.get(BATCH_CONTINUATION_STATE_KEY) is True


def _is_input_required(task: Any) -> bool:
    """现存 Task 可否续接——**判定交领域层，本处只做协议到领域的翻译**。

    改前这里直接对协议库的 protobuf 枚举判 `TASK_STATE_INPUT_REQUIRED`，
    而领域层的 `can_continue` 在产品代码里**零调用**。独立审计点破：
    同一条规则两个可独立漂移的实现，而内层那份怎么改都没有影响——
    这正是「领域核心在最内层」被违背的形态（导入方向没错，规则却长在外层）。

    现在：协议状态经 `state_bridge` 翻译成领域状态，可否续接由
    `agent_runtime/domain/waiting/continuation.py` 的 `can_continue` 说了算。
    """
    state = task_domain_state(task)
    return state is not None and can_continue(state)


def _is_terminal_task(task: Any) -> bool:
    """现存 Task 已是终态（完成、失败、取消、拒绝）——同样交领域层判（`is_terminal`），本处只做翻译。"""
    state = task_domain_state(task)
    return state is not None and is_terminal(state)


def _malformed_tool_view(request: Any) -> str:
    """客户端带的端侧工具面形态不合法时，返回**原因文本**；合法（或没带）返回空串。

    ## 为什么只判不抛

    形态不合法的处置照上游：任务落**失败终态**、原因进状态消息，而不是回协议错误。
    上游的同一道校验在框架适配件绑定端侧工具轨时执行（扩展实现
    `ClientToolRail.bind` → `parseVisibleTools` 抛 `IllegalArgumentException`，
    调用点 `JiuwenCoreAgentExtHandler.streamQuery`／`query`），此时 Task 已提交并进入
    执行中；核心实现 `A2AAgentExecutor.executeAdmitted` 与 `handleStreamingChunk`
    把它交给 `failAndDrain` → `AgentEmitter.fail(Message)`，状态消息正文是异常原文、
    元数据是结构化失败描述。失败终态由执行器 `_fail_before_execution` 统一落，
    本函数只负责判出原因。

    转成参数错误抛出，两处后果都与上游相反：失败终态的状态消息为空；协议库把这次异常
    缓存在该任务的在途对象上，客户端改对报文紧接着重交，拿到的仍是上一轮的旧错误文本。

    ## 为什么落在入站层

    判形态要用领域层的解析件；入站适配层是唯一在执行前、且对任何业务处理器都一视同仁
    的位置——落在某一个框架适配件里，换一个处理器这道校验就不在了。领域层不认识协议
    事件，出站的框架适配件也不该 import 协议库（同层横向依赖）。

    **原因文本原样带出**：形态不对与视图内重名的修法不同——一个改报文结构、一个去掉
    重复声明。丢掉原文，两条诊断就一模一样。沿革见台账 NAR-0032。
    """
    from agent_runtime.domain.client_tool_view import (  # noqa: PLC0415
        ToolViewMalformed,
        parse_client_tool_view,
    )

    try:
        parse_client_tool_view(request)
    except ToolViewMalformed as exc:
        return str(exc)
    return ""


#: 请求头里承载调用链标识的键，按下标顺序取第一个非空的（与自定义 REST 入口同源）。
_TRACE_HEADER_KEYS = ("x-trace-id", "x-request-id", "trace_id", "traceid")


def _trace_of(context: RequestContext) -> str:
    """从请求头取本轮调用的链路标识；没有就返回空串（轨迹链关闭时不生成，E7/E10）。"""
    headers = _headers_of(context)
    for key in _TRACE_HEADER_KEYS:
        value = headers.get(key)
        if value:
            return str(value)
    return ""


def _open_guardrail_scope(context: RequestContext) -> Optional[Any]:
    """按本次请求的会话标识登记护栏审计身份（§4.8.1，T68／T76）。

    身份字段的取法与 `to_execution_context` 同一处：租户取请求租户、其次总线信封租户，
    会话标识取 `context_id`（兼任框架会话键）。登记失败不拖住执行——审计身份缺失由
    消费侧降级处置（照上游 Java：记警告、字段取空串，不拒绝）。

    只在护栏启用时调用（调用方按编排器的 `guardrail_enabled` 判，§2.3.1、§4.8.1 状态表
    「入口受理请求，护栏未启用 → 未绑定」）。
    """
    try:
        from agent_runtime.adapters.guardrail_identity import (  # noqa: PLC0415
            build_guardrail_identity,
            ingress_tenant_of,
            open_guardrail_identity_scope,
        )

        ctx = to_execution_context(context)
        # 信封租户在**协议库调用上下文**的状态表里（总线桥接 `_call_context` 写入），
        # 不在 `RequestContext` 本身上：传 `RequestContext` 进去恒读不到，总线来的请求
        # 一律降级成 `default`（T76 总线格、T102）。
        tenant = getattr(ctx, "tenant_id", "") or ingress_tenant_of(getattr(context, "call_context", None))
        identity = build_guardrail_identity(
            tenant_id=tenant,
            # 调用链标识在入口这一处显式取（请求头），不靠在别的任务上下文里读变量：
            # 身份登记发生在请求处理器里，而日志上下文的绑定与它不是同一条上下文。
            # 请求没带就留空，审计照记并标记降级（§4.8.1，T68/T75）。
            trace_id=_trace_of(context),
            # 客户端引用取消息元数据的 `clientRef`（§4.8.1 字段表）；没带由构造件降级为 `unknown`。
            client_ref=client_ref_of(context),
            task_id=getattr(context, "task_id", "") or "",
            conversation_id=ctx.conversation_id,
        )
        return open_guardrail_identity_scope(identity)
    except Exception:  # noqa: BLE001 - 登记失败不拖住执行，消费侧按未登记降级
        _logger.debug("护栏身份登记失败（非致命）", exc_info=True)
        return None


def _open_guardrail_scope_for_request(ctx: Any) -> Optional[Any]:
    """按一个执行请求本身登记护栏审计身份（自动续跑用，`ctx` 是影子里存的原请求）。

    与 `_open_guardrail_scope` 的差别只在身份字段的来源：这一路没有入站请求，
    会话/租户/任务都取自原请求；调用链标识原请求没留（`ServeRequest` 不带该字段），
    故为空并标记降级。同样只在护栏启用时调用。
    """
    try:
        from agent_runtime.adapters.guardrail_identity import (  # noqa: PLC0415
            build_guardrail_identity,
            open_guardrail_identity_scope,
        )

        identity = build_guardrail_identity(
            tenant_id=getattr(ctx, "tenant_id", "") or "",
            trace_id="",
            task_id=getattr(ctx, "task_id", "") or "",
            conversation_id=getattr(ctx, "conversation_id", "") or "",
        )
        return open_guardrail_identity_scope(identity)
    except Exception:  # noqa: BLE001 - 登记失败不拖住执行，消费侧按未登记降级
        _logger.debug("护栏身份登记失败（非致命）", exc_info=True)
        return None


class A2AAgentExecutor(AgentExecutor):
    """把 A2A 请求桥接到 ServeOrchestrator（单 Agent）。"""

    def __init__(
        self,
        orchestrator: Any,
        *,
        session_store: Any = None,
        agent_id: str = "",
        round_lookup: Any = None,
    ) -> None:
        self._orchestrator = orchestrator
        # 会话上下文写侧（Feat-Func-004b §2.3.1.1）。未注入即不写——
        # 那是「宿主没配共享存储」，不是错误。
        self._session_store = session_store
        # 存量写入该键时 `agent_id` 取自本进程的服务身份配置，报文片段里没有它。
        self._agent_id = agent_id
        # 批二：轮次读面（`async (task_id) -> int`，执行树装饰器的 current_round）。
        # 用于执行 task 内的轮次预置；未注入（批二关闭）即不预置、turn_index 缺省。
        self._round_lookup = round_lookup
        # **本轮已落终态的上下文标识集合**（详设 §2.3.5 / T05 第二格）：两条取消通道
        # （客户端 `CancelTask` 端点、执行方取消帧）与所有终态落点共用它判「终态已发出」，
        # 后到者忽略并记警告、不双发终态。键是上下文标识（与取消通道同键）；每轮收尾
        # 在 `execute` 的 `finally` 里 discard，不跨轮、不跨任务留存。
        self._terminal_landed: set[str] = set()

    def _guardrail_enabled(self) -> bool:
        """所收编排器是否启用了护栏（§2.3.1：`getattr(self._orchestrator, "guardrail_enabled", False)`）。

        每次受理时读，不在构造时缓存：开关的唯一来源是编排器（`ServeOrchestrator.guardrail_enabled`）。
        编排器没有这个属性（宿主自带的编排器、判据替身）按未启用处理。
        """
        return bool(getattr(self._orchestrator, "guardrail_enabled", False))

    async def execute(self, context: RequestContext, event_queue: EventQueue) -> None:
        """执行一次调用。

        **未处理异常在此兜底为固定文案**（§10.5 的裁定）：协议库把处理器抛出的异常
        消息原样透传到对外错误响应，处理器的异常文本常含内部实现细节。
        转成携带固定文案的协议错误后再抛，协议库收到的已是协议错误，按其既有规则映射即可。

        **改的是「抛什么」，不是「协议库怎么映射」**——§3.2 那条「主入口的错误映射一律由
        协议库承担」的红线不受触碰。上游 Java 在控制器层做同一件事（`A2aJsonRpcProtocol.java`
        的 `internalErrorResponse`，固定文案 `Internal error`），语义等价。
        """
        # **受理即绑定关联标识**（`CL-d8f7165a3839`）：此后该请求内的每一条日志
        # 都自动带上 task 与 context，调用点一个字都不用写——逐处手写必然会漏。
        # 沿革见台账 NAR-0033。
        bind_call_identity(
            task_id=str(getattr(context, "task_id", "") or ""),
            context_id=str(getattr(context, "context_id", "") or ""),
        )
        # **agent 身份也在受理点绑**：它虽在装配期就确定，却不能存在任何
        # 进程级位置——同进程允许并存多套 runtime（详设 `Feat-Func-000b` 的 V3
        # 验收项），而进程级的存法只有一份，后装配的那套会覆盖先装的。
        #
        # 装配期绑一次不够：装配跑在装配协程的上下文里，而请求由 ASGI 服务器
        # 在另一个上下文里创建，那里读不到装配期绑的值。沿革见台账 NAR-0034。
        bind_agent_identity(self._agent_id)
        # **额度租约（Feat-DFX-002b，详设 §4.5）**：从调用上下文取租约并接管——
        # 额度归还点在任务执行结束（本方法 `finally`），不是 HTTP 响应结束：
        # `execute` 返回的时刻就是任务落终态、停在要求输入、失败或被取消
        # 之后，与上游 Java `executeRequest` 的 `finally` 同位。调用上下文
        # 里没有租约（总线入口、自动续跑等不经中间件的调用）时不动额度：
        # 自动续跑由 `A2ATaskContinuation` 自己占用并自己在执行结束后归还。
        lease = lease_of(getattr(context, "call_context", None))
        # Feat-DFX-003b §4.8.1：护栏审计身份按**会话标识**登记，请求结束撤销。
        #
        # **不绑执行上下文变量**：框架把智能体循环放在入口之前建好的任务组里，入口绑的
        # 上下文变量传不到护栏回调（回调读到 None）。能跟到回调里的只有
        # 会话——照上游 Java `GuardrailAuditScope` 按会话登记、回调按所在会话查表。
        #
        # **护栏未启用不构造身份**（§2.3.1 入站适配层、§4.8.1 状态表）：开关取所收编排器的
        # 只读属性 `guardrail_enabled`，不另设构造形参；未启用的部署这一步零开销、不登记、
        # 不记降级。上游 Java 在处理器里无条件登记（`JiuwenCoreAgentExtHandler.streamQuery` 调
        # `GuardrailAuditScope.open`），这里按详设取「未启用不登记」。沿革见台账 NAR-0035。
        scope = _open_guardrail_scope(context) if self._guardrail_enabled() else None
        # 执行内部另开的登记（自动续跑用的是影子里存的原请求，会话标识与本次入口不同），
        # 统一由这里撤销：它们的存活期与本轮执行一致，不能随内层函数返回就关掉。
        extra_scopes: list[Any] = []
        # **每轮起始自清**（Feat-DFX-003b §2.3.5 / T05）：「终态已发出」标志不只由
        # execute() 内落点置位，`cancel()` 端点的 `_land_cancel` 也置位，而 `cancel()` 可在
        # 没有任何一轮在跑时被调（任务挂在 INPUT_REQUIRED、客户端取消）；那次没有
        # execute() 的 finally 来 discard，标志残留，会误挡同一会话下一轮的正常取消
        # （取消帧被共享检查挡、客户端取消在 `_land_cancel` 第一道守卫就 early-return）。
        # 每轮起始自清让标志真正按轮；finally 的 discard 保留（它清的是本轮末尾的清理）。
        self._terminal_landed.discard(getattr(context, "context_id", "") or "")
        try:
            if lease is not None and not lease.adopt() and not await lease.reacquire():
                # **任务停在 INPUT_REQUIRED 或已是终态时不抛错、不产事件，直接返回**（Feat-DFX-002b §8
                # 「手动续传遇额度耗尽：Task 保持 INPUT_REQUIRED，不恢复、不占额度」；上游 FEAT-063
                # 「续传被拒绝时不得改变原 Task 状态」）：这是续传请求在上一轮仍在执行时到达、兜底先还了
                # 额度、执行器晚到的那条路径——客户端早已拿到响应，503 发不出去；抛错则协议库把任务落成
                # FAILED。拒绝记录（`task_rejected`）已在 `reacquire` 里记过。这条路径 Java 没有（Java 不在
                # 响应收尾时兜底归还），属 Python 侧独有，登记见详设 §13。沿革见台账 NAR-0036。
                current = getattr(context, "current_task", None)
                if _is_input_required(current) or _is_terminal_task(current):
                    return
                # 租约已被中间件兜底归还而执行器晚到、重新占用又遇额度满：
                # 处理器不运行，抛携带固定文案与 `businessCode` 的内部错误（详设 §4.5 第 5 点，
                # 对应 Java「接管不到则自己占用」被拒那一支：`A2AAgentExecutor.admissionError`）。
                # **`data` 是 JSON-RPC 标准的应用错误详情位**：协议库把 `A2AError.data`
                # 原样填进 `error.data`（读码），对外键名因此是 `data` 而非 `details`。
                raise InternalError(
                    ADMISSION_REJECTED_MESSAGE,
                    {"businessCode": ADMISSION_REJECTED_BUSINESS_CODE},
                )
            await self._execute(context, event_queue, extra_scopes=extra_scopes)
        # **取消不必单列一支**：`asyncio.CancelledError` 继承 `BaseException`，
        # 下面的 `except Exception` 本就捕不到它，它会原样上抛——那正是要的行为
        # （取消不是故障，包成内部错误会把一次正常的协作式取消报成服务端故障）。
        # 若将来把下面改成 `except BaseException`，这条豁免要重新显式写回来。
        except Exception as exc:  # noqa: BLE001  兜底正是本方法的职责
            if isinstance(exc, A2AError):
                # 协议错误原码原文透传：这类由开发者刻意构造，内容可控，
                # 且其码值与文本是协议的一部分，调用方据此定位问题。
                # **判据锁的是这一条**：包成固定文案会把定位信息一并丢掉。
                raise
            # **必须带任务标识**：对外只给固定文案（无定位信息，那是有意的），
            # 于是这行日志成了**唯一的定位入口**。不带标识时，运维拿着用户报的
            # task_id 在日志里找不到对应那一条——一次故障的定位从「查一行」
            # 变成「按时间窗猜」。
            #
            # 取值与本类其余各处同源（`_execute` 里的 `getattr(context, ...)`），
            # 且不因取不到而中断兜底——兜底路径本身不能再抛。
            _logger.exception(
                "处理器未处理异常，对外返回固定文案：task=%s context=%s",
                getattr(context, "task_id", "") or "-",
                getattr(context, "context_id", "") or "-",
            )
            raise InternalError(INTERNAL_ERROR_MESSAGE) from exc
        finally:
            # 执行内部另开的登记（自动续跑按原请求的会话那份）与入口这一份一并撤销：
            # 同会话嵌套登记的乱序撤销语义已由判据守着（先结束的那次不会抹掉后登记的）。
            for extra in extra_scopes:
                extra.close()
            if scope is not None:
                scope.close()
            # 本轮已结算：清掉「终态已发出」标志，不跨轮、不跨同一会话的后续重发留存。
            # 端点取消若在本轮结算后才到，标志已清、会照旧落态——那是「已完成任务收到
            # 取消」的既有行为，本修复不改变它（见提交说明披露）。
            self._terminal_landed.discard(getattr(context, "context_id", "") or "")
            # 归还已占用的额度（接管或重新占用都算）：任何分支下，占用过就
            # 归还恰一次（详设 §4.5 第 6 点；幂等与并发裁决在租约状态机里）。
            if lease is not None:
                await lease.release()

    async def _preset_round(self, task_id: str, current_task: Any) -> None:
        """按与开轮点同一数据源预置本次执行的轮次序号；预置失败不阻断执行。"""
        # 批二（turn_index 确定性）：轮次预置。开轮点跑在事件**消费**协程
        # （任务 save 由消费侧触发），chain span 起跑在本执行 task——两边是
        # ContextVar 独立副本，消费侧的开轮写入到不了这里（黑盒 E2E 抓到
        # A2A chain 恒缺 cascade.turn_index，REST 单协程链则正常）。此处按
        # 与开轮点**同一数据源**（装饰器的内存面 + Redis 轮次记录）预置同一
        # 规则的值：新任务=1、续接=已开轮次+1——开轮点随后写入的是同一个数，
        # 不引入第二套算法。**重投（在途任务再交付）预置当前在途轮次**——
        # 该次执行属于已开的那一轮（开轮点对 WORKING→WORKING 不开新轮）。
        # 预置失败不阻断执行，turn_index 缺省。
        if self._round_lookup is not None and task_id:
            try:
                from agent_runtime.adapters.trajectory_context import (  # noqa: PLC0415
                    set_current_round,
                )

                if current_task is None:
                    set_current_round(1)
                elif _is_input_required(current_task):
                    set_current_round(int(await self._round_lookup(task_id) or 0) + 1)
                else:
                    _inflight = int(await self._round_lookup(task_id) or 0)
                    if _inflight > 0:
                        set_current_round(_inflight)
            except Exception:  # noqa: BLE001
                _logger.warning("轮次预置失败（task=%s），cascade.turn_index 缺省", task_id)

    async def _execute(
        self, context: RequestContext, event_queue: EventQueue, extra_scopes: Optional[list] = None
    ) -> None:
        try:
            ctx = to_execution_context(context)
        except (ResultTargetMixed, RemoteToolInputTargetMixed) as exc:
            # **定向与不定向的文本片段混用 → 照上游抛内部错误**（FEAT-009，用户裁定
            # 「照 Java 回 -32603」）。两个异常分别来自端侧工具结果与远端定向续轮输入的片段解析，
            # 上游是同一处（`extractText`），正文同为 `REMOTE_TOOL_INPUT_TARGET_MIXED`，处置一致。
            # 上游 `A2AAgentExecutor.execute` 第一步 `toServeRequest` →
            # `A2AProtocolAdapter.extractText` 抛 `REMOTE_TOOL_INPUT_TARGET_MIXED`，发生在
            # `submit` 之前；协议库把它包成 `InternalError("Agent execution failed: ...")`，
            # 调用方收到 `-32603`，`TaskManager` 把现存任务转为失败、状态消息为空。
            # 本侧抛同一个内部错误，失败终态由 Python 协议库落（`ActiveTask._mark_task_as_failed`，
            # 同样不带状态消息）；本方法不入队任何事件——新任务此时尚未提交，与上游一样不留任务。
            #
            # 上游**没有**协议库之前的同类守卫，JSON-RPC 路由与总线入口都走到这里，两条同一结果。
            # 已知后果（我方判断：照上游行为，不在本侧绕开）：Python 协议库把这次异常缓存在在途
            # 任务对象上，在途对象回收之前同一任务上紧接着的重交读到的仍是这次的错误——那是协议库
            # 的缺陷，另行上报。沿革见台账 NAR-0037。
            _logger.warning(
                "续接消息里定向与不定向的文本片段混用，业务处理器未启动：task=%s",
                getattr(context, "task_id", "") or "-",
            )
            raise InternalError(f"{AGENT_EXECUTION_FAILED_PREFIX}{exc}") from exc

        malformed = _malformed_tool_view(ctx)
        if malformed:
            await self._fail_before_execution(context, event_queue, malformed)
            return
        task_id = getattr(context, "task_id", "") or ""
        context_id = getattr(context, "context_id", "") or ""

        # 把上游带来的会话上下文落到共享键，供本节点的南向复用（§2.3.1.1）。
        # **只搬运不现造**：报文没带该片段就不写——现造会把「本节点收到的 A2A 报文」
        # 当成「最初的上游请求」记下去，那两者不是一回事。
        snapshot = snapshot_from_session_context(
            session_context_of(getattr(context, "message", None)), agent_id=self._agent_id
        )
        # ③ 级续轮复用的写侧：快照的 trace_id **以载体归一结果为准**——与 REST 入口同一裁定
        # （归一动作只在中间件一处，快照落归一后的值）。直连入口（报文无 session_context 片段）
        # 也要写快照，否则续轮 ③ 级查快照恒 miss、每轮各生成一条新 trace，而「多轮
        # trace_id 一致」是硬约束；故此时只落归一后的 trace_id 与 agent_id——
        # headers/params/body 三项留空（本轮本就没有可搬运的上下文，南向读取
        # 与缺键同表现），写入仍走 SETNX 首轮写、续轮只读。沿革见台账 NAR-0038。
        from agent_runtime.adapters.trajectory_context import get_carrier  # noqa: PLC0415

        _carrier = get_carrier()
        _normalized_trace_id = _carrier.trace_id if _carrier is not None else ""
        if snapshot is not None:
            if _normalized_trace_id:
                snapshot["trace_id"] = _normalized_trace_id
            await record_inbound_request(self._session_store, context_id, snapshot)
        elif _normalized_trace_id:
            from agent_runtime.adapters.inbound.session_context import (  # noqa: PLC0415
                build_snapshot,
            )

            await record_inbound_request(
                self._session_store,
                context_id,
                build_snapshot(agent_id=self._agent_id, trace_id=_normalized_trace_id),
            )

        # 续接路由（Feat-Func-008b §4.2）：现存 Task 处 INPUT_REQUIRED 且同 Task 消息 → 判为续接，
        # 否则常规执行。**判据是 Task 状态本身**，不是任何独立的等待点记录——runtime 不持有
        # 等待点存储（§5）。Task 状态由 DefaultRequestHandler 从 TaskStore 取回塞入
        # context.current_task；「单等待点推进一次」由状态机转移守卫提供（§4.2.3）：
        # 第一条续接把 Task 推离 INPUT_REQUIRED，第二条按当时状态处理。
        # 本轮是否因协作式取消（关停排水、按会话取消）而收束。**每请求一个实例**，
        # 随本轮结束回收——不是跨请求状态。与自定义 REST 入口同形。
        cancel_report = CooperativeCancelReport()
        # 响应元数据（Feat-Func-001b §4.3）：三个取流入口共用的局部变量，回调写入；
        # 单写者（回调所在任务）。流结束、未出终态、未取消且非空时，随补的完成态上线。
        response_metadata: dict[str, Any] = {}
        current_task = getattr(context, "current_task", None)
        await self._preset_round(task_id, current_task)
        if _is_batch_continuation(context):
            # **推送回调触发的自动续跑**（待修清单 N62，`A2ATaskContinuation` 入队）：没有入站消息，
            # 只在父任务仍停在要求输入、且有已全部落定的批次可恢复时才跑；否则一个事件都不发、直接返回——
            # 首轮或客户端续接已经以批次结果恢复过本地智能体时，续跑不能再改写任务状态。
            ready = (
                await self._orchestrator.claim_ready_batch(ctx) if _is_input_required(current_task) else None
            )
            if ready is None:
                _logger.info("自动续跑时父任务已不在等待批次结果，不续跑：task=%s", task_id)
                return
            # **以影子里存的原请求恢复本地智能体**，照上游 `recoverShadow` →
            # `RemoteInvocationBatchMapper.continuationRequest` →
            # `A2AAgentExecutor.continueTask(ctx, request, …)`：本次执行没有入站消息，由续跑入口的
            # 系统调用上下文现造的执行请求是匿名身份、非流式、没有消息；本地智能体拿到的身份与
            # 客户端手动续接同一等待点时不同，原请求为流式时失败文案也分错一支。
            # 影子里没存原请求（旧版写入的影子）时照旧用现造的那一份（上游同样回落）。
            # 沿革见台账 NAR-0039。
            if ready.request is not None:
                ctx = ready.request
                # **续跑按原请求的会话重新登记**：本轮入口的会话标识来自现造的系统调用
                # 上下文，与影子里那次请求的会话不是同一个；不另行登记，这一轮护栏回调
                # 按会话查表就查不到，审计记录整体降级（租户/任务全空）。护栏未启用时不登记。
                resume_scope = _open_guardrail_scope_for_request(ctx) if self._guardrail_enabled() else None
                if resume_scope is not None:
                    if extra_scopes is None:
                        # 调用方没给收集清单就没有撤销点：当场撤销，宁可这一轮少登记，
                        # 也不把句柄丢掉、让它在表里永久留着（静默泄漏）。
                        _logger.warning("续跑登记无撤销点，当场撤销：task=%s", task_id or "-")
                        resume_scope.close()
                    else:
                        extra_scopes.append(resume_scope)
            stream = self._orchestrator.resume_ready_batch(
                ctx,
                ready,
                on_cooperative_cancel=cancel_report.mark,
                on_response_metadata=response_metadata.update,
            )
        elif _is_input_required(current_task):
            # **锚点由 runtime 自持并找回**，客户端带不带都能续接（008 §13.1 的 O2）：
            # 权威「不新增、不收紧客户端请求格式」使得要求客户端带锚点即为收紧，
            # 「同 Task 的合法消息必须被视为续接」使得不带锚点也必须能续接。
            #
            # 客户端若在自己的请求里带了同名键，**不采信**——那是它伪造的，
            # 采信它等于把续接位置的控制权交给客户端。此处只从 Task 上找回。
            recovery_point_id = recovery_point_from_task(current_task)
            # **端侧工具的待决集合同样从 Task 上找回**（FEAT-009），与锚点同一条消息、
            # 同一个中断键。客户端按调用标识定向交回的结果只在有待决集合时才交下去——
            # 别的等待点（用户交互、工作流节点）不认这种定向，照旧按文本续接，
            # 与上游只在端侧工具续接时才转换定向结果一致（`ClientToolRail.convertTargetedResults`）。
            #
            # **待决项形态不合法 → 本轮落失败终态，业务处理器不启动**。能走到这里的正常形态有两种，
            # 写出时都照上游不拦：同一轮端侧工具中断与其他中断混在一个等待点上，以及模型在同一轮
            # 给两次端侧工具调用发出相同的调用标识。续接时照上游 `ClientToolRail.parsePending`
            # 拒绝，状态消息为异常原文（「Mixed interrupt kinds are not supported」、
            # 「Duplicate pending toolCallId: <标识>」）；上游 A2A 执行件经 `failAndDrain` 落失败，
            # 与本侧 `_fail_before_execution` 同一状态序列（执行中之后失败）。缺标识或工具名只在
            # 存储被改坏时出现，同一出口。
            try:
                pending_calls = pending_calls_from_task(current_task)
            except PendingItemsMalformed as exc:
                await self._fail_before_execution(context, event_queue, str(exc))
                return
            targeted = (
                ctx.metadata.get(ServeRequest.TARGETED_RESULTS_META_KEY) or {}
                if pending_calls
                else {}
            )
            # **权限确认的待决清单**（详设 §4.6.4）：与端侧工具那条同源——都从存储里的
            # Task 的中断值解析（`permission_pending_from_task` → 领域层 `permission_pending_of`），
            # 客户端带来的同名键不采信。不注入时编排层拿到的清单恒空，确认载荷一律过不了来路
            # 校验的第三条：用户点了允许，系统当普通续接处理。
            # 位置就在 `current_task` 已取出、`begin_turn` 不适用（协议入口的 Task 由协议库管）
            # 之处。沿革见台账 NAR-0040。
            permission_pending = permission_pending_from_task(current_task)
            stream = self._orchestrator.resume_query(
                ctx,
                ResumeInput(
                    user_supplement=ctx.last_user_query(),
                    recovery_point_id=recovery_point_id,
                    # 续接消息自带的 Part 与文本同源取自本轮消息（FEAT-036 R-RT-1）。
                    parts=tuple(ctx.last_user_parts()),
                    keyed_results=dict(targeted),
                    pending_calls=pending_calls,
                    permission_pending=permission_pending,
                ),
                on_cooperative_cancel=cancel_report.mark,
                on_response_metadata=response_metadata.update,
            )
        else:
            stream = self._orchestrator.stream_query(
                ctx,
                on_cooperative_cancel=cancel_report.mark,
                on_response_metadata=response_metadata.update,
            )

        #: 本轮是否已发过**任何**状态事件（含 `INPUT_REQUIRED` 这类非终态）：只服务流末
        #: 「要不要补 `COMPLETED`」这一件事。
        emitted_terminal = False
        #: 本轮是否已落**终态**（`FAILED`／`CANCELED` 等）。与 `emitted_terminal` 分开：
        #: 等待点（`INPUT_REQUIRED`）会置前者、不置后者，两者压在一个变量上时终态守卫
        #: 与「要不要补 COMPLETED」互相污染（守卫判据因此必须再叠一层 `is_terminal(state)`）。
        terminal_landed_this_round = False
        final_answer = ""
        # 完成信号的正文只作回落（Feat-Func-002b §4.4，经用户批准）：存量 A2A 的 COMPLETED 正文
        # 取 `final_answer_chunk or final_answer_end`，本版保持「终答优先、完成正文回落」——只在
        # 宿主只发带正文的 completed、不发终答的角落里比存量多给一段正文，且不违反对外兼容原则。
        # 沿革见台账 NAR-0041。
        completion_text = ""
        # **执行开始前就入队 Task**（§2.3.5 必须-6，权威 `CL-fd6ac5dbbeba` MUST）。
        #
        # 两件事都靠它：
        #
        # 其一，**首个状态事件之前必须已有 Task**——协议库要求 executor 承担 Task 的创建，
        # 未入队就发状态更新事件会抛协议错误。多数流以内容帧开头，而协议库在产物事件上
        # 不做此校验，所以只有首帧即为中断或错误时才撞上它。
        #
        # 其二，**携带回调配置的调用要尽快返回任务表面，不阻塞等最终结果**。
        # 协议库的同步入口等到 executor 入队第一个事件才返回
        # （`a2a-sdk 1.0.0 · server/agent_execution/agent_executor.py` 的 execute 契约说明）。
        # 只在首个状态事件时才建 Task 的话，内容帧走产物分支不建，处理器思考期间零事件入队，
        # 协议库一直等，**立即返回退化为阻塞**；前置入队后该等待即刻结束。
        #
        # 续接（`current_task` 已存在）时不重复入队——那条路径上 Task 由前一轮建过。
        # 沿革见台账 NAR-0042。
        task_enqueued = current_task is not None
        # **转移守卫的起点**：新轮从无到 SUBMITTED，续接轮从现存 Task 的状态起。
        # 守卫本身在领域层（`domain/task/state_machine.py` 的 `check_transition`），
        # 此处只负责把协议状态翻译过去、并在越界时留下读数。
        state = task_domain_state(current_task)
        if not task_enqueued:
            await event_queue.enqueue_event(
                submitted_task(task_id=task_id, context_id=context_id)
            )
            state = _guarded(state, DomainTaskState.SUBMITTED, task_id)
            task_enqueued = True
        # **WORKING 无条件发，新轮与续接轮都发**——照上游
        # （`A2AAgentExecutor.java` 的 `execute`：`if (task == null) { emitter.submit(); }`
        # 之后 `emitter.startWork();` **在 if 之外**）。
        #
        # 改前的真实状态序列是 `SUBMITTED → COMPLETED`，多轮场景是
        # `SUBMITTED → INPUT_REQUIRED`——后者被我方自己的转移守卫判为非法，
        # 而权威要求「至少应经过 submitted/working」与多轮
        # `WORKING -> INPUT_REQUIRED -> WORKING`。
        await event_queue.enqueue_event(
            working_status_event(task_id=task_id, context_id=context_id)
        )
        state = _guarded(state, DomainTaskState.WORKING, task_id)
        # 本轮的中断：**不分类别收齐到流结束，再合成一个等待点发出**——照上游
        # `JiuwenCoreAgentHandler.streamQuery`（中断帧收进列表，流结束后经 `normalizeInterrupts`
        # 只发一次）。理由与形态见 `chunk_mapper.wait_status_event`。
        #
        # 逐帧发时，一轮两个一般中断会让非流式客户端拿到第一个、Task 上留下第二个，客户端对
        # 第一个提示的回答被交到第二个等待上。等待事件在流结束时发出：同一轮里中断之后若还有
        # 内容帧，内容帧排到等待事件之前（上游同样如此）。沿革见台账 NAR-0043。
        waits: list[QueryChunk] = []
        #: 本轮是否已见取消帧（Feat-DFX-003b §4.2.2 第 5 行）。见帧之后**排空并忽略**其余帧，
        #: 不再投影中断、内容、远端输出，也不再补 `COMPLETED`。
        cancelled_here = False
        async with aclosing(stream):
            async for chunk in stream:
                if cancelled_here:
                    # 取消生效后任何后续帧都不改变终态（详设 §2.3.5 状态表）。
                    continue
                if chunk.type == QueryChunk.TYPE_CANCEL:
                    if terminal_landed_this_round or context_id in self._terminal_landed:
                        # **取消输给已发出的终态**（详设 §2.3.5 边界条件）：本轮已经落了
                        # `FAILED`（错误帧）或 `CANCELED`（取消端点）并入了队，再入一条取消态
                        # 就是覆盖——客户端按最后一个事件读到取消，而这一轮其实是失败的。
                        # 与 REST 侧同样处置：记警告、按已发终态结算。
                        # 仍通知编排层停流（那是「别再往下跑」，与落态是两件事），只是不再落态。
                        # 第二个条件是共享标志：客户端取消端点先落了终态（本循环的本地
                        # `emitted_terminal` 看不到它）时，取消帧后到也必须被这道守卫挡住。
                        # 沿革见台账 NAR-0044。
                        await self._orchestrator.cancel_active(
                            context_id, reason=InterruptReason.USER_REQUEST
                        )
                        _logger.warning(
                            "取消帧到达时本轮终态已发出（%s），按已发终态结算：task_id=%s "
                            + CANCEL_REASON_LOG,
                            state,
                            task_id,
                            context_id,
                            chunk.cancel_reason,
                        )
                        cancelled_here = True
                        continue
                    # **拦截点必须在映射件之前**：`chunk_mapper.result_to_status_event` 对取消帧
                    # 返回空（它只认错误与中断），落到 `else` 分支就等于这一帧被静默丢弃、
                    # 流结束后再补一个 `COMPLETED`——取消在生产上表现为「跑完了」。
                    #
                    # 动作与客户端 `CancelTask` 同一份（`_land_cancel`）：标准取消语义须被复用。
                    await self._land_cancel(
                        task_id=task_id, context_id=context_id, event_queue=event_queue
                    )
                    cancelled_here = True
                    emitted_terminal = True
                    terminal_landed_this_round = True
                    state = _guarded(state, DomainTaskState.CANCELED, task_id)
                    # 原因只进日志（详设 §4.2.3 第 637 行）：一条信息级，含会话标识与原因，
                    # 不截断、不解析、不上 wire。会话标识用上下文标识——取消通道的键就是它。
                    _logger.info(
                        "本轮迁取消终态：task_id=%s " + CANCEL_REASON_LOG,
                        task_id,
                        context_id,
                        chunk.cancel_reason,
                    )
                    continue
                if chunk.type == QueryChunk.TYPE_INTERRUPT:
                    waits.append(chunk)
                elif chunk.type == QueryChunk.TYPE_CHUNK:
                    # 内容帧（含终答）→ artifact；终答文本另记，随流结束的终态上线。
                    # **按事件名判，不按旧标记**（§4.4）：终答块与完成信号是两种块。
                    if chunk.is_answer:
                        final_answer = chunk.content
                    elif chunk.is_completion and chunk.content:
                        completion_text = chunk.content
                    await event_queue.enqueue_event(
                        output_to_artifact_event(chunk, task_id=task_id, context_id=context_id)
                    )
                elif chunk.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT and not _is_lifecycle(chunk):
                    # **远端成员的过程输出也出帧**，照上游映射为带来源元数据的 artifact；
                    # 状态映射对该类型返回空，落进下面那一支就被静默丢弃。理由与形态见
                    # `chunk_mapper.remote_output_to_artifact_event`。
                    #
                    # **不记终答**：它是嵌套调用的进展，不是本智能体的终局结果
                    # （上游 `ChunkMapper.java` 的 `isTerminalResult` 显式排除）。
                    # 沿革见台账 NAR-0045。
                    await event_queue.enqueue_event(
                        remote_output_to_artifact_event(
                            chunk, task_id=task_id, context_id=context_id
                        )
                    )
                else:
                    status_event = result_to_status_event(chunk, task_id=task_id, context_id=context_id)
                    if status_event is not None:
                        _dom_state = to_domain_state(status_event.status.state)
                        incoming_terminal = _dom_state is not None and is_terminal(_dom_state)
                        if incoming_terminal and terminal_landed_this_round:
                            # **本次执行已落过终态，后到的错误帧不再落一条**（上游 `StreamingState.decided()`：
                            # 失败之后的帧一律不处理）。判的是本次执行的局部状态，入队成功之后才算落定——
                            # 不查跨任务共享的标志、不在入队前预置（两者在真实取消次序与同会话并发下各有回归，
                            # 见 !881 检视 A3 的撤回）。不挡的话第二个 `FAILED` 覆盖已对外给出的失败消息与结构化错误。
                            _logger.warning(
                                "本次执行已落终态（%s），后到的错误帧不再落一条：task_id=%s", state, task_id
                            )
                            continue
                        await event_queue.enqueue_event(status_event)
                        state = _guarded(state, _dom_state, task_id)
                        emitted_terminal = True
                        # 落的是真终态（错误帧的 FAILED 等经此分支）才置位；等待点
                        # （INPUT_REQUIRED）不是终态，不置位——它后面还要被续接推走。
                        if incoming_terminal:
                            terminal_landed_this_round = True
                            self._terminal_landed.add(context_id)

        if waits:
            if cancel_report.cancelled or (state is not None and is_terminal(state)):
                # **已失败或被取消就不再挂起**：失败是终态，其后再发等待事件是非法转移；
                # 显式取消时取消端点已落过取消态，再发等待事件会把它覆盖成「要求输入」。
                # 上游同样如此：错误帧一到即返回、收齐的中断不再发，被取消时也不发。
                # 沿革见台账 NAR-0046。
                _logger.info(
                    "本轮已%s，%d 个中断不再投影为等待点：task_id=%s",
                    "取消" if cancel_report.cancelled else "进入终态",
                    len(waits), task_id,
                )
            else:
                status_event = wait_status_event(waits, task_id=task_id, context_id=context_id)
                await event_queue.enqueue_event(status_event)
                state = _guarded(state, to_domain_state(status_event.status.state), task_id)
                emitted_terminal = True

        # **完成 = 流正常结束**（002 §2.4：无 COMPLETED 帧类型）。未产 interrupt/error 终态时，
        # executor 补 COMPLETED 并**随带终答文本**——避免 Task 悬挂，且终答不丢（002 §4.1 红线）。
        #
        # **协作式取消不在此列**。关停排水取消时流同样是「正常退出」（编排层见到取消标志即
        # `break`），被同一个条件罩住就会**把被服务端掐断的执行补成了跑完了**。
        #
        # 权威对这一场景另有定性：L1 物理视图的关停排水一节写「宿主进程正常关闭｜在关闭
        # 排水窗口内等待在途执行结束；默认 InMemory **未完成 Task** 不具备跨重启恢复保证，
        # Redis-backed TaskStore 可保留**已写入的** Task 快照」——被掐断的执行是「未完成」，
        # 权威只承诺保留已写入的快照，不要求补终态。同节明写不提供跨进程执行迁移、
        # 事件队列恢复或平台级排水协调。
        #
        # 与「避免 Task 悬挂」并不矛盾：正常结束时悬挂是纯缺陷（没有任何东西会再来收尾），
        # 关停后停在执行中则是权威接受的形态，且已作为「执行中 Task 的静默消失」
        # 一条路径登记在数据架构视图。
        # **两种取消理由都不补帧，但理由不同**：
        #   · 进程关停——轮次未完成，上位把在途 Task 定性为「未完成」，补终态是造假象
        #   · 显式取消——取消端点已经落过 `CANCELED`，再补完成态会把它**覆盖**掉，
        #     客户端按最后一个事件读到的是「完成」
        #
        # **本处判 `cancelled`（四种理由全收），自定义 REST 入口判 `settles_normally`
        # （只有主动取消照常结算）——两者不同是有意的**：
        # 本入口在主动取消下同样不补帧，因为取消端点已经落过终态了（补了会覆盖）；
        # 而 REST 入口的取消端点走的是另一条落态路径（任务绑定件），
        # 那一侧主动取消时本轮照常结算不会冲突。沿革见台账 NAR-0047。
        if cancel_report.cancelled:
            _logger.info(
                "本轮被协作式取消（理由=%s），不补终态：task_id=%s",
                cancel_report.reason, task_id,
            )
        elif not emitted_terminal:
            # A2A 承载限制（DP-5）：整数无损转双精度 + 嵌套 ≤ 32 层。
            # 只在 A2A 入站适配层查；REST/query 路径不经此处。
            # 违反走现有失败路径（result_to_status_event），与提供者缺陷失败逐字一致。
            if response_metadata:
                try:
                    check_a2a_capacity(response_metadata)
                except ResponseMetadataRuleViolation as exc:
                    _failed_ev = result_to_status_event(
                        QueryChunk.of_error(f"响应元数据提供者：{exc}"),
                        task_id=task_id, context_id=context_id,
                    )
                    if _failed_ev is not None:
                        await event_queue.enqueue_event(_failed_ev)
                        _guarded(state, to_domain_state(_failed_ev.status.state), task_id)
                        self._terminal_landed.add(context_id)
                    return
            await event_queue.enqueue_event(
                completed_status_event(
                    task_id=task_id, context_id=context_id,
                    answer=final_answer or completion_text,
                    response_metadata=response_metadata,
                )
            )
            _guarded(state, DomainTaskState.COMPLETED, task_id)
            self._terminal_landed.add(context_id)

    async def _fail_before_execution(
        self, context: RequestContext, event_queue: EventQueue, reason: str
    ) -> None:
        """端侧工具面形态不合法、业务处理器不启动：照上游把 Task 落**失败终态**，原因进状态消息。

        定向片段混用**不走这里**：上游那一支在 `submit` 之前抛出、由协议库回 `-32603`，
        本侧照样抛内部错误（见 `_execute`）。

        状态序列照上游 `A2AAgentExecutor.executeAdmitted`：新 Task 先 `SUBMITTED`，
        新轮与续接轮都发 `WORKING`（`startWork()` 在 `if` 之外），随后失败——
        上游在处理器抛出后走 `failAndDrain` 发 `FAILED`，状态消息正文是异常原文，
        元数据带结构化失败描述；无结构化描述时为兜底码、可重试位为假
        （`publicErrorMessage` 对 `IllegalArgumentException` 取原文）。
        本侧的失败状态由错误帧映射件产出（`chunk_mapper.result_to_status_event`），
        与处理器中途失败走同一条映射，两种失败对客户端同一形态。

        **正常返回、不抛**。抛协议错误时协议库把异常缓存在该任务的在途对象上，
        在途对象回收之前同一任务上的下一次请求拿到的仍是这次的错误——客户端改对报文
        紧接着重交，读到的却是上一轮的原因。落终态后，重交由协议库按终态拒绝，与上游一致。
        沿革见台账 NAR-0048。
        """
        task_id = getattr(context, "task_id", "") or ""
        context_id = getattr(context, "context_id", "") or ""
        current_task = getattr(context, "current_task", None)
        state = task_domain_state(current_task)
        if current_task is None:
            await event_queue.enqueue_event(
                submitted_task(task_id=task_id, context_id=context_id)
            )
            state = _guarded(state, DomainTaskState.SUBMITTED, task_id)
        await event_queue.enqueue_event(
            working_status_event(task_id=task_id, context_id=context_id)
        )
        state = _guarded(state, DomainTaskState.WORKING, task_id)
        _logger.warning("请求不合法，业务处理器未启动，任务落失败终态：task=%s 原因=%s", task_id, reason)
        failed = result_to_status_event(
            QueryChunk.of_error(reason), task_id=task_id, context_id=context_id
        )
        if failed is not None:
            await event_queue.enqueue_event(failed)
            _guarded(state, to_domain_state(failed.status.state), task_id)
            self._terminal_landed.add(context_id)

    async def cancel(self, context: RequestContext, event_queue: EventQueue) -> None:
        task_id = getattr(context, "task_id", "") or ""
        context_id = getattr(context, "context_id", "") or ""
        # **键取上下文标识，不得任务标识优先**（Feat-Func-001b §4.1）。
        # 编排层的在途流按会话分组登记，而上下文标识正是会话标识的来源；以任务标识为键
        # 会打到登记表里不存在的位置——取消受理成功而执行照跑，两端都不报错。
        # 对标的两条取消通道同样都用会话维度的键。
        await self._land_cancel(task_id=task_id, context_id=context_id, event_queue=event_queue)

    async def _land_cancel(self, *, task_id: str, context_id: str, event_queue: Any) -> None:
        """取消的两步动作，客户端 `CancelTask` 与取消帧分派**共用同一份**（Feat-DFX-003b §4.2.2）。

        两个入口必须同构：取消帧若只做其中一部分，客户端取消与执行方取消的落态就会分叉，
        而分叉的表现是「一端落取消态、另一端静默完成」，从 wire 上看不出是同一件事。

        **理由显式写出 `USER_REQUEST`**：编排层把「用户请求」这一种取消报告视为正常结算，
        默认值虽然相同，但依赖默认值等于在别处改默认时静默改变本处语义。

        次序沿用客户端取消那一支（先通知编排层停流、再入队取消事件）：`cancel_active`
        置位在途流的取消标志，此后本方法的主循环不会再投影任何帧。

        **取消终态按轮幂等**（详设 §2.3.5 / T05 第二格）：两条取消通道共用本方法，
        终态已发出（本循环先落了任何终态、或另一条取消通道先落了取消态）时，后到者
        记警告、不抛、不再入队一条终态。守卫与置位都收在本方法——入队前查、入队时置，
        是幂等最简形态；「查→`await cancel_active`→入队」之间是让出点，入队前复查一次
        关掉这道竞态（单事件循环下是真 TOCTOU，不是洁癖）。
        """
        if context_id in self._terminal_landed:
            _logger.warning(
                "取消到达时本轮终态已发出，按已发终态结算，不再落一条终态：task_id=%s",
                task_id,
            )
            return
        await self._orchestrator.cancel_active(context_id, reason=InterruptReason.USER_REQUEST)
        if context_id in self._terminal_landed:
            _logger.warning(
                "取消到达时本轮终态已发出，按已发终态结算，不再落一条终态：task_id=%s",
                task_id,
            )
            return
        self._terminal_landed.add(context_id)
        await event_queue.enqueue_event(
            canceled_status_event(task_id=task_id, context_id=context_id)
        )


#: 协议库请求处理器（`DefaultRequestHandlerV2`）持有在途任务登记表的字段名。它是私有字段，取它的理由见
#: `A2ATaskContinuation` 的类文档；名字集中在这一处，协议库改名时只改这里。
_ACTIVE_TASK_REGISTRY_ATTR = "_active_task_registry"


async def _count_for_log(admission: TaskAdmissionGate) -> object:
    """续跑负载日志用的当前占用数，读失败记 `unknown`（同 HTTP 入口与准入闸那九处的口径：诊断读失败不能碰主流程）。

    不兜底时三处日志的计数读一失败就改了续跑的结局：额度满时退避重试从 5 次变 0 次、准入后不执行、
    续跑已成功却在收尾误报失败（测试团队 2026-10-28 反馈，DFX-002b 草稿 01，判定代理两树复现）。
    """
    try:
        return await admission.current_count()
    except Exception:  # noqa: BLE001 —— 诊断读失败不能碰主流程
        return "unknown"


class A2ATaskContinuation:
    """推送回调把批次最后一个成员落定时，重入父任务、以批次结果恢复本地智能体。

    照上游 `A2ATaskContinuation`（`controller/a2a/A2ATaskContinuation.java`）：

    - **同一父任务的同一批次只排一次**，照上游 `activeContinuations` 的「任务标识:批次标识」；
      不同批次各自排入协议库的父任务执行管线，不吞掉上一批收尾期间到达的下一批回调；
    - **不加入站消息**，重入父任务的事件管线（上游 `queueManager.createOrTap` 加
      `agentExecutor.continueTask`）：本仓经协议库请求处理器的在途任务登记表取该任务的在途
      对象、入队一个没有消息的执行请求，执行器按 `BATCH_CONTINUATION_STATE_KEY` 认出它，
      事件照常经在途对象写进任务存储、发出推送通知。与客户端续接、与首轮本身共用同一个在途
      对象，按到达先后串行执行；执行时拿到的是最新的任务状态，父任务不在要求输入即什么都
      不做（见执行器的自动续跑分支）。

    - **先等父任务停在要求输入**，至多 10 秒、每 20 毫秒看一次（上游 `awaitInputRequired`）：
      首轮成员的回调先于同步结果到达时，父任务可能还没写进存储、或还在执行中；等到终态或
      超时即放弃。

    自动续跑不经过 HTTP 准入中间件，本入口在重入协议库前重新占用任务额度，执行结束时释放。
    准入拒绝不入队、不改变父任务状态，照上游按 1、2、4、8、16 秒退避重试；耗尽后留给客户端续接。

    参数 request_handler：协议库的请求处理器（`DefaultRequestHandlerV2`）。**取它的在途任务
    登记表**（私有字段 `_active_task_registry`）：协议库不提供不带消息重入任务的公开入口，而
    自建一张登记表会让同一任务出现两个在途对象、与客户端续接并发执行。耦合协议库内部结构是
    既知风险，与本仓对协议库存储视图的处置同档。依赖钉在 `a2a-sdk==1.0.0`，其
    `DefaultRequestHandlerV2` 的公开方法里 `on_message_send`／`on_message_send_stream` 必须
    带消息，`on_subscribe_to_task` 只订阅不执行，没有可替换的公开入口；故保留私有字段，并把
    它的存在性检查**提前到构造**：升级协议库后字段改名或移走时装配当场失败，而不是等到第一个
    推送回调落定才在后台任务里失败、只留一行日志。
    参数 task_store：读父任务状态用的任务存储（不经对外视图）。
    参数 call_context_factory：产后台操作的服务端调用上下文（与批次执行件同一个，属主分区要
    对得上）。
        **默认装配给的是未认证形态**（`bootstrap/a2a_app.py`）：读父任务按它解析出的属主分区读，
        开了认证、按属主分区存任务的宿主读不到父任务、自动续跑不发生，须自行装配续跑入口。
        续跑轮交给本地智能体的身份不取自它，取自影子里存的原请求（见执行器的自动续跑分支）。
        沿革见台账 NAR-0049。
    """

    def __init__(
        self, request_handler: Any, task_store: Any, call_context_factory: Any, *,
        admission: TaskAdmissionGate | None = None,
        active_task_query: ActiveTaskTracker | None = None,
    ) -> None:
        if not hasattr(request_handler, _ACTIVE_TASK_REGISTRY_ATTR):
            raise TypeError(
                f"自动续跑要重入父任务，需要协议库请求处理器的在途任务登记表（{_ACTIVE_TASK_REGISTRY_ATTR}），"
                f"而 {type(request_handler).__name__} 没有它——协议库版本与本仓钉住的 a2a-sdk==1.0.0 不一致？"
            )
        self._request_handler = request_handler
        self._task_store = task_store
        self._call_context_factory = call_context_factory
        self._admission = admission
        self._active_task_query = active_task_query
        self._active: set[tuple[str, str]] = set()
        self._stopped = asyncio.Event()
        self._submissions: set[asyncio.Task] = set()

    async def start(self) -> None:
        """同一应用再次进入生命周期时重新接收续跑。"""
        self._stopped.clear()

    async def shutdown(self) -> None:
        """停止等待和退避，已进入执行的续跑不强制取消（上游 shutdown）。

        装配在既有执行排水之后、宿主存储关闭之前；等持有存储的续跑协程退出才返回。
        """
        self._stopped.set()
        if self._submissions:
            await asyncio.gather(*tuple(self._submissions), return_exceptions=True)

    async def _wait_or_stopped(self, delay_s: float) -> None:
        try:
            await asyncio.wait_for(self._stopped.wait(), timeout=delay_s)
        except TimeoutError:
            pass

    async def submit(self, parent_task_id: str, batch_id: str) -> None:
        """重入父任务一次；只对同一批次的重复提交去重（上游 `submit`）。"""
        key = (parent_task_id, batch_id)
        if self._stopped.is_set() or not parent_task_id or key in self._active:
            return
        self._active.add(key)
        current = asyncio.current_task()
        if current is not None:
            self._submissions.add(current)
        try:
            for attempt in range(CONTINUATION_MAX_ADMISSION_RETRIES + 1):
                if self._stopped.is_set():
                    return
                if await self._continue(parent_task_id):
                    return
                if attempt == CONTINUATION_MAX_ADMISSION_RETRIES:
                    _logger.warning("自动续跑准入重试耗尽，保留父任务等待客户端续接：task=%s", parent_task_id)
                    return
                await self._wait_or_stopped(CONTINUATION_RETRY_BASE_DELAY_S * (2 ** attempt))
        finally:
            self._active.discard(key)
            if current is not None:
                self._submissions.discard(current)

    async def _continue(self, parent_task_id: str) -> bool:
        """返回假仅表示准入拒绝，需要重试；其余结局均结束本次调度。"""
        call_context = self._call_context_factory()
        task = await self._await_input_required(parent_task_id, call_context)
        if task is None:
            _logger.info("自动续跑时父任务已结束、取不到或迟迟不在要求输入，不续跑：task=%s", parent_task_id)
            return True
        acquired = None
        if self._admission is not None:
            acquired = await self._admission.try_acquire(parent_task_id)
            if acquired is None:
                _logger.warning(
                    '[CONCURRENCY] task_rejected conversationId=%s currentActive=%s '
                    'maxConcurrent=%s reason="limit_reached"',
                    task.context_id, await _count_for_log(self._admission), self._admission.max_concurrent_tasks,
                )
                return False
        tracking_id = acquired or uuid.uuid4().hex
        try:
            # 准入读写期间也可能关停；已占到的额度仍走 finally 归还。
            if self._stopped.is_set():
                return True
            if self._admission is not None:
                _logger.info(
                    "[CONCURRENCY] task_admitted taskId=%s conversationId=%s currentActive=%s maxConcurrent=%s",
                    parent_task_id, task.context_id, await _count_for_log(self._admission),
                    self._admission.max_concurrent_tasks,
                )
            if self._active_task_query is not None:
                await self._active_task_query.on_task_working(
                    tracking_id, task_id=parent_task_id, conversation_id=task.context_id,
                )
            await self._execute_task(task, call_context)
        finally:
            # 先解除登记，后归还额度；登记清理失败也必须归还，和 HTTP 入口同序。
            try:
                if self._active_task_query is not None:
                    await self._active_task_query.on_task_released(tracking_id)
            finally:
                if self._admission is not None and acquired is not None:
                    await self._admission.release(acquired)
                    _logger.info(
                        "[CONCURRENCY] task_released taskId=%s conversationId=%s currentActive=%s maxConcurrent=%s",
                        parent_task_id, task.context_id, await _count_for_log(self._admission),
                        self._admission.max_concurrent_tasks,
                    )
        return True

    async def _execute_task(self, task: Any, call_context: Any) -> None:
        state = dict(getattr(call_context, "state", None) or {})
        state[BATCH_CONTINUATION_STATE_KEY] = True
        call_context = call_context.model_copy(update={"state": state})
        registry = getattr(self._request_handler, _ACTIVE_TASK_REGISTRY_ATTR)
        active_task = await registry.get_or_create(
            task.id, call_context=call_context, context_id=task.context_id, create_task_if_missing=False
        )
        request = RequestContext(
            call_context=call_context, task_id=task.id, context_id=task.context_id, task=task
        )
        # 订阅到这次执行结束（在途对象按请求标识发「本请求完成」即停），事件本身不在这里用：
        # 在途对象的消费协程已把它们写进任务存储、发出推送通知。
        async for _event in active_task.subscribe(request=request):
            continue

    async def _await_input_required(self, parent_task_id: str, call_context: Any) -> Any:
        """等父任务停在要求输入；等到终态或超时返回 `None`（上游 `awaitInputRequired`）。"""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + CONTINUATION_INPUT_REQUIRED_WAIT_S
        while not self._stopped.is_set() and loop.time() < deadline:
            task = await self._task_store.get(parent_task_id, call_context)
            if self._stopped.is_set():
                return None
            if task is not None:
                if _is_input_required(task):
                    return task
                domain_state = task_domain_state(task)
                if domain_state is not None and is_terminal(domain_state):
                    return None
            await self._wait_or_stopped(CONTINUATION_INPUT_REQUIRED_POLL_S)
        return None
