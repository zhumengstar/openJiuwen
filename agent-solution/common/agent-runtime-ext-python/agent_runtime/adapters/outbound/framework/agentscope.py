# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""AgentScope 原生输出 → 标准结果块（`CL-e1bb88e16dc8`）。

## 映射的是什么

AgentScope 2.0 的 `Agent.reply` 返回 `Msg`，其 `content` 是一串内容块
（`TextBlock` 等）。本件把它翻成本版的 `QueryChunk` 序列。

**框架类型不得越过本文件**：`Msg` / `TextBlock` 是 AgentScope 的符号，
`application/` 与 `domain/` 层一个都看不到——原则「生态融入」要的
「Python 生态绑定隔离在 adapter」就落在这条边上。

## 与权威描述的形态差异

权威 `CL-e1bb88e16dc8` 写「把 `Mono<Msg>` / `Flux<AgentEvent>` 映射为标准表面」——
那是 **Java 版** AgentScope 的 Reactor 类型。Python 版 2.0.6 没有可实例化的
`ReActAgent`（`agentscope.types` 里只有 `ReActAgentHookTypes` 钩子类型），
对应物是 `agentscope.agent.Agent` 基类的 `reply`（单次）与 `reply_stream`（流式）。

**按 Python 侧的真实形态映射**，语义一一对应：`reply` 对 `Mono`、
`reply_stream` 对 `Flux`。差异登记在 `Feat-Func-002b-*` 的兼容章。

## 不认框架的可选字段

