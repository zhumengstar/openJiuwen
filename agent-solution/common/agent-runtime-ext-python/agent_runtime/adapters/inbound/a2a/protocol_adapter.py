# coding: utf-8

"""A2A 协议隔离：RequestContext → ServeRequest（去协议化，FEAT-001 §1.2）。

A2A 协议对象不得穿透到 application/domain——本模块把 a2a-sdk RequestContext 归一为框架无关
的 ServeRequest。duck-typed 消费 context（get_user_input/context_id/metadata/
call_context），本身不 import a2a-sdk（可裸测）。
"""

from __future__ import annotations

from typing import Any, Optional

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import is_blank_text, targeted_results
from agent_runtime.domain.message_part import KIND_TEXT, PART_KINDS, MessagePart
from agent_runtime.domain.remote.delegation import REMOTE_TOOL_INPUT_TARGET_MIXED

TASK_ID_META_KEY = ServeRequest.TASK_ID_META_KEY

#: 层级路径在 metadata 中的键。**定义在领域层**——本模块只是引用，
#: 内层（application）也要读它，键定义在适配层会让依赖方向倒过来。
SUB_TASK_PATH_META_KEY = ServeRequest.SUB_TASK_PATH_META_KEY
REQUEST_BODY_META_KEY = ServeRequest.REQUEST_BODY_META_KEY
REMOTE_TOOL_INPUTS_META_KEY = ServeRequest.REMOTE_TOOL_INPUTS_META_KEY

#: 文本片段 metadata 上指明「这段输入回应哪一个等待点」的键，逐字取上游
#: `A2AProtocolAdapter` 的 `extractText`（`textPart.metadata().get("toolCallId")`）。
#: 取值是中断投影里的委托关联键。
_TARGET_METADATA_KEY = "toolCallId"


class RemoteToolInputTargetMixed(ValueError):
    """同一条消息里定向与未定向的文本片段混用（上游 L2 `Feat-Func-019` §10「混用」行）。

    **在构造执行请求之前整体拒绝，不产生部分目标输入**：只取定向那几段，未定向那段就被
    静默丢掉；把未定向那段也算进去，又不知道它回应谁。上游 `extractText` 同处抛出
    `IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_MIXED")`。

    **异常正文就是这个码，一字不加**：上游协议库把它包进对外内部错误的正文
    （`Agent execution failed: REMOTE_TOOL_INPUT_TARGET_MIXED`），入站执行器照样包
    （`executor.py` 的 `_execute`），客户端据这段文本认出这类拒绝。
    """


