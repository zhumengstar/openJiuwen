# coding: utf-8

"""Versatile 远端服务代理：把远端 REST/SSE 服务代理为一个 Agent（`CL-c8a1860b5e1c` MUST）。

实现统一执行契约 ``AgentHandler``，对上与本地框架适配完全同形——入口层看不出背后是
进程内的框架还是远端的服务，这正是本特性存在的意义。

## 状态归属

本适配器**不持有任何需要外置的 runtime 状态**：不接触存储、不缓存会话、不落检查点。
它只把 runtime 拥有的会话标识渲染进远端地址，让远端自己维持会话边界（权威 :123）。
构造参数里没有存储契约，这一条由判据 V16 机械核验。

**两处进程内运行态例外**，它们都不是「状态」而是「资源」——可丢、丢了重建即等价、
副本之间无需一致：

- 在途调用的取消事件表（``_inflight``）：承载的是**当前进程里正在跑的那几个调用的
  句柄**，与在途流登记表同性质——句柄无法序列化、无法跨副本共享，外置它没有意义。
  代价是取消只在收到取消请求的那个副本生效，该限制已在详设 §13 登记。
- 常驻的出站 HTTP 客户端（``_client``）：连接池与 TLS 会话的宿主。它由 ``stop()``
  关闭，重建后与原来等价。对标同位实现
  （``agent-runtime-ext-java/.../agentfw/VersatileHttpClient.java`` 的 `VersatileHttpClient`）
  同样把客户端作为 final 实例字段构造期建一次。

**这两处不与「不接触存储、不缓存会话、不落检查点」冲突**：后者约束的是业务状态——
丢了无法还原、多副本间必须一致的东西。把资源也算进去，会让这条真约束松弛到
连配置对象都持有不了。
"""
from __future__ import annotations

import asyncio
import inspect
import logging
from typing import Any, AsyncIterator

from agent_runtime.adapters.outbound.interruptible import interruptible
from agent_runtime.adapters.outbound.versatile.client import (
    VersatileClient,
    VersatileHttpStatusError,
    VersatileStreamClient,
    VersatileTimeoutError,
)
from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.adapters.outbound.versatile.stream_adapter import (
    VersatileFrameTranslator,
    VersatileRemoteError,
    VersatileStreamState,
)
from agent_runtime.domain.aggregate import aggregate_stream
from agent_runtime.domain.context import CALLER_PARAMS_KEY, ServeRequest
from agent_runtime.domain.interrupt_anchor import string_value
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.interrupt import InterruptReason

_logger = logging.getLogger(__name__)

# 出站体里承载调用方自定义字段的键。取自存量的实际报文形态——存量的出站体
# 就是调用方 body 里的 custom_data 原样，本实现保持一致，不在体顶层添加任何字段。
_CUSTOM_DATA_KEY = "custom_data"


def _accepts_keyword(func: Any, name: str) -> bool:
    """可调用对象收不收关键字参数 `name`（具名形参或 `**kwargs`）；取不到签名时按不收。"""
    try:
        parameters = inspect.signature(func).parameters
    except (TypeError, ValueError):
        return False
    found = parameters.get(name)
    if found is not None:
        return found.kind in (inspect.Parameter.KEYWORD_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD)
    return any(p.kind is inspect.Parameter.VAR_KEYWORD for p in parameters.values())


def _caller_params(request: ServeRequest) -> dict:
    """取调用方首跳 URL 的查询串；没有就空。

    走 `metadata` 这条既有的去协议化通道——**不能注入会话存储**：
    本适配件的构造参数中不得出现任何存储契约（判据 V16 守着这条）。
    """
    value = request.metadata.get(CALLER_PARAMS_KEY)
    return dict(value) if isinstance(value, dict) else {}


def _propagation_headers() -> dict:
    """批二（M1）：versatile 出站的 W3C traceparent，经 `caller_headers` 既有缝传出。

    取值源是 OTel 当前 span——`set_trajectory` 包装后它就是
    `service.versatile_adapter` span 自身，下游续根挂接因此满足
    「header span_id == va span_id」不变量（与 A2A 方向同一裁定）。
    无有效当前 span（未启用轨迹）则空表——不伪造链路头。

    **与转发白名单的关系**：宿主配了 `forward_header_whitelist` 时
    `traceparent` 须在名单内，否则被过滤（配置级取舍，见
    `config.build_headers` 的说明）。
    """
    try:
        from opentelemetry import trace as ot_trace  # noqa: PLC0415

        span_context = ot_trace.get_current_span().get_span_context()
        if span_context is None or not span_context.is_valid:
            return {}
        return {
            "traceparent": (
                f"00-{span_context.trace_id:032x}-{span_context.span_id:016x}-"
                f"{int(span_context.trace_flags):02x}"
            ),
        }
    except Exception:  # noqa: BLE001  传播失败不阻断出站调用
        return {}