只读 `content` 里的文本块。AgentScope 的 `Msg` 还带 `metadata`、
工具调用块等——**那些的语义随框架版本变**，读了就等于把本版的对外形态
绑在框架的次要约定上。要用哪个字段，先在详设里登记它的语义与来源。
"""
from __future__ import annotations

import logging
from typing import Any, AsyncIterator, Iterable

from agent_runtime.domain.aggregate import aggregate_stream
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.handler import AgentHandler

#: 完整 Part 集合在交给框架的 `Msg.metadata` 里的键（FEAT-036 R-RT-2）。
#: 为什么放 `metadata` 而不是 `content`，见 `_to_native_input` 里的说明。
PARTS_METADATA_KEY = "parts"

_logger = logging.getLogger(__name__)


def _text_of(block: Any) -> str:
    """从一个内容块取文本；不是文本块就返回空串。

    **两种取法都试**：AgentScope 的块在不同版本里既出现过属性形态
    （`block.text`）也出现过映射形态（`block["text"]`），2.0.6 是前者。
    取不到就当它不是文本块，不猜。沿革见台账 NAR-0286。
    """
    text = getattr(block, "text", None)
    if isinstance(text, str):
        return text
    if isinstance(block, dict) and isinstance(block.get("text"), str):
        return block["text"]
    return ""


#: 框架原生块类型 → 对外事件名。**白名单，照上游 Java 的做法**。
#:
#: 取值出处：上游扩展 `AgentScopeEventMapper`（`agent-service-adapters-agentscope`）——
#: 文本增量映射为 `answer_delta`，全仓事件名取值只有 `answer_delta`、
#: `tool_call`、`__interaction__` 三个。
#:
#: **不设兜底事件名**。兜底成 `text` 两处都错：
#: 其一，`text` 不在存量这条出口发过的事件名集合里（存量的兜底逐字是 `thought`，
#: 见存量 `mobile_bank_channel` 与 `normalizer`），也不在上游的三个取值里；
#: 其二，有兜底就意味着任何块都能产出帧，而权威要求未知原生类型
#: **必须失败或被显式过滤**（`CL-4b1f77dd0fc0`）。上游的做法正是白名单：
#: 认识的四类各有映射，其余 `return Optional.empty()`，不产帧。沿革见台账 NAR-0287。
_EVENT_NAME_BY_BLOCK_TYPE = {
    "text": "answer_delta",
}


def _event_name(block: Any) -> str:
    """块 → 对外事件名；**不认识的块返回空串，由调用方过滤掉，不产帧**。

    没有兜底值是有意为之：兜底会让「框架产出了本 runtime 不认识的东西」
    这件事静默通过，而那正是权威明禁的「以空 completed 掩盖」的上游形态。
    """
    kind = getattr(block, "type", None)
    if not isinstance(kind, str) or not kind:
        if isinstance(block, dict):
            kind = block.get("type")
    if not isinstance(kind, str):
        return ""
    return _EVENT_NAME_BY_BLOCK_TYPE.get(kind, "")


def to_query_chunks(message: Any) -> list[QueryChunk]:
    """AgentScope 的一条 `Msg` → 标准结果块序列。

    参数 message：`agentscope.message.Msg`，或任何带 `content` 序列的对象。

    **空内容返回空表而不是一个空块**：调用方据「有没有产出」判成败，
    塞一个空块进去会让「没产出」看起来像「产出了空字符串」。
    """
    content = getattr(message, "content", None)
    # **拿不到 content 与「有 content 但零文本」是同一件事**：都是本轮没有业务产出。
    # 上一轮只在后一支上加了失败映射，这一支原样提前返回空表——
    # 于是流正常结束、执行器补 COMPLETED，正是权威明禁的那一种。
    # 本件的文档串自己声明入参域是「`Msg`，或任何带 `content` 序列的对象」，
    # 「拿到的对象没有 content」就在这个域之内。**同族入口要一起闭合。**
    blocks: Iterable[Any] = ()
    if content is not None:
        blocks = content if isinstance(content, (list, tuple)) else [content]

    blocks = list(blocks)
    # **连同块的原生类型一起取**：事件名要透传框架的语义，不能留空。
    # 存量在自定义 REST 出口上，事件名为假值即**整帧丢弃**
    # （`applications/a2a_service/channels/mobile_bank_channel.py` 的
    # `if not event_type … return None`）——发一个空事件名的信封，
    # 是存量客户端从未见过的形态，违反「对外兼容」。
    # 仓内 agent-core 那条链路同样透传原生事件名、hostagent 带具名事件。沿革见台账 NAR-0288。
    pairs = [(_text_of(b), _event_name(b)) for b in blocks]
    # **两个条件都要**：有正文、且事件名认得出来。
    # 事件名为空表示这是本 runtime 不认识的原生块类型——按上游做法显式过滤，
    # 不产帧（`CL-4b1f77dd0fc0`「未知原生结果类型必须失败或被显式过滤」）。
    # 全被过滤掉时下面那一支会把它映射为失败，不会静默成空完成。
    pairs = [(x, k) for x, k in pairs if x and k]
    texts = [x for x, _ in pairs]
    if not texts:
        # **零业务文本不是「正常完成」**（`CL-0c5e70c5e892`／`:102`）：
        # 权威明禁「以空 completed 掩盖」。静默返回空表时流会正常结束、
        # 执行器随后补一个 COMPLETED——正是被禁的那一种。
        # 告警里带上收到的块类型，让现场看得出框架产的是什么
        # （agent-core 那侧的同族形态也是显式过滤 + 告警）。
        kinds = sorted({getattr(b, "type", type(b).__name__) for b in blocks})
        _logger.warning(
            "框架本轮没有产出任何业务文本，收到的块类型=%s——"
            "按权威映射为失败，不以空完成掩盖", kinds,
        )
        return [
            QueryChunk.of_error(
                f"框架本轮无业务文本产出（块类型：{'、'.join(kinds) or '无'}）"
            )
        ]

    # **产内容帧 + 终答帧，与仓内另外三个处理器同形**。
    #
    # 三种帧序在两条出口上的表现：
    #
    # | 形态 | A2A artifact | 自定义 REST 的 SSE |
    # |---|---|---|
    # | 前 n-1 块作增量、最后一块作终答 | 全文一份 | 少最后一块 |
    # | 全部块作增量 + 全文终答 | 全文两份 | 全部块 |
    # | **只产终答帧** | 全文一份 | **零帧** |
    #
    # 两条出口的规则相反：A2A 执行器对每个内容帧都出 artifact、**终答帧也在内**
    # （`adapters/inbound/a2a/executor.py` 的 `_execute`）；自定义 REST 对终答帧
    # **抑制不出帧**（`adapters/inbound/rest/mobile_bank.py` 的 `format_event`，
    # 逐字节对齐存量 `format_event` 的 `completed → return None`）。
    # **一份帧序满足不了两边**——除非改执行器，而那会动到另外三个处理器的对外形态。
    #
    # 取「与仓内既有形态一致」：agent-core 那条链路产的就是
    # 「增量（片段）+ 终答（完整输出）」，A2A 面上全文同样出现两遍。
    # **那是既有的对外形态，不是本件引入的**；本件若另辟一种，
    # 反而让同一个 runtime 的两个处理器在对外面表现不同。
    #
    # 终答带全文而不是最后一块：非流式聚合与 A2A 完成终态都从终答取答案，
    # 只带最后一块会让多块产出的前面几段在那两处丢失。沿革见台账 NAR-0289。
    out: list[QueryChunk] = [
        QueryChunk.of_event(event_type=kind, content=x, data={}, plugin="")
        for x, kind in pairs
    ]
    out.append(QueryChunk.of_final_answer("".join(texts), event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK))
    return out


# ══════════════════════════════════════════════════════════════════
# 处理器：把宿主已构建的 AgentScope Agent 接进统一执行 SPI
# ══════════════════════════════════════════════════════════════════


class AgentScopeAgentHandler(AgentHandler):
    """包装**宿主已构建**的本地 AgentScope Agent（`CL-e1bb88e16dc8`）。

    ## 「宿主已构建」不是措辞，是职责边界

    权威原文写的是「包装宿主已构建的本地 Agent」——本件**不造 Agent**：
    不选模型、不配提示词、不装工具、不管凭据。那些是宿主的事，
    本件只在它与本 runtime 的执行 SPI 之间做翻译。

    这条边界的实际后果：构造器收的是一个**已经能跑的 Agent 实例**，
    不是一组用来造它的参数。收参数就等于把框架的构造面复制进本仓，
    框架换个版本就要跟着改，而那正是 adapter 层要挡住的东西。

    ## 框架类型不越过本文件

    `Msg` / `TextBlock` 只在本模块内出现。构造入参标注成 `Any`
    而不是 `agentscope.agent.Agent`——**这不是偷懒**：标注成框架类型会让
    `agentscope` 变成本仓的导入期硬依赖，装配根一导入就要求装上它，
    而它是可选的框架适配，不是 runtime 的运行依赖。

    ## 失败语义：抛出的异常译成错误帧，不让它穿透

    权威 `CL-3e92767207ea`：该框架的本地 API「以 `Throwable` 表达执行失败，
    没有稳定的 code-bearing error event 契约；adapter 必须映射为 `FAILED`
    或 runtime 等价失败终态并**保留异常因果链**，但不承诺不存在的原生错误 code」。

    照此落地：异常在本层被接住并译成 `error` 帧（→ Task FAILED），
    帧里带异常类型与消息（因果链），`code` 留空——**不造框架没有的错误码**。
    """

    #: 本地增补字段（非权威）：装配面按 entry_points 装时要认身份与优先级。
    agent_id: str
    priority: int

    def __init__(
        self,
        agent: Any = None,
        *,
        agent_factory: Any = None,
        agent_id: str = "agentscope",
        priority: int = 0,
    ) -> None:
        """收一个现成的 Agent，或一个**按会话造 Agent 的工厂**。

        **为什么要有工厂这一路**：AgentScope 2.0.6 的 `Agent.reply` 签名里
        没有会话参数（`(inputs, structured_schema)`），会话状态由构造期注入的
        `AgentState` 承载——**实例本身就是会话作用域的**。
        把权威 `CL-8da90dd80935` 要求消费的 `conversationId` 交给框架的唯一形态，
        就是按它取不同的实例。

        **传单个实例仍然允许**，但那时所有会话共用同一份上下文——
        宿主交进来的若是带 memory 的 Agent，上一会话的对话下一会话看得见。
        这条能力上限登记在 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-002b-local-framework-adaptation.md`
        的附录 A.6，不靠这里的注释单独承载。
        """
        if (agent is None) == (agent_factory is None):
            raise ValueError("agent 与 agent_factory 二选一，必须给且只能给一个")
        self._agent = agent
        self._factory = agent_factory
        #: 会话标识 → 该会话的 Agent 实例。只在工厂形态下使用。
        self._per_conversation: dict[str, Any] = {}
        self.agent_id = agent_id
        self.priority = priority

    def _agent_for(self, conversation_id: str) -> Any:
        """取这一会话该用的 Agent 实例。"""
        if self._factory is None:
            return self._agent
        if conversation_id not in self._per_conversation:
            self._per_conversation[conversation_id] = self._factory(conversation_id)
        return self._per_conversation[conversation_id]

    def is_healthy(self) -> bool:
        """有被包装的 Agent（或造它的工厂）即为就绪。

        **不去探测框架内部状态**：框架未承诺任何健康探测面
        （权威 `CL-811c0c6d015f`、`CL-8df38f5dfde2` 记载对标当前版本亦无），
        编一个出来会让就绪读数看起来有依据、实际是本件自己的猜测。
        """
        return self._agent is not None or self._factory is not None

    async def start(self) -> None:
        """无启动动作——Agent 由宿主构建完毕后交进来，本件不接管它的生命周期。"""

    async def stop(self) -> None:
        """无关停动作，理由同 `start`。"""

    async def clear_session(self, conversation_id: str) -> None:
        """丢掉该会话的框架侧状态（`CL-966d805f3ec4`）。

        **工厂形态下这一步是实的**：丢掉缓存的实例，下一轮重新造一个干净的——
        AgentScope 的会话状态绑在实例上，丢实例就是清会话。

        **单实例形态下这一步无处可施**：`Agent` 的公开方法只有
        `compress_context` / `observe` / `reply` / `reply_stream`，
        没有按会话清理的入口。本件因此不猜一个方法名去调——
        **调错了会静默失败，比不调更糟**。该形态的能力上限登记在详设附录 A.6。
        """
        self._per_conversation.pop(conversation_id, None)

    async def query(self, request: ServeRequest) -> QueryResponse:
        """非流式聚合：**用出站处理器共用的那份规则**。

        权威 `CL-18eb7230f068` 逐字：「框架同步调用异常｜必须映射为 `FAILED`；
        **不得让异常绕过标准 Task/error 表面**」——错误帧的文本不得当成正常答案返回。

        共用件 `aggregate_stream` 的规则是「终答优先、没有终答就拼增量」，
        且**错误块由它抬回异常**——本件不再自己包一层。

        **生产上没有入口走处理器的 `query()`**：标准 A2A 入口走编排器的 `stream_query`，
        宿主非流式接口走编排器的 `query`。只在本件这一层兜住错误等于没兜。沿革见台账 NAR-0290。
        """
        return QueryResponse(
            result=await aggregate_stream(self.stream_query(request)),
            conversation_id=request.conversation_id,
        )

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        """驱动框架并把它的产出翻成标准结果帧。

        **恒返回流**（SPI §2.4）：AgentScope 的 `reply` 是单次返回而非流，
        本件照样以流的形态交付——上层按流消费，不为某个框架开分支。
        """
        try:
            agent = self._agent_for(request.conversation_id)
            message = await agent.reply(_to_native_input(request))
        except Exception as exc:  # noqa: BLE001 —— 框架以异常表达失败，全都要接住
            # **异常不得穿透**：穿透出去它会在出流层变成链路失败（对外 500），
            # 而权威要的是 `FAILED` 终态。两者对调用方是不同的事：
            # 前者说「这个服务坏了」，后者说「你这次调用失败了」。
            yield QueryChunk.of_error(f"{type(exc).__name__}: {exc}")
            return
        for chunk in to_query_chunks(message):
            yield chunk


def _to_native_input(request: ServeRequest) -> Any:
    """本版请求 → 框架原生输入（`Msg`）。

    **在函数体内导入框架**：让 `agentscope` 只在真正驱动时才被要求装上。
    模块顶层导入会把它变成导入期硬依赖，而本件是可选适配。

    只取最后一条用户消息：AgentScope 的会话历史由它自己的 memory 组件持有
    （宿主构建 Agent 时配的），**把本版的历史再灌一遍会造成重复上下文**。
    """
    from agentscope.message import Msg, TextBlock

    # **本轮用户输入直接用领域方法，不在这里再写一遍规则**。
    # 另写一份会在三处与领域方法 `ServeRequest.last_user_query()` 不等价，每一处都静默取到
    # 不同的文本：角色大小写（领域方法按 `str(role).lower()` 判）、`content` 为 `None`
    # （领域方法跳过该条）、一条 user 都没有（领域方法回退到最后一条有内容的）。
    #
    # 规则的唯一归属地是领域对象（`domain/context.py` 的 `last_user_query()`
    # 文档串逐字写着「adapter 以此取『本轮用户输入』，避免各处自行解析 messages」）。
    # 沿革见台账 NAR-0291。
    text = request.last_user_query()

    # **身份字段随消息交给框架**（`CL-8da90dd80935` MUST 要求消费七项）。
    # 落点是 `Msg.metadata`——该框架 2.0.6 的消息自带这个字段，可带任意映射。
    #
    # 不交的后果不是报错：框架侧拿不到调用者是谁、在哪个空间，
    # 宿主在 Agent 里配的按租户策略、按空间取数据全都无从生效，
    # 而每一次调用看起来都正常完成。
    #
    # **`stream` 不进去**：它是本 runtime 的出流形态，不是框架的输入——
    # 交进去等于让框架去猜调用方要不要流式，而那件事由本 runtime 决定。
    # 该项的不消费登记在详设 §2.4。
    # 值不止字符串：下面按条件写入的 Part 是 `MessagePart` 列表，宿主透传映射的值类型也不定。
    # 沿革见台账 NAR-0292。
    metadata: dict[str, Any] = {
        "tenantId": request.tenant_id,
        "userId": request.user_id,
        "spaceId": request.space_id,
        "conversationId": request.conversation_id,
    }
    # **本轮消息携带的 Part 放进 `Msg.metadata`，不放进 `content`**（FEAT-036 R-RT-2）。
    #
    # 该框架有 `DataBlock`，看着正合适，但它的设计用途就是作为多模态输入转发给模型接口
    # （`agentscope/formatter/_formatter_base.py` 的文档写明 `DataBlock` 会被转发到 API）——
    # 用它装 raw 等于把文件字节直送 LLM，违反权威禁止项「raw 解码后不得直接进入 LLM 上下文」。
    # 格式化器不读 `metadata`（2.0.6 实查，`formatter/` 下零引用），业务 Agent 在 `reply`
    # 里从 `inputs.metadata` 取用。data 同理不序列化进文本块。
    #
    # **本轮消息不带片段时不写键**——纯文本请求交给框架的消息与今天逐字节相同（A2A 纯文本
    # 消息在构造期已退化、不带片段键）。只带文本片段也写：它们只来自自定义 REST 入口的
    # 表单字段（FEAT-036 R-RT-4），与 agent-core 适配件 `_put_parts` 同一规则。
    parts = request.last_user_parts()
    if parts:
        metadata[PARTS_METADATA_KEY] = parts
    # 宿主的透传映射原样带上——权威把它列为「透传 Map」。
    # **放在身份与 Part 之后**：同名键以宿主给的为准，本层不覆盖它。
    metadata.update(dict(request.metadata or {}))
    return Msg(
        name="user",
        role="user",
        content=[TextBlock(type="text", text=text)],
        metadata=metadata,
    )