def to_execution_context(context: Any) -> ServeRequest:
    """A2A RequestContext → ServeRequest（权威 7 字段；缺失字段整簇一起补，不单加半成品）。

    messages ← get_user_input()（message parts 文本，归一为 [{role:user,content}]）
    加完整 Part 集合（`_parts_of`，FEAT-036 R-RT-1；**不带三类非文本 Part 时形状不变**，
    见 `ServeRequest.of_parts`）；
    conversation_id ← context_id（兼任 session key，`CL-07ad0ea879f7`）；
    tenant_id ← 请求头 `x-tenant-id`（不取请求上下文的 `tenant`，理由见赋值处）。
    task/agent/state_key 属「状态作用域」簇，当前不承载（`CL-8da90dd80935`）。

    **任务标识以关联事实的形态进 metadata**，键 `task_id`。它不是把「状态作用域」簇的
    `task` 字段提前落地——那一簇要整簇补齐、不单加半成品字段；此处只是把一个协议侧已有
    的关联标识透传下去，与 `agent` 走 metadata 的做法同构。

    远端委派批次需要它定位承载批次快照的影子任务（Feat-Func-004b §5.1，键形如
    `shadow:{智能体标识}:{父任务标识}`）。缺它则批次标识无法跨轮保持，多成员批次的
    续接会因成员会话标识每轮变化而在远端对不上。

    **按调用标识定向交回的端侧工具结果**进 metadata 的 `runtime.remoteToolInputs`（FEAT-009）：
    文本片段元数据带 `toolCallId` 的，按标识归组（上游 `A2AProtocolAdapter.extractText` 与
    `trustedMetadata` 同形）。定向与不定向的文本片段混用时抛 `ResultTargetMixed`，由执行器
    照上游转成内部错误（`-32603`）。**纯文本片段在 `of_parts` 里不进 Part 集合**，片段元数据只在这一步还看得到，
    故归组必须在这里做。
    """
    metadata = getattr(context, "metadata", None)
    merged = _client_metadata(metadata)
    parts = _parts_of(getattr(context, "message", None))
    targets = targeted_results(parts)
    if targets:
        merged[ServeRequest.TARGETED_RESULTS_META_KEY] = targets
    task_id = getattr(context, "task_id", "") or ""
    if task_id:
        merged[TASK_ID_META_KEY] = task_id
    path = _sub_task_path_of(getattr(context, "message", None))
    if path:
        merged[SUB_TASK_PATH_META_KEY] = path
    body = _request_body_of(getattr(context, "message", None))
    if body:
        merged[REQUEST_BODY_META_KEY] = body
    # **定向续轮输入在这里解析，不能留到下游**：纯文本消息走 `of_text`，片段连同各自的
    # metadata 在构造时就被丢掉，下游再也看不到哪段文本回应哪个等待点。
    targeted = targeted_inputs_of(getattr(context, "message", None))
    if targeted:
        merged[REMOTE_TOOL_INPUTS_META_KEY] = targeted
    headers = _headers_of(context)
    return ServeRequest.of_parts(
        # 文本仍按协议库的取法（多个文本片段以 `\n` 拼接）——**纯文本路径的取值一行不改**。
        # Part 集合是**另加**的一条投影，不取代它：`adapters/outbound/agentcore/handler.py`
        # 等六处消费方读的都是 `last_user_query()`，换掉取法就是在一个与本特性无关的
        # 面上改行为。
        context.get_user_input() if hasattr(context, "get_user_input") else "",
        parts,
        conversation_id=getattr(context, "context_id", "") or "",
        # **租户只取请求头 `x-tenant-id`，不取请求上下文的 `tenant`**。后者是协议库把客户端
        # 自填的请求参数 `params.tenant` 原样放进来的（a2a-sdk 1.0.0
        # `server/routes/jsonrpc_dispatcher.py` 的 `handle_requests`），采信它等于让客户端
        # 盖掉网关写入的受信租户头。权威 FEAT-001 L2 的入站 header 透传约定只认请求头白名单；
        # 上游 `A2AProtocolAdapter.toServeRequest` 同形（上游提交 1d84f41 删掉了协议租户的读取）。
        tenant_id=headers.get("x-tenant-id", ""),
        # **身份三项从请求头取，与上游同源同默认值**：照上游 `A2AProtocolAdapter.toServeRequest`，
        # `userId` 缺省 `anonymous`、`spaceId` 缺省 `default`、`tenantId` 有才设。
        #
        # **它们不是死字段**：同一份处理器 `adapters/outbound/agentcore/handler.py` 的
        # `_request_envs` 把它们组装成执行环境交给框架，走自定义 REST 入口时拿得到
        # （`adapters/inbound/rest/mobile_bank.py` 从 `x-user-id` 取）。本入口不传，同一个
        # handler 就被两条入口喂了不同的执行输入，而「生态融入」要的正是「把 handler 从
        # Java 侧搬过来行为不变」。沿革见台账 NAR-0058。
        user_id=headers.get("x-user-id", "anonymous"),
        space_id=headers.get("x-space-id", "default"),
        # **按本次调用的真实方法取**，不是恒定值：写死真或假都会让执行输入的流式位与实际调用
        # 不符，且无任何报错；执行器也不覆写它。
        #
        # 上游的覆写点取自调用上下文的状态：`A2AAgentExecutor` 据
        # `ctx.getCallContext().getState().get("_a2a_stream")` 分流。那个键由**它自建的控制器**
        # 写入（同目录 `A2aJsonRpcController` 一处置假、另一处置真）——我方用协议库的
        # dispatcher，没有那个控制器，也就没有那个键。
        #
        # 协议库自己留了等价的标记，见 `_is_streaming`。**语义对齐上游、绑定隔离在本层**，
        # 正是「生态融入」要的形态。沿革见台账 NAR-0059。
        stream=_is_streaming(context),
        metadata=merged,
        # **本入口的文本片段就是主输入本身**（上面第一个实参由它们拼成），不另作片段带出：
        # 只带文本片段的消息整条退化为纯文本构造，纯文本调用的形状零变化（FEAT-036 纯文本兼容）。
        text_parts_are_content=False,
    )