class VersatileAgentHandler:
    """远端 Versatile 服务代理。"""

    def __init__(
        self,
        config: VersatileConfig,
        *,
        agent_id: str = "versatile",
        priority: int = 100,
        # **按协议声明而非具体类**：客户端是这个适配件内部的可替换接缝，
        # 按具体类声明会让任何替代实现都无法通过静态检查——包括测试替身，
        # 也包括集成方换掉底层传输库时写的实现。
        client: VersatileStreamClient | None = None,
    ) -> None:
        # 构造参数中不出现任何存储契约（判据 V16）。
        self._config = config
        self._client = client or VersatileClient(config)
        # **按签名探测注入的客户端收不收 `agent_id`**：这个关键字是可选的，
        # 按旧签名实现的集成方客户端不收，恒传会让每次调用都抛 TypeError、远端调用全部失败。
        # 不收时不传，地址模板里的 `{agent_id}` 由那个客户端自己处理。沿革见台账 NAR-0441。
        self._client_takes_agent_id = _accepts_keyword(self._client.stream, "agent_id")
        if not self._client_takes_agent_id:
            _logger.warning(
                "注入的远端客户端 %s.stream 不收 agent_id，地址模板的 {agent_id} 不由本处理器替换",
                type(self._client).__name__,
            )
        self._translator = VersatileFrameTranslator(config)
        # 会话 → 在途调用的取消事件。**进程内运行态句柄，不是可外置状态**：
        # 事件对象无法跨副本共享，故取消只在收到请求的那个副本生效（§13 已登记）。
        # 与在途流登记表同性质，V16 核验的是构造参数无存储契约，本表不在其列。
        self._inflight: dict[str, set[asyncio.Event]] = {}
        #: 轨迹出站包装是否已挂（`set_trajectory` 幂等判定；门禁 G.CLS.08：
        #: 实例属性在 __init__ 初始化，不在 set_trajectory 里首次定义）。
        self._trajectory_wrapped = False
        self.agent_id = agent_id
        self.priority = priority

    def set_trajectory(self, assembly: Any) -> None:
        """注入轨迹装配件（DFX-001 批一）：给出站流包上 `service.versatile_adapter` span。

        远端服务代理没有框架内轨迹（无 rail 可挂），它的全部观测面就是这一条
        出站 span——与 agentcore handler 的同名入口由装配根统一调用。
        包装是行为全透传的（同签名、同返回形态）；重复注入只包一次。
        """
        from agent_runtime.adapters.outbound.trajectory.egress import (  # noqa: PLC0415
            wrap_versatile_stream,
        )

        if self._trajectory_wrapped:
            return
        self._stream = wrap_versatile_stream(assembly.tracer)(self._stream)
        self._trajectory_wrapped = True

    def is_healthy(self) -> bool:
        """启动阶段的就绪查询：地址模板配了就算就绪。

        不承诺反映远端的持续健康——探远端会把启动耦合到外部服务可用性。
        """
        return bool(self._config.url_template)

    async def start(self) -> None:
        """不预热：远端可用性不作启动前提，探它会把本进程的启动耦合到外部服务。

        **常驻客户端也不在这里建**——它在首次调用时建（见 `client.py` 的
        `_ensure_client`）。理由是 `httpx.AsyncClient` 绑定当前事件循环，
        而本方法的调用时机由宿主决定，不保证循环已就绪。
        """

    async def stop(self) -> None:
        """关闭常驻的出站客户端。

        客户端复用之后必须有人关它：`httpx.AsyncClient` 持有真实传输层对象，
        不关会泄漏连接，并在事件循环收尾时报未关闭的传输。

        **注入的客户端也关**——本处理器不区分客户端是自己建的还是构造期传进来的，
        谁传进来的谁也不会再有机会关它（构造方拿不到本处理器的生命周期）。
        没有 `aclose` 的客户端（例如只实现了 `stream` 的测试替身）跳过。
        """
        aclose = getattr(self._client, "aclose", None)
        if aclose is not None:
            await aclose()

    @staticmethod
    async def clear_session(conversation_id: str) -> None:
        """远端会话由远端自治，本代理不代为清理（权威 :90 状态归属边界）。

        实现者必须保证：本方法是空操作且不抛出——它会被会话重置路径无条件调用。
        """
        _logger.debug("Versatile 会话清理由远端自治，本地无状态可清：%s", conversation_id)

    def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        """流式执行：驱动远端调用，逐帧翻译为统一结果块。

        终态语义：迭代正常结束＝完成；迭代中抛出＝失败；中断块之后完成信号被抑制。
        """
        return self._stream(request)

    async def on_interrupt(
        self, conversation_id: str, reason: InterruptReason
    ) -> None:
        """中断通知契约：叫停该会话下在途的远端调用。

        **为什么这条不能省**：编排层的取消是置标志位、由消费循环每轮检查，而循环阻塞在
        等待下一帧时走不到那一行。远端接受了请求却不产帧时，取消置位了也没有效果——
        流会挂到传输层超时（本代理默认 600 秒）。本方法是那个盲区里唯一的出口。

        实现者必须保证：不抛出、不阻塞（契约要求，见 ``InterruptNotifiable``）。
        置位是同步动作，等待与连接释放由在途流自己在下一个调度点完成。

        对未知会话是**空操作**——取消可能在执行刚结束时到达，那时登记表里已无该会话。
        """
        del reason  # 本代理对各类取消原因的处置相同：一律叫停在途调用
        for event in tuple(self._inflight.get(conversation_id, ())):
            event.set()

    async def _stream(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        state = VersatileStreamState()
        body = self._build_body(request)
        cancel_event = asyncio.Event()
        self._inflight.setdefault(request.conversation_id, set()).add(cancel_event)
        extra: dict[str, Any] = {}
        if self._client_takes_agent_id:
            # 地址模板的 `{agent_id}` 照上游 `VersatileRequestExtractor.extract` 取请求元数据 `agent_id`：
            # 空值取空串，其余取 `String.valueOf`（`string_value`：上游元数据经 Gson 解析、数字是双精度，
            # 数字 0 得 "0.0"、布尔得小写）。不用 `str(... or "")`：
            # 它把 0 与 False 当成缺席换成空串。沿革见台账 NAR-0442。
            extra["agent_id"] = string_value(request.metadata.get("agent_id"))
        try:
            async for frame in interruptible(
                self._client.stream(
                    conversation_id=request.conversation_id,
                    body=body,
                    # **调用方的查询串原样拼到出站 URL**——存量与上游扩展仓都这么做，
                    # 详见 `client.stream` 的参数说明。沿革见台账 NAR-0443。
                    caller_params=_caller_params(request),
                    # 批二（M1）：W3C traceparent 经 caller_headers 既有缝传出
                    # （取值源=当前 va span，下游续根挂接；未启用轨迹时传 None——
                    # 与「不转发任何调用方请求头」的既有对外形态逐字一致）。
                    caller_headers=_propagation_headers() or None,
                    **extra,
                ),
                cancel_event,
            ):
                chunk = self._translator.translate(frame, state)
                if chunk is not None:
                    yield chunk
            if cancel_event.is_set():
                # **取消不走收尾逻辑**。迭代提前结束是被叫停，不是远端把话说完了。
                #
                # 走收尾逻辑时，因为没见到终态帧会抛「远端流关闭但未观察到任何终止事件」——**把用户
                # 主动取消误报成远端故障**。那会让运维去排查一个不存在的远端问题，比没有终态更费事。
                #
                # 终态由编排层按取消语义给出，不在本层伪造。沿革见台账 NAR-0444。
                return
            closing = self._translator.on_stream_closed(state)
            if closing is not None:
                yield closing
        except VersatileRemoteError as exc:
            # 失败由异常驱动：先发错误块让调用方拿到码，再让异常传播终止本次消费。
            # 只发块不传播会让失败静默丢失——这是权威 :100 明禁的形态。
            yield QueryChunk.of_error(str(exc), code=exc.code, kind="remote")
            raise
        except VersatileHttpStatusError as exc:
            # **远端返回 4xx/5xx 走这一支，不落下面的兜底**。
            #
            # 落兜底的后果是 `str(exc)` 上 wire，而 httpx 的原生文案带着完整远端 URL
            # （含内网 IP、端口、路径与查询参数）——它经投影进对外帧的 `error` 与
            # `content` 两位。异常在 `client.py` 就被换成只带状态码的形态，
            # 这里 `str(exc)` 于是安全；原文留在客户端那层的日志里。
            #
            # 仍要产块并 `raise`：产块让调用方拿到失败原因（`run-versatile-down.sh`
            # 断言②），`raise` 让异常到达入口层从而落 FAILED（同脚本断言④）。
            _logger.exception("Versatile 远端返回错误状态")
            yield QueryChunk.of_error(
                str(exc), code="VERSATILE_HTTP_STATUS_ERROR", kind="transport"
            )
            raise
        except VersatileTimeoutError as exc:
            # **必须排在兜底之前**：落兜底时超时与连接失败同码，对外分辨不出。
            # 存量在这一支产的心跳终帧 `status="timeout"`，与其余异常的 `"error"` 不同。
            #
            # **对外形态不变**：`code` 与 `kind` 都不上 wire——自定义 REST 出口只把
            # `message` 投进 `content` 与 `error` 两位（`adapters/inbound/rest/mobile_bank.py`
            # 的错误块分支），标准 A2A 出口把原生 code 只记日志
            # （`adapters/inbound/a2a/chunk_mapper.py` 的错误映射）。文案沿用 `str(exc)`，
            # 与兜底分支送上 wire 的是同一个串。沿革见台账 NAR-0445。
            _logger.exception("Versatile 远端调用超时")
            yield QueryChunk.of_error(str(exc), code="VERSATILE_TIMEOUT", kind="transport")
            raise
        except Exception as exc:  # 传输层与未预期异常同样不得绕过失败终态（权威 :136）
            # 这一支的 `str(exc)` 仍上 wire，因为连接类异常的文案不含拓扑：
            # `httpx.ConnectError` 是 'All connection attempts failed'、
            # `httpx.ConnectTimeout` 是空串。httpx 里文案带远端地址的有两种，都在客户端那层
            # 换掉：`HTTPStatusError` 带完整 URL，换成上一支的只带状态码的异常；`InvalidURL`
            # （模板渲染出的主机或端口不合法）带那段主机或端口，换成不带地址的配置报错。
            # 新增别的第三方异常类型时须先核实其 `str()` 不带地址。
            # URL 模板配置错误（`VersatileConfig.build_url` 的报错与上面那种换过的报错）
            # 也落这一支，其文案刻意不带模板原文与地址，理由同上。沿革见台账 NAR-0446。
            _logger.exception("Versatile 远端调用失败")
            yield QueryChunk.of_error(str(exc), code="VERSATILE_TRANSPORT_ERROR", kind="transport")
            raise
        finally:
            # 摘除登记，键空则连键一并删——不删会让每个会话在表里留一个空集合，
            # 长期运行下这是一处只增不减的内存占用。
            bucket = self._inflight.get(request.conversation_id)
            if bucket is not None:
                bucket.discard(cancel_event)
                if not bucket:
                    self._inflight.pop(request.conversation_id, None)

    async def query(self, request: ServeRequest) -> QueryResponse:
        """阻塞执行：排空同一条流并聚合。

        与流式路径共用同一执行链，杜绝两条路径行为分叉。**错误块不被吞掉**——
        异常照常向上传播，聚合只发生在成功路径上。
        """
        # **规则用领域层共用件**（`domain/aggregate.py`）：各处理器各写一份会漂移，
        # 只取终答的写法遇到只发增量的框架恒返回空。沿革见台账 NAR-0447。
        result = await aggregate_stream(self._stream(request))
        return QueryResponse(result=result, conversation_id=request.conversation_id)

    def _build_body(self, request: ServeRequest) -> dict[str, Any]:
        """把执行上下文映射为远端请求体（权威 :122）。

        映射规则：metadata 里带 ``custom_data`` 则原样取用（与存量的出站体形态一致），
        否则用最后一条消息的文本构造 ``{"query": ...}``。

        **体顶层不追加任何字段**——曾有实现在顶层自造 ``metadata`` 对象，
        而权威 :48/:124 讲的是 metadata 到**请求头**的映射，四方的出站体里都没有这个键。
        """
        metadata = request.metadata or {}
        custom = metadata.get(_CUSTOM_DATA_KEY)
        if isinstance(custom, dict):
            return dict(custom)
        return {"query": self._last_text(request)}

    @staticmethod
    def _last_text(request: ServeRequest) -> str:
        """本轮用户输入——**直接用领域方法，不在这里再写一遍规则**。

        领域方法 `last_user_query()` 按上游 `ServeRequest.lastMessageWithContent()` 对齐（先按
        `user` 过滤、判 `content` 非 None、回退只看最后一条）。另写一份「倒序找第一条有内容的消息、
        不看角色」的规则会取到智能体自己上一轮的回复，并当成用户本轮输入送给远端；
        两份规则也会各自漂移。

        本方法保留只为不改调用点的写法；规则的唯一归属地是领域对象。沿革见台账 NAR-0448。
        """
        return request.last_user_query()