#: 协议库判为流式的两个方法名。取自它自己的路由分支——
#: `.venv/lib/python3.12/site-packages/a2a/server/routes/jsonrpc_dispatcher.py` 的 `handle_requests`
#: 的 `if method in ('SendStreamingMessage', 'SubscribeToTask')`。
#: **两个都要**：只认前者会让订阅既有任务的那条路被判成非流式。
_STREAMING_METHODS = ("SendStreamingMessage", "SubscribeToTask")


def _is_streaming(context: Any) -> bool:
    """本次调用是不是流式。

    判据是协议库写进调用上下文的方法名——
    `.venv/lib/python3.12/site-packages/a2a/server/routes/jsonrpc_dispatcher.py` 的 `handle_requests`
    的 `call_context.state['method'] = method`，与它取请求头那一处同一个位置
    （见 `_headers_of`）。

    **取不到时按非流式**：与上游的缺省一致（其 `_a2a_stream` 缺失时不调 `setStream`，
    保留 `ServeRequest` 的默认假值），也与 `SendMessage` 这条阻塞路径的语义一致。
    宿主换掉上下文构造器、或直接调执行器而不经 JSON-RPC 派发时会走到这一支。
    """
    call_context = getattr(context, "call_context", None)
    state = getattr(call_context, "state", None)
    if not isinstance(state, dict):
        return False
    return state.get("method") in _STREAMING_METHODS


def _headers_of(context: Any) -> dict[str, str]:
    """从协议库的调用上下文取请求头；取不到即空。

    **头是可取的**：`a2a/server/routes/common.py` 的
    `DefaultServerCallContextBuilder.build` 逐字写着 `state['headers'] = dict(request.headers)`，
    而 `RequestContext.call_context` 把那个上下文暴露出来。
    键名按 HTTP 惯例大小写不敏感，故统一小写后再取。

    宿主换掉上下文构造器时可能取不到——那时回落为空，各字段走各自的缺省值。
    """
    call_context = getattr(context, "call_context", None)
    state = getattr(call_context, "state", None)
    raw = state.get("headers") if isinstance(state, dict) else None
    if not isinstance(raw, dict):
        return {}
    return {str(k).lower(): str(v) for k, v in raw.items()}


#: 消息元数据里承载客户端引用的键（Feat-DFX-003b §4.8.1 字段表：A2A 消息元数据与 REST 请求体的
#: 同名字段 `clientRef`）。上游 Java 这一项没有来源（`SessionGuardrailAuditIdentity.resolve` 恒给空串），
#: 取法按详设。
CLIENT_REF_KEY = "clientRef"


def client_ref_of(context: Any) -> str:
    """本次请求消息元数据里的客户端引用；取不到（无消息、元数据缺、值非字符串）返回空串。

    读的是**消息**的元数据（`context.message.metadata`），不是请求参数的元数据
    （`context.metadata` 是 `params.metadata`，端侧工具面 `clientTools` 在那里）。
    元数据是 protobuf `Struct`，经 `_to_native` 归一后再取键；空值由身份构造件降级。
    """
    message = getattr(context, "message", None)
    if message is None:
        return ""
    metadata = _to_native(getattr(message, "metadata", None))
    if not isinstance(metadata, dict):
        return ""
    value = metadata.get(CLIENT_REF_KEY)
    return value if isinstance(value, str) else ""


def _sub_task_path_of(message: Any) -> tuple[str, ...]:
    """从消息的数据片段取层级路径；取不到返回空元组（Feat-Func-004b §6.3.1.1）。

    **取不到不阻断**：路径缺失既可能是纯本版部署（无人写入，§13 已登记），
    也可能是首跳（本来就没有父路径）。两者都不该让调用失败——
    按空处理的后果是「这一跳被当成首跳」，比拒绝服务轻。

    **协议对象的转换延迟到用时**：本模块声明可裸测，故不在导入期绑定 protobuf。
    片段已是映射时直接用（裸测与非 protobuf 传输都走这条），是 protobuf 时才转。
    """
    session_ctx = session_context_of(message)
    path = session_ctx.get("sub_task_path") if session_ctx else None
    if isinstance(path, (list, tuple)):
        return tuple(str(p) for p in path)
    return ()


def _request_body_of(message: Any) -> dict:
    """从消息的数据片段取原始请求体；取不到返回空映射。

    存量的 A2A 侧把上一跳的 REST 请求体放在数据片段的 `body` 键
    （`applications/a2a_service/orchestrator/executor.py` 的 `_extract_request_info`），
    再原样交给宿主 Agent。本版同样只透传，不解释。
    """
    session_ctx = session_context_of(message)
    body = session_ctx.get("body") if session_ctx else None
    return dict(body) if isinstance(body, dict) else {}


#: 我方控制面载荷在数据片段里的顶层键。`session_context_of` 消费它取
#: `sub_task_path`／`body`（Feat-Func-004b 范畴），出站侧由
#: `adapters/outbound/remote/client.py` 的 `_build_request` 构造。
#: **两处共用一个常量**：各写各的字面量时，改一处就漏一条链路，而两边各自看都正常。
_CONTROL_PAYLOAD_KEY = "session_context"


def _parts_of(message: Any) -> list[MessagePart]:
    """协议消息 → 完整 Part 集合（保序，FEAT-036 R-RT-1／`:64`）。

    四类内容按协议库 `Part` 的 `oneof content` 判别（`text`/`raw`/`url`/`data`），
    `filename`/`media_type` 与内容并列保留（`FEAT-036:63`）。取不到消息或消息不带片段
    时返回空列表——与本模块其余取值一致，**取不到不阻断**。

    ## 必须剔除我方的控制面片段，否则它会漏给业务 Agent

    `session_context_of` 今天消费一个 `data` 型片段作为我方的链路控制载荷
    （`session_context` → `sub_task_path`／`body`）。**一旦开始保留全部 Part，
    这个片段就会跟着漏进业务 Agent 看到的集合里**——业务 Agent 会看到一个它没发过、
    也读不懂的结构化参数，而多跳链路上每一跳都会有一个。

    这与本模块已有的纪律是**同一口径**：`_CONTROL_KEYS` 对 metadata 做的正是同一件事，
    其说明逐字写着「客户端若在自己的请求里带了同名键，**不采信**」。差别只在那里守的是
    metadata、这里守的是 parts。

    **按内容判、不按位置判**：出站构造把控制面片段恒放在末位，但入站不依赖那个约定
    ——依赖位置意味着任何一个不按我方约定拼报文的对端都会让控制面片段漏出去，
    而报文是对端拼的。

    ## 协议对象的转换延迟到用时

    本模块声明可裸测（模块文档首段），故不在导入期绑定 protobuf。判别 `kind` 时先试
    protobuf 的 `WhichOneof`，不是 protobuf 对象（裸测的替身、非 protobuf 传输）才按
    「哪个内容键有值」判——与 `_sub_task_path_of`／`_as_mapping` 同法。
    """
    parts = getattr(message, "parts", None)
    if not parts:
        return []
    collected: list[MessagePart] = []
    for part in parts:
        kind = _kind_of(part)
        if kind is None:
            continue
        if kind == "data":
            payload = _to_native(_field_of(part, "data"))
            if isinstance(payload, dict) and _CONTROL_PAYLOAD_KEY in payload:
                continue
            collected.append(_message_part(part, kind, data=payload))
            continue
        collected.append(_message_part(part, kind))
    return collected


def _message_part(part: Any, kind: str, *, data: Any = None) -> MessagePart:
    """单个协议片段 → 领域 Part。`data` 已由调用方归一时直接传入，不重复转换。

    **`raw` 只收字节，不在此处解 base64**。生产路径上片段是 protobuf 对象，
    base64→bytes 已由协议库的 JSON 映射做完（`bytes` 字段的 JSON 表示就是 base64
    字符串）；合法性则由 `part_rules` 在解析之前对着原始字符串判过。
    在这里再解一次 base64 等于把传输编码搬进去协议化，且与守卫成两份实现。

    **代价**：非 protobuf 的片段（裸测替身、非 protobuf 传输）若把 `raw` 写成 base64
    字符串，这里取不到字节、落成空 `raw`。**那条路径必须直接传 `bytes`**。
    """
    raw = _field_of(part, "raw")
    return MessagePart(
        kind=kind,
        text=str(_field_of(part, "text") or ""),
        # **`bytearray` 要转成 `bytes` 再交出去**：`MessagePart.raw` 声明的是 `bytes`，
        # 而协议库解出来的可能是 `bytearray`（两者运行期都能用，静态上不是一回事）。
        # 原来写 `isinstance(raw, (bytes, bytearray))` 收窄到联合类型就直接传，
        # mypy 报 `arg-type`；转一次既让类型成立，也让下游拿到的形态唯一——
        # 值对象里放两种可能的字节类型，等于把这个歧义传给每一个消费方。
        raw=bytes(raw) if isinstance(raw, (bytes, bytearray)) else b"",
        url=str(_field_of(part, "url") or ""),
        data=data,
        # wire 上是 `mediaType`，protobuf 生成的属性名是 `media_type`。**两个名字都试**：
        # 裸测的替身与非 protobuf 传输按 wire 名写，protobuf 对象按属性名。
        filename=str(_field_of(part, "filename") or ""),
        media_type=str(_field_of(part, "media_type", "mediaType") or ""),
        metadata=_native_mapping(_field_of(part, "metadata")),
    )


def _kind_of(part: Any) -> Optional[str]:
    """判别片段承载的是四类内容里的哪一类；判不出返回 `None`（该片段整条跳过）。

    **纯空白文本按「判不出」处理**，与上游 Java 同判：它的 `textContent` 对
    `isBlank()` 的文本返回空，该片段在归一化时被整条跳过。只把空串与 `None` 当作缺失的话，
    `"   "` 会被判成 text 片段，一个无有效内容的请求就会走完全链、创建 Task、产出「成功」终答。

    **空白语义只对 `text` 成立**：`raw`/`url`/`data` 三类在 Java 侧只判 `null`。
    沿革见台账 NAR-0060。
    """
    which = getattr(part, "WhichOneof", None)
    if callable(which):
        try:
            kind = which("content")
        except Exception:  # noqa: BLE001  非本形状的 protobuf：回落到按键判
            pass
        else:
            # **协议库判出来的就是最终答案**，只有纯空白文本这一种要覆盖掉。
            if kind == KIND_TEXT and _is_blank_text(_field_of(part, KIND_TEXT)):
                return None
            return kind
    for kind in PART_KINDS:
        value = _field_of(part, kind)
        if value in (None, "", b""):
            continue
        if kind == KIND_TEXT and _is_blank_text(value):
            continue
        return kind
    return None


def _is_blank_text(value: Any) -> bool:
    """文本片段是否为空白：非字符串、空串、纯空白都算。

    纯空白照上游 `A2aJsonRpcParamsParser.textContent` 的 `isBlank()` 判（`is_blank_text`），
    不用 `str.strip`：只由不换行空格或 U+0085 组成的文本上游是有效片段。沿革见台账 NAR-0061。
    """
    return not isinstance(value, str) or is_blank_text(value)


def _field_of(part: Any, *names: str) -> Any:
    """按名取片段的字段，映射与对象两种形态都支持；一个都取不到返回 `None`。"""
    for name in names:
        if isinstance(part, dict):
            if name in part:
                # 已判过成员存在，`.get` 与下标取值等价；用 `.get` 是因为上游
                # CodeCheck 的 get-dict-value-exception 只认形态、不看前面的判定。
                return part.get(name)
            continue
        value = getattr(part, name, None)
        if value is not None:
            return value
    return None


def _native_mapping(value: Any) -> dict:
    """片段自带的 metadata → 原生映射；不是映射时返回空映射。"""
    native = _to_native(value)
    return native if isinstance(native, dict) else {}


def session_context_of(message: Any) -> dict:
    """从消息的数据片段取会话上下文；取不到返回空映射。

    **两处消费它**：本模块算调用深度（路径字段），入站执行器落库写侧（§2.3.1.1）。
    提成一处的理由不是省代码——是让「片段长什么样」只有一个判定点，
    两处各写一套时，一处改了另一处不会报错。
    """
    parts = getattr(message, "parts", None)
    if not parts:
        return {}
    for part in parts:
        data = getattr(part, "data", None)
        if data is None:
            continue
        payload = _as_mapping(data)
        session_ctx = (
            payload.get(_CONTROL_PAYLOAD_KEY) if isinstance(payload, dict) else None
        )
        if isinstance(session_ctx, dict):
            return session_ctx
    return {}


def targeted_inputs_of(message: Any) -> dict[str, str]:
    """协议消息 → 定向续轮输入（委托关联键 → 输入文本）；消息没有定向片段时为空映射。

    逐步照上游 `A2AProtocolAdapter` 的 `extractText`（上游 L2 `Feat-Func-019` §6.3 第 3 条）：

    - 只看文本片段；片段 metadata 的 `toolCallId` 是字符串且照 Java `isBlank` 不为空白（`is_blank_text`）
      即为定向片段——只由 U+00A0 或 U+0085 组成的键在上游不是空白，是一个定向键（待修清单 N117）；
    - 同一委托关联键的多个片段按出现顺序**直接拼接**（不加分隔符），不同键互不拼接，
      映射按各键首次出现的顺序排列——定向续轮按这个顺序发起；
    - 定向与未定向的文本片段混用即抛 `RemoteToolInputTargetMixed`；
    - 空白文本也算文本片段：上游按片段类型判，不看内容。

    非文本片段（文件、数据）不参与判定，与上游同。
    """
    parts = getattr(message, "parts", None)
    if not parts:
        return {}
    grouped: dict[str, list[str]] = {}
    untargeted = False
    for part in parts:
        if not _is_text_part(part):
            continue
        target = _native_mapping(_field_of(part, "metadata")).get(_TARGET_METADATA_KEY)
        if isinstance(target, str) and not is_blank_text(target):
            grouped.setdefault(target, []).append(str(_field_of(part, KIND_TEXT) or ""))
        else:
            untargeted = True
    if grouped and untargeted:
        raise RemoteToolInputTargetMixed(REMOTE_TOOL_INPUT_TARGET_MIXED)
    return {target: "".join(texts) for target, texts in grouped.items()}


def _is_text_part(part: Any) -> bool:
    """片段是不是文本片段，**不看内容是否空白**（上游 `part instanceof TextPart`）。

    protobuf 片段按 `oneof content` 判：它的 `text` 属性对非文本片段也返回空串，按属性判会把
    文件与数据片段误认成空文本。非 protobuf 的片段（裸测替身）按 `text` 是不是字符串判。
    """
    which = getattr(part, "WhichOneof", None)
    if callable(which):
        try:
            return which("content") == KIND_TEXT
        except Exception:  # noqa: BLE001  非本形状的 protobuf：回落到按键判
            pass
    return isinstance(_field_of(part, KIND_TEXT), str)


#: runtime 自己在 metadata 上使用的**控制键**。客户端带同名键一律剔除。
#:
#: **不采信客户端带的控制键**，与本包既有纪律同一口径：执行器对续接锚点只从 Task 上找回，
#: 客户端在自己的请求里带的同名键不采信——采信它等于把控制权交给客户端。
#:
#: 五个键的权威值都由本模块或领域层自己写：任务标识与层级路径由本模块从协议上下文取，
#: 定向续轮输入与定向交回的端侧工具结果由本模块从文本片段解析，续接标记只由
#: `ServeRequest.for_resume` 写。客户端在这五个键上说什么都不作数——两个定向键在上游是
#: 同一个键，同样剔除后按片段重建（`A2AProtocolAdapter` 的 `RESERVED_METADATA_KEYS`）。
#: 沿革见台账 NAR-0062。
_CONTROL_KEYS = frozenset(
    {
        ServeRequest.TASK_ID_META_KEY,
        ServeRequest.SUB_TASK_PATH_META_KEY,
        ServeRequest.RESUME_META_KEY,
        # 定向续轮输入只由本模块从文本片段解析写入（上游 `RESERVED_METADATA_KEYS` 同列
        # `runtime.remoteToolInputs`）：采信客户端带的同名键，等于让它绕过片段校验直接指定续发谁。
        ServeRequest.REMOTE_TOOL_INPUTS_META_KEY,
        ServeRequest.TARGETED_RESULTS_META_KEY,
    }
)


def _client_metadata(metadata: Any) -> dict:
    """客户端 metadata → 可交给领域层的映射：**归一类型 + 剔除控制键**。

    ## 为什么要归一类型

    我方根设计 `L2-overview.md` 的 §2.1 写着「**A2A wire 类型不穿透**」。协议报文里的 metadata
    是 protobuf `Struct`，`dict()` 只拆一层：标量是原生值，嵌套值仍是 `Struct`、列表仍是
    `ListValue`。不归一，wire 类型就穿透进 `ServeRequest.metadata`，领域层那几个
    `isinstance(..., dict)` / `isinstance(..., (list, tuple))` 判别**对任何直接来自 A2A 报文的
    嵌套值恒为假**。

    ## 为什么要剔除控制键

    只归一不剔除会打开注入面：客户端能在自己的报文里塞一个 `_resume` 把请求伪造成续接。
    不归一时 `_resume` 是 `Struct` 而不是 `dict`、`is_resume` 恒假，安全只建立在这个类型
    不匹配上。两件事必须一起做。

    未被剔除的其余键照常透传——它们是业务侧的关联事实，不是 runtime 的控制面。
    沿革见台账 NAR-0063。
    """
    if metadata is None:
        return {}
    native = _to_native(metadata)
    if not isinstance(native, dict):
        return {}
    return {key: value for key, value in native.items() if key not in _CONTROL_KEYS}


def _to_native(value: Any) -> Any:
    """把协议库的结构值递归归一为 Python 原生类型。

    `Struct` 与 `ListValue` 都是 protobuf 消息，交给协议库自己的 JSON 映射转换——
    **不手写字段遍历**：那等于在本模块里重实现一遍协议库的类型映射，
    它变了这里不会有任何症状。
    """
    if isinstance(value, dict):
        return {str(key): _to_native(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_to_native(item) for item in value]
    if isinstance(value, (str, bool, int, float)) or value is None:
        return value
    try:
        from google.protobuf.json_format import MessageToDict  # noqa: PLC0415
        from google.protobuf.message import Message as _ProtoMessage  # noqa: PLC0415

        if isinstance(value, _ProtoMessage):
            return _to_native(MessageToDict(value))
    except Exception:  # noqa: BLE001  非 protobuf 或转换失败：原样交出，由消费方兜底
        return value
    return value


def _as_mapping(data: Any) -> dict:
    """协议数据片段 → 映射；转不动时返回空映射（不抛——读不到路径按首跳处理）。"""
    if isinstance(data, dict):
        return data
    try:
        from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

        converted = MessageToDict(data)
    except Exception:  # noqa: BLE001  非 protobuf 或转换失败：按取不到处理
        return {}
    return converted if isinstance(converted, dict) else {}
