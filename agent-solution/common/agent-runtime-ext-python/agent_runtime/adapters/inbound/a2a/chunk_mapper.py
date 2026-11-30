# coding: utf-8

"""QueryChunk → A2A 事件（FEAT-001 §4.3）。

映射（对齐存量 channels/dict_to_a2a + orchestrator/executor 的事件构造）：
  - `chunk`     → TaskArtifactUpdateEvent（DataPart 载 frame={type, content, plugin?, **data}）
                  **含终答内容帧**——终答不得被终止标记吞掉（002 §4.1 红线）
  - `interrupt` → TaskStatusUpdateEvent(state=INPUT_REQUIRED, message=提示)（FEAT-008）
  - `error`     → TaskStatusUpdateEvent(state=FAILED, message=错误)
  - **完成**    → 不是某种 chunk 类型，而是**流正常结束**（002 §2.4 红线）；
                  由 executor 在流结束后补 COMPLETED 终态（并随带终答文本）。

a2a-sdk protobuf 绑定隔离在本 inbound 包。
"""
from __future__ import annotations

import json
import logging
import uuid
from collections.abc import Mapping, Sequence
from datetime import datetime, timezone
from typing import Any, NamedTuple, Optional

from a2a.types.a2a_pb2 import (
    ROLE_AGENT,
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_SUBMITTED,
    TASK_STATE_WORKING,
    Artifact,
    Message,
    Part,
    Task,
    TaskArtifactUpdateEvent,
    TaskStatus,
    TaskStatusUpdateEvent,
)
from google.protobuf.json_format import MessageToDict, ParseDict
from google.protobuf.struct_pb2 import ListValue, Struct, Value

from agent_runtime.adapters.a2a_wire import (
    ERROR_FALLBACK_CODE as _ERROR_FALLBACK_CODE,
)
from agent_runtime.adapters.a2a_wire import (
    ERROR_METADATA_KEY as _ERROR_METADATA_KEY,
)
from agent_runtime.adapters.a2a_wire import (
    ERROR_SCHEMA_VERSION as _ERROR_SCHEMA_VERSION,
)
from agent_runtime.adapters.a2a_wire import (
    RESPONSE_METADATA_META_KEY as _RESPONSE_METADATA_META_KEY,
)
from agent_runtime.adapters.a2a_wire import (
    TERMINAL_RESULT_META_KEY as _TERMINAL_RESULT_META_KEY,
)
from agent_runtime.adapters.inbound.wire_values import (
    json_safe,
    response_metadata_json_safe,
)
from agent_runtime.domain.interrupt_anchor import (
    INTERACTION_BATCH_MESSAGE,
    INTERACTION_MESSAGE_FIELD,
    INTERACTION_TYPE,
    INTERACTION_TYPE_FIELD,
    INTERRUPT_METADATA_KEY,
    RECOVERY_POINT_FIELD,
    PendingToolCall,
    client_tool_interrupt,
    interaction_batch,
    is_blank_text,
    pending_calls_of,
    recovery_point_of,
)
from agent_runtime.domain.result import QueryChunk


def _data_part(data: dict[str, Any]) -> Part:
    """构造数据片段。**先做 wire 规范化再交给协议库**。

    协议库的 `Struct.update` 对非 JSON 原生值直接抛 `ValueError: Unexpected type`，
    而该异常会穿到执行器的兜底、被包成内部错误，**整个 Task 失败**——
    已入队的内容帧与后续帧一并作废。而这类值真实会出现（agent-core 的输出
    可能透传 `datetime` 一类）。规范化件与自定义 REST 入口共用同一份，
    两条入口对同一份输出因此给出同一种形态（`CL-637f381ea25c` 的语义归一）。
    """
    struct = Struct()
    struct.update(json_safe(data))
    value = Value()
    value.struct_value.CopyFrom(struct)
    part = Part()
    part.data.CopyFrom(value)
    return part


#: FEAT-027 的生产者标签键。
AGENT_EVENT_KEY = "agentEvent"

# 续接锚点的两个键**在领域层**：入站写、出站的总线投影读，
# 是两侧共享的一份约定，谁拥有它都会让另一侧横向依赖过来。
# 从这里再导出一次，是为了不改本模块既有的对外引用面。


def _status_timestamp() -> datetime:
    """状态时间戳的取值。**本模块所有 `TaskStatus` 共用这一个来源。**

    对标 Java `RemoteInvocationBatchCoordinator.saveShadow` 用 `OffsetDateTime.now()` 填这个字段；
    存量四处构造点全不填，按用户裁定补上以对齐对标。

    **带时区**：protobuf 的 `Timestamp` 按 UTC 存，不带时区的 `datetime` 会被当成本地时间，
    于是同一时刻在不同时区的部署里序列化出不同的 wire 值。

    单独成函数是为了让判据能替换它——同一批状态事件的时间戳必须可预期，
    否则「时间戳存在且单调」这件事只能靠比对系统时钟来断言。沿革见台账 NAR-0013。
    """
    return datetime.now(timezone.utc)


def _text_message(text: str) -> Message:
    """智能体状态消息：单个文本片段，角色为**智能体**。

    本模块的状态消息（完成终态随带的终答、等待输入的提示、失败文案）都从这里构造。
    角色是协议定义的必填字段：不写时取值停在「未指定」，序列化时整个省略，
    按必填校验的客户端会拒收整条响应。上游 `A2AAgentExecutor` 构造的每一条智能体状态消息
    都置 `ROLE_AGENT`，存量 v0.1.1 的完成消息（`agent_adapter._completed`）同样如此。
    """
    part = Part()
    part.text = text
    return Message(message_id=str(uuid.uuid4()), role=ROLE_AGENT, parts=[part])


def _interrupt_message(
    text: str,
    interaction_id: str,
    pending: tuple[PendingToolCall, ...] = (),
    public_interrupt: Optional[dict[str, Any]] = None,
    interaction: Optional[dict[str, Any]] = None,
) -> Message:
    """中断状态消息：提示文本 + 中断键（续接锚点，或端侧工具的交互项）。

    角色置为**智能体**：这条消息由智能体产生，不是客户端发来的。对标读回中断键时
    会校验角色，角色不对则视为没有——两侧形态一致才能互相读懂。

    **中断键的值按来源区分**：

    - 端侧工具等待点（`pending` 非空，FEAT-009）：**与上游同名同形**，取值即上游
      `A2AAgentExecutor.statusMessage` 放进中断键的那一份（`JiuwenCoreAgentHandler`
      的 `normalizeInterrupts`）——单个待决时是交互项本身，多个时是
      `{type, message: "interaction batch", items}`。交互项带调用标识、工具名、说明文字、
      `context.arguments` 与框架原始载荷，客户端据它执行工具；**续接时 runtime 从这里
      找回待决集合与锚点**（`pending_calls_from_task`／`recovery_point_from_task`）。
      上游这里不写锚点，本侧也不写：锚点由调用标识给出（`recovery_point_of`）
    - 没有完整交互项的锚点中断：`{recovery_point_id: <锚点>}`，锚点为空时**不写这个键**，而不是写一个
      空值。空值会让读取侧以为存在锚点、据此走 id 绑定的续接路径，而框架期待的是
      非绑定形态——那比没有锚点更糟
    - 框架适配件给出的单个一般中断：保留完整交互项，必要时补续接锚点；多个中断的批量信封
      带 `items`，取 `interaction`（`_wait_point`）给出的那一份

    **写入前先做 wire 规范化**：交互项里的框架原始载荷可能带非 JSON 原生值，协议库的
    结构值直接写入会抛错，整个 Task 随之失败（同 `_data_part` 的说明）。

    参数 pending：本等待点上待决的端侧工具调用，顺序即调用顺序。

    参数 public_interrupt：编排层已按上游写好的整份中断值（远端批次有成员等输入，
    `QueryChunk.public_interrupt`），原样写进中断键。

    参数 interaction：已合成好的中断值（单个一般中断的交互项、批量信封），原样写进中断键。
    """
    message = _text_message(text)
    message.role = ROLE_AGENT
    interrupt = _interrupt_value(interaction_id, pending, public_interrupt, interaction)
    if interrupt:
        message.metadata.update({INTERRUPT_METADATA_KEY: json_safe(interrupt)})
    return message


def _interrupt_value(
    interaction_id: str,
    pending: tuple[PendingToolCall, ...] = (),
    public_interrupt: Optional[dict[str, Any]] = None,
    interaction: Optional[dict[str, Any]] = None,
) -> dict[str, Any]:
    """中断键的值（原生值，未经 wire 规范化）；空字典表示不写中断键。取法见 `_interrupt_message`。"""
    if public_interrupt is not None:
        return dict(public_interrupt)
    if pending:
        return client_tool_interrupt(pending)
    if interaction is not None:
        return dict(interaction)
    return {RECOVERY_POINT_FIELD: interaction_id} if interaction_id else {}


def _wait_text(text: str) -> str:
    """一般等待点的正文：说明文字为空或全空白（上游 `isBlank`）时取 `Input required`（待修清单 N32）。

    照上游 `A2AAgentExecutor.statusMessage`；端侧工具等待点的同一回落见 `_client_tool_wait_text`。
    """
    return INPUT_REQUIRED_TEXT if is_blank_text(text) else text


def _client_tool_wait_text(pending: Optional[PendingToolCall]) -> str:
    """单个端侧工具等待点的正文：取待决调用的说明文字（轨写的「Client tool invocation required: <工具名>」），
    为空或全空白（上游 `isBlank`）时取 `Input required`，照上游 `A2AAgentExecutor.statusMessage`。"""
    message = pending.message if pending is not None else None
    return message if isinstance(message, str) and not is_blank_text(message) else INPUT_REQUIRED_TEXT


def _single_interaction_item(chunk: QueryChunk) -> dict[str, Any]:
    """单个非端侧工具中断的等待点写进中断键的交互项。

    照上游 `JiuwenCoreAgentHandler.normalizeInterrupts`：一轮只有一个中断时，中断键的值就是
    那一个交互项本身（批量信封里的各项取的也是它，`_interaction_of`）；正文照
    `A2AAgentExecutor.statusMessage` 取交互项的 `message`。

    只用于框架适配件写好交互项的中断帧（审批轨挂起的服务端工具、框架问用户工具等）；产出方
    不认识框架交互载荷的中断帧（远端待输入成员、宿主事件翻译件）没有上游交互项可照，仍只写锚点。

    **交互项上另留续接锚点键**（有才写）：本侧判断。上游续接把文本不绑定地交给框架，本侧框架
    续接以锚点绑定交互（`recovery_point_from_task` 经 `recovery_point_of` 读这个键），去掉会让
    续接退化。沿革见台账 NAR-0014。
    """
    item = dict(chunk.interaction or {})
    if chunk.interaction_id and RECOVERY_POINT_FIELD not in item:
        item[RECOVERY_POINT_FIELD] = chunk.interaction_id
    return item


class _WaitPoint(NamedTuple):
    """一轮收齐的中断合成的**一个**等待点：正文与中断键的取材（交给 `_interrupt_message`／`_interrupt_value`）。"""

    text: str
    interaction_id: str = ""
    pending: tuple[PendingToolCall, ...] = ()
    public_interrupt: Optional[dict[str, Any]] = None
    interaction: Optional[dict[str, Any]] = None

    def message(self) -> Message:
        return _interrupt_message(
            self.text, self.interaction_id, self.pending, self.public_interrupt, self.interaction
        )

    def interrupt(self) -> dict[str, Any]:
        """中断键的原生值：整数保持整数，不经协议库结构值（那里只有双精度）读回。"""
        return _interrupt_value(self.interaction_id, self.pending, self.public_interrupt, self.interaction)


def _wait_point(chunks: Sequence[QueryChunk]) -> _WaitPoint:
    """一轮收齐的中断 → 一个等待点。**写进 Task 的与自定义 REST 对外投影的都从这里取**，规则只写一遍。

    - 只有一个：远端批次成员等输入写编排层给的整份信封；端侧工具中断写该调用的交互项、正文取说明文字；
      框架适配件写好交互项的写整份交互项、正文取其 `message`；其余只写锚点、正文取帧的提示。
      正文为空或全空白（上游 `isBlank`）时一律取 `Input required`
    - 多个且全部是端侧工具中断：批量信封由待决调用写出（`client_tool_interrupt`）
    - 其余多个：上游批量信封 `{type, message: "interaction batch", items}`
    """
    if len(chunks) == 1:
        chunk = chunks[0]
        if chunk.public_interrupt is not None:
            return _WaitPoint(
                _wait_text(chunk.content), chunk.interaction_id, public_interrupt=chunk.public_interrupt
            )
        if chunk.pending_call is not None:
            return _WaitPoint(
                _client_tool_wait_text(chunk.pending_call), chunk.interaction_id, (chunk.pending_call,)
            )
        if chunk.interaction is not None:
            item = _single_interaction_item(chunk)
            text = item.get(INTERACTION_MESSAGE_FIELD)
            return _WaitPoint(_wait_text(text if isinstance(text, str) else ""), interaction=item)
        return _WaitPoint(_wait_text(chunk.content), chunk.interaction_id)
    if all(chunk.pending_call is not None for chunk in chunks):
        return _WaitPoint(
            INTERACTION_BATCH_MESSAGE,
            chunks[-1].interaction_id,
            tuple(chunk.pending_call for chunk in chunks if chunk.pending_call is not None),
        )
    return _WaitPoint(
        INTERACTION_BATCH_MESSAGE, interaction=interaction_batch([_interaction_of(chunk) for chunk in chunks])
    )


def _failure_message(
    text: str, code: str, *, numeric_code: Optional[int] = None, retryable: bool = False
) -> Message:
    """失败终态的状态消息：失败文案 + 结构化错误码（详设 §8.1）。

    角色置为**智能体**：这条消息由智能体产生，不是客户端发来的；上游构造失败
    消息时置的也是这个角色。

    **无码时写兜底码，而不是省略这个键**——与上面的续接锚点恰好相反：那里写空值
    比缺键更糟，这里缺键比写兜底值更糟。读取侧把「码为空」与「没有这个键」归成
    同一档、都判为没有结构化错误，于是无码时若整个省略，调用方就分不清**对端不
    支持这个通道**与**对端支持但这次没有码**——前者要退回解析文案，后者说明码
    确实缺失，两种处置不同。

    `numericCode` 与 `retryable` 照上游 `A2aErrorMetadata.encode`：数字码**有才写**，
    没有时不写该字段（不写 0、不写空）；可重试位恒写，取自错误帧，错误帧没带时为假。
    两项的来源是框架异常自带的描述（本地框架适配器从异常取出、随错误帧带来），
    其余错误帧产出点没有这两项，于是数字码缺省、可重试位为假。
    """
    message = _text_message(text)
    message.role = ROLE_AGENT
    value: dict[str, Any] = {
        "schemaVersion": _ERROR_SCHEMA_VERSION,
        "code": code or _ERROR_FALLBACK_CODE,
    }
    if numeric_code is not None:
        value["numericCode"] = numeric_code
    value["retryable"] = retryable
    message.metadata.update({_ERROR_METADATA_KEY: value})
    return message


def recovery_point_from_task(task: Any) -> str:
    """从 Task 找回续接锚点；找不到返回空串。

    **锚点由 runtime 自持并找回，不要求客户端携带**——权威 `FEAT-008` 的两条 MUST
    合起来只允许这种形态：「不新增、不收紧客户端请求格式」使得要求客户端带锚点即为收紧；
    「同 Task 的合法消息必须被视为续接」使得不带锚点的消息也必须能续接。

    **只读一条消息**（`_interrupt_source`），照上游 `A2AAgentExecutor.findStoredInterrupt`：

    1. **有当前状态消息就只读它**——刚发生的那次中断，中断键就在这里；它不带中断键即视为
       没有锚点，**不再往历史里找**
    2. 没有当前状态消息（例如推到执行中的 `WORKING` 不带消息）时，只读**历史里最新一条
       智能体消息**——协议库在状态更新时会把旧状态消息追加进 history，自定义 REST 入口开
       新一轮之后仍能找回

    **不往更早的消息里找**：那里是更早一轮等待点的锚点，工作流入口据它把续接答案绑到那个
    早已结束的节点上，正在等待的节点永远拿不到输入。
    待决集合（`pending_calls_from_task`）从同一条消息读，两者必须同源，否则锚点与集合可能
    分属两次等待。

    角色校验不可省：客户端发来的消息也在 history 里，只是角色不同。不校验角色会让
    客户端伪造的同名键被当作 runtime 自持的锚点采信。

    中断键的值先转成原生值再交领域层取锚点（`recovery_point_of`）：端侧工具等待点
    不写锚点键，锚点由交互项的调用标识给出；形态不符即视为无锚点，**不抛出**——
    锚点缺失是可降级的（退化为非绑定续接），而抛出会让整条续接失败。沿革见台账 NAR-0015。
    """
    interrupt = _native(_interrupt_payload(_interrupt_source(task)))
    return recovery_point_of(interrupt) if interrupt is not None else ""


def pending_calls_from_task(task: Any) -> dict[str, str]:
    """从 Task 找回本等待点上待决的端侧工具调用 `{调用标识: 工具名}`；没有返回空映射。

    **从同 `recovery_point_from_task` 的那一条消息读**（`_interrupt_source`）：有当前状态
    消息只读它，没有才读历史里最新一条智能体消息——待决集合与锚点写在同一个中断键里，
    两者必须从同一条消息读出，否则锚点与集合可能分属两次等待。

    与上游一致，**只从存储里的 Task 找回**（`A2AAgentExecutor.execute` 先删掉请求里的
    `_interrupt`、再放入存储里的那一份），客户端带来的同名键不采信。

    认三种写入形态（`recovery_point_of` 同样都认）：单个待决的交互项、多个待决的
    `items` 信封，以及此前写入的 `{recovery_point_id, items}`——后者仍在存储里的
    Task 照常续接。

    待决项形态非法（缺标识、标识重复、类别混杂）时抛 `PendingItemsMalformed`——
    这份元数据只由 runtime 自己写，形态不对说明存储被改坏了，按上游 `parsePending`
    拒绝，不猜。不是端侧工具的等待点（只有锚点、用户交互）返回空映射，
    调用方退回单锚点形态。

    **中断值不是对象 → 当作缺席**，照上游 `A2AAgentExecutor.interruptFrom`
    （`instanceof Map` 不成立即 `Optional.empty()`，请求里不放 `_interrupt`，续接照常进行）。
    领域层 `pending_calls_of` 对非对象值照上游 `parsePending` 拒绝，那一支只拦直接交进来的值。
    """
    interrupt = _native(_interrupt_payload(_interrupt_source(task)))
    return pending_calls_of(interrupt) if isinstance(interrupt, Mapping) else {}


def permission_pending_from_task(task: Any) -> dict[str, str]:
    """从 Task 找回本等待点上待决的护栏权限确认 `{调用标识: 中断种类}`；没有返回空映射。

    同 pending_calls_from_task 的取法（_interrupt_source），但用领域层
    permission_pending_of 解析（Feat-DFX-003b §2.3.1）。
    """
    from agent_runtime.domain.interrupt_anchor import permission_pending_of

    interrupt = _native(_interrupt_payload(_interrupt_source(task)))
    return permission_pending_of(interrupt)


def _interrupt_source(task: Any) -> Any:
    """存储里的 Task 上读中断值的那一条消息，照上游 `A2AAgentExecutor.findStoredInterrupt`：
    有当前状态消息只取它；没有时取历史里最新一条智能体消息；都没有返回 None。

    **「有当前状态消息」按协议库的字段存在性判**：`a2a_pb2.TaskStatus` 未设置的 `message`
    读出来是一条空消息而不是 None，按 `is not None` 判会把推到执行中（`WORKING` 不带消息）
    的 Task 也当成「有状态消息」，历史里的锚点就再也读不到。进程内替身没有 `HasField`，
    按是否为 None 判。
    """
    status = getattr(task, "status", None)
    if status is not None:
        has_field = getattr(status, "HasField", None)
        present = has_field("message") if callable(has_field) else getattr(status, "message", None) is not None
        if present:
            return status.message
    for message in reversed(list(getattr(task, "history", None) or ())):
        if getattr(message, "role", None) == ROLE_AGENT:
            return message
    return None


def _interrupt_payload(message: Any) -> Any:
    """取智能体消息上的中断键；角色不对、没有该键或结构不符一律返回 None。"""
    if message is None or getattr(message, "role", None) != ROLE_AGENT:
        return None
    metadata = getattr(message, "metadata", None)
    if not metadata:
        return None
    try:
        return metadata[INTERRUPT_METADATA_KEY]
    except (KeyError, TypeError):
        return None


def _native(value: Any) -> Any:
    """协议库的结构值（`Struct`／`ListValue`／`Value`）→ Python 原生类型；原生值原样返回。

    **交给协议库自己的 JSON 映射**，不手写字段遍历——与 `protocol_adapter._to_native` 同一理由。
    存储实现不同，取回的元数据可能是结构值也可能已是原生字典，两种都认。

    **只有一种情形逐项转**：JSON 映射拒写非数与正负无穷（它们不是 JSON 数值），而等待点载荷
    可以带着它们落进 Task（自定义 REST 出口照上游 Jackson 写成字符串）。在这里抛出会让下一次
    请求整轮 500；上游读存储里的 Task 是 Java 对象、不经 JSON 序列化，非数照常读回。
    沿革见台账 NAR-0017。
    """
    if isinstance(value, (Struct, ListValue, Value)):
        try:
            return MessageToDict(value)
        except ValueError:
            return _structured_native(value)
    return value


def _structured_native(value: Any) -> Any:
    """结构值逐项转原生值，数字原样取双精度（含非数与正负无穷）。只在 JSON 映射拒写时用。"""
    if isinstance(value, Struct):
        return {key: _structured_native(item) for key, item in value.fields.items()}
    if isinstance(value, ListValue):
        return [_structured_native(item) for item in value.values]
    kind = value.WhichOneof("kind")
    if kind == "struct_value":
        return _structured_native(value.struct_value)
    if kind == "list_value":
        return _structured_native(value.list_value)
    return None if kind in (None, "null_value") else getattr(value, kind)


def output_to_artifact_event(
    chunk: QueryChunk, *, task_id: str, context_id: str
) -> TaskArtifactUpdateEvent:
    """内容帧（type=chunk）→ artifact 事件。终答帧同样走这里（内容不丢）。"""
    frame: dict[str, Any] = {"type": chunk.event_type, "content": chunk.content}
    if chunk.plugin:
        frame["plugin"] = chunk.plugin
    nested = chunk.data.get("data")
    if isinstance(nested, dict):
        frame.update(nested)
    artifact = Artifact(artifact_id=str(uuid.uuid4()), parts=[_data_part(frame)])
    artifact.metadata.update({"type": chunk.event_type})
    if chunk.is_answer:
        # **终答 artifact 打上游同名的终态标记**（Feat-Func-002b §4.4，经用户批准）。
        # 上游 `ChunkMapper` 对终答 artifact 写 `TERMINAL_RESULT_METADATA=true`，其远端客户端
        # `A2aPartContent.extractTaskResult` 靠这个键取结果：带标记的 artifact 优先，没有标记
        # 就把全部业务 artifact 的内容拼起来。存量无此键，纯增量。
        #
        # **part 形态未对齐，登记为对外兼容与生态融入的冲突**：本 artifact 的 part 是存量
        # 锁定的 DataPart frame（`{"type", "content", ...}`），不是上游的 TextPart 正文；上游
        # `A2aPartContent.extract` 对非信封 DataPart 整体序列化，Java 客户端读到的是这一帧的
        # JSON 串。本仓的远端客户端认得这一帧：流式逐帧映射（出站 `client.py` 的 `_map`）与断流后
        # 查终态、推送回调取结果（出站 `part_content.py` 的 `_own_frame_content`）都取帧里的正文。
        # 沿革见台账 NAR-0018。
        artifact.metadata.update({TERMINAL_RESULT_META_KEY: True})
    return TaskArtifactUpdateEvent(
        task_id=task_id, context_id=context_id, artifact=artifact, append=False, last_chunk=False
    )


#: 远端调用来源在片段元数据里的键。**逐字取自上游**，同一个客户端可能同时对接两侧实现：
#: `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
#: com/openjiuwen/service/app/controller/a2a/ChunkMapper.java` 的 `ChunkMapper` 的
#: `Map.of("_remote_invocation", projection)`。
REMOTE_INVOCATION_META_KEY = "_remote_invocation"
#: 终答 artifact 的终态标记键，定义在适配层根的 `a2a_wire`（入站打标、出站识标、
#: 多跳剥标三处共用一个来源）；本模块保留同名导出，判据与旧调用点不必改引。
TERMINAL_RESULT_META_KEY = _TERMINAL_RESULT_META_KEY


def remote_output_to_artifact_event(
    chunk: QueryChunk, *, task_id: str, context_id: str
) -> TaskArtifactUpdateEvent:
    """远端成员的业务输出帧 → artifact 事件，来源挂在片段元数据上。

    这一类帧在标准 A2A 入口必须出帧：上游为它专门写了映射（`ChunkMapper`：正文作片段值、
    `projection` 挂进片段元数据的 `_remote_invocation` 键）；存量把该帧入事件队列，该队列
    同时喂自定义 REST 与标准 A2A。丢掉它，客户端在整个远端委派窗口里看不到任何进展。

    **形态照上游，不照存量**：存量在标准 A2A 入口这一侧没有可供逐字节比对的形态。自定义 REST
    出口另有自己的投射（`rest/mobile_bank.py` 照存量的 `sub_task` 帧），两条出口分别对齐各自
    有基线的那一方。

    **不进终答**：它是嵌套调用的进展，不是父智能体的终局结果——上游 `ChunkMapper` 的
    `isTerminalResult` 把远端输出显式排除在外。

    **来源挂在片段上，片段值是正文本身**，照上游 `ChunkMapper` 的
    `toPart(output.get("content"), Map.of("_remote_invocation", projection))`：`toPart` 对
    字符串走 `TextPart`、对映射走 `DataPart`，两支都把 metadata 交给片段的构造器。按 Java
    runtime 写的客户端读 `part.metadata._remote_invocation`，挂在产物上就读不到；「生态融入」
    要的正是同一份客户端换个 runtime 行为不变。`a2a_pb2.Part` 的字段面含 `metadata`，
    挂在片段上不受协议限制。沿革见台账 NAR-0019。
    """
    projection = chunk.data.get("projection")
    part = _remote_output_part(chunk.content)
    part.metadata.update({
        REMOTE_INVOCATION_META_KEY: json_safe(projection if isinstance(projection, dict) else {}),
    })
    # **产物标识优先用投射轨改写过的那个**（FEAT-027）：多跳链路上
    # 上游要凭它把这一帧对回下游那次产出。轨没给才现生成一个。
    _data = chunk.data or {}
    _projected_id = str(_data.get("artifactId", "") or "")
    artifact = Artifact(
        artifact_id=_projected_id or str(uuid.uuid4()), parts=[part]
    )
    # 产物级仍标类型：它是本仓既有的产物分类位，与片段级的来源信息各司其职。
    artifact.metadata.update({"type": QueryChunk.TYPE_REMOTE_AGENT_OUTPUT})
    # **生产者标签投到产物元数据**（FEAT-027 的 `agentEvent`）：它记的是
    # 「这一帧由哪个下游产出、经了哪些跳」，上游 runtime 据它保留链路，
    # 而不是把来源改写成自己。**不投则多跳链路上来源信息在这一跳丢失**，
    # 对外表现是「帧到了，只是看不出是谁产的」。
    _label = _data.get(AGENT_EVENT_KEY)
    if isinstance(_label, dict) and _label:
        _holder = Struct()
        ParseDict({AGENT_EVENT_KEY: _label}, _holder)
        artifact.metadata.update({AGENT_EVENT_KEY: _holder[AGENT_EVENT_KEY]})
    return TaskArtifactUpdateEvent(
        task_id=task_id, context_id=context_id, artifact=artifact, append=False, last_chunk=False
    )


def _remote_output_part(content: Any) -> Part:
    """远端输出的片段：**正文直接作片段值**，片段类型照上游 `toPart` 分派。

    上游 `ChunkMapper.toPart` 的分派有三步：

    1. 字符串**先尝试解析成 JSON**（同文的 `parseStructuredJson`）
    2. 解析结果（或原值）是映射／列表／数字／布尔 → `DataPart`
    3. 其余 → `TextPart`，非字符串先序列化

    少了第 1 步，被委派方回一段 JSON 文本时，Java runtime 上客户端拿到的是结构化片段、本侧
    拿到的是一段文本；「生态融入」要的是同一份客户端换个 runtime 行为不变。正文也不包成
    `{"content": 正文}`，否则客户端要多下钻一层。沿革见台账 NAR-0020。
    """
    structured = _structured_of(content) if isinstance(content, str) else content
    if isinstance(structured, (dict, list)) or (
        isinstance(structured, (int, float, bool)) and not isinstance(content, str)
    ):
        if isinstance(structured, dict):
            return _data_part(structured)
        part = Part()
        ParseDict(json_safe({"v": structured})["v"], part.data)
        return part
    part = Part()
    # **字符串回落时用原文**，不用解析结果——`'"quoted"'` 解析后是 `quoted`，
    # 拿它当正文等于把引号吃掉、改写了对方发来的内容。
    part.text = content if isinstance(content, str) else json.dumps(
        content, ensure_ascii=False, default=str
    )
    return part


def _structured_of(text: str) -> Any:
    """字符串能否当结构化片段——**只放行对象与数组**，逐字照上游那道闸门。

    上游 `ChunkMapper.parseStructuredJson`：`value instanceof Map || value instanceof List`
    才返回值，**数字、布尔、字符串字面量一律返回空**，于是 `toPart` 让它们回落成带原文的
    文本片段，`"42"` 与 `"true"` 走文本片段。`toPart` 的 `Number`／`Boolean` 分支只对
    **本来就不是字符串**的输入成立（非字符串时 `structured` 就是输入本身）。
    沿革见台账 NAR-0021。
    """
    try:
        value = json.loads(text)
    except (ValueError, TypeError):
        return None
    return value if isinstance(value, (dict, list)) else None


_logger = logging.getLogger(__name__)


def result_to_status_event(
    chunk: QueryChunk, *, task_id: str, context_id: str
) -> Optional[TaskStatusUpdateEvent]:
    """非内容帧（interrupt/error）→ status 事件；内容帧返回 None（走 artifact）。

    **无 COMPLETED 分支**：完成语义由「流正常结束」表达（002 §2.4），
    executor 在流结束后补终态（completed_status_event）。
    """
    if chunk.type == QueryChunk.TYPE_ERROR:
        # 边界事件·错误映射：内部错误在此翻译为对外 FAILED 终态。
        # **原生 code 既留日志也上 wire**：日志这行是排障锚点，wire 上那份是给跨实现
        # 调用方的稳定错误码，两者各司其职（详设 §8.1）；上 wire 照上游 Java 的同一处取舍。
        # message 可能含业务文本，不记；只记 code 与 task 标识。沿革见台账 NAR-0022。
        _logger.error(
            "错误帧映射为 FAILED 终态：task=%s 原生 code=%s",
            task_id, chunk.code or "<无>",
        )
        status = TaskStatus(
            state=TASK_STATE_FAILED,
            message=_failure_message(
                chunk.message,
                chunk.code,
                numeric_code=chunk.numeric_code,
                retryable=chunk.retryable,
            ),
            timestamp=_status_timestamp(),
        )
    elif chunk.type == QueryChunk.TYPE_INTERRUPT:
        # 状态消息除提示文本外，**还承载中断键**（键 `_interrupt`，与对标同名）：一般等待点
        # 写续接锚点，端侧工具等待点写上游形态的交互项（见 `_interrupt_message`）。
        #
        # 为什么放在这里而不是 Task.metadata：runtime **不持有等待点存储**（003 §5），
        # 锚点只能落在 Task 自身。对标把它放在状态消息的 metadata 上，读回时先看
        # `status.message`、找不到再从 history 倒序找最后一条智能体消息——因为协议库
        # 在状态更新时会把旧状态消息追加进 history，锚点因此不会被下一次状态更新冲掉。
        #
        # 对外兼容：存量在这个位置**连状态消息都不发**，客户端不可能依赖它的 metadata；
        # 而我方发状态消息是权威要求（提示文本必须经标准表面暴露，008 §2），
        # 加这个键是在已有承载物上的增量，不引入新的对外形态。
        #
        # 中断键与正文的取法同 `wait_status_event` 对一个中断的一轮（同一份规则 `_wait_point`）：
        # 自定义 REST 入口把单个中断经这里写进 Task，A2A 执行器经那里，两者必须一致。
        # 沿革见台账 NAR-0023。
        status = TaskStatus(
            state=TASK_STATE_INPUT_REQUIRED,
            message=_wait_point((chunk,)).message(),
            timestamp=_status_timestamp(),
        )
    else:
        return None
    # 终态由 status.state 表达（a2a-sdk TaskManager 据 state 判终态）；无 final 字段。
    return TaskStatusUpdateEvent(task_id=task_id, context_id=context_id, status=status)


#: 等待点说明文字为空时的正文，照上游 `A2AAgentExecutor.statusMessage`（`isBlank` 即取它）。
INPUT_REQUIRED_TEXT = "Input required"


def wait_status_event(
    chunks: Sequence[QueryChunk], *, task_id: str, context_id: str
) -> TaskStatusUpdateEvent:
    """同一轮里产生的**全部**中断 → **一个**等待状态事件。

    照上游 `JiuwenCoreAgentHandler.streamQuery`：把一轮的中断不分类别收齐、经
    `normalizeInterrupts` 只发一次。

    ## 为什么不分类别

    逐帧各发一个等待事件时，协议库在第一个上就锁定非流式调用的返回值
    （a2a-sdk 1.0 `ActiveTask` 的「If we hit a breakpoint or terminal state, lock in the result」），
    而 Task 上留下的是最后一个——客户端只见到第一个
    提示、续接却落在最后一个等待上。这与中断来自哪一类轨无关：部署方审批轨在一轮里拦下
    两个服务端工具、远端委派有两个成员同时等输入，都是同一个形态。

    ## 三种形态

    规则只写在 `_wait_point` 一处，`result_to_status_event`（一个中断）取的是同一份：

    - **只有一个** → 端侧工具中断写该调用的交互项、正文取说明文字；带框架交互项的一般中断写
      整份交互项、正文取其 `message`；远端批次成员等输入写编排层的信封；其余只写锚点。
      正文空白时取 `Input required`
    - **全部是端侧工具中断** → 批量信封由待决调用写出，正文 `interaction batch`
    - **其余**（多个一般中断，或端侧工具中断与一般中断混在一轮）→ 中断键是上游批量信封
      `{type, message: "interaction batch", items}`，`items` 为各帧的交互项、顺序即产生顺序；
      状态消息只有一个文本片段 `interaction batch`（上游 `statusMessage` 取中断值的 `message`），
      各中断的提示在 `items[].message` 里——与多个待决的端侧工具等待点同一约定。
      类别混杂时照上游照样发出，续接时解析待决集合才拒绝（`parse_pending_items`）。
      锚点不另写：批量等待点的续接照上游以不定向文本原样交给框架，不绑到任何一个交互上。
      框架怎么分给各个待决交互因智能体形态而异：推理型智能体的中断轨把这段文本交给
      每一个待决的工具调用（agent-core `BaseInterruptRail._get_user_input` 对非映射输入原样
      返回）；工作流里一次只有一个交互节点取到它，其余节点在下一轮再问一次，客户端要再续接
      一次

    端侧工具的工具名与参数不靠正文带出：它们在中断键的交互项上，总线等待输入投影带整个 Task
    （`bus_wire.streaming_event`，上游 `TaskStoreProjectionPostProcessor.project`），随之带出。

    沿革见台账 NAR-0025；端侧工具等待点的沿革见 NAR-0024。
    """
    # 角色由 `_interrupt_message` 置为智能体：续接时找回中断键先校验角色，角色不对即视为没有中断键——
    # 混合类别的等待点会因此被当成可续接。
    status = TaskStatus(
        state=TASK_STATE_INPUT_REQUIRED, message=_wait_point(chunks).message(), timestamp=_status_timestamp()
    )
    return TaskStatusUpdateEvent(task_id=task_id, context_id=context_id, status=status)


def wait_chunk_of(chunks: Sequence[QueryChunk]) -> QueryChunk:
    """一轮收齐的中断 → 对外投影用的**一个**中断帧（自定义 REST 入口的同步信封与流式帧）。

    正文与交互载荷取自写进 Task 的同一个等待点（`_wait_point`），**不另写一遍合成规则**：

    - 交互载荷（`interaction`，同步信封交宿主的 `SyncOutcome.interrupt`）是 Task 状态消息
      中断键的值，逐项相同（单个一般中断的交互项含续接锚点 `recovery_point_id`）：经同一份
      wire 规范化（元组成列表、日期时间成 ISO 文本），可直接做 JSON 序列化；不经协议库结构值
      读回，整数保持整数（结构值里只有双精度，读回会把 `index: 0` 变成 `0.0`）。Task 上没有
      中断键时为空
    - 框架适配件写好交互项的单个一般中断（审批轨挂起的服务端工具、框架问用户节点等），正文取
      等待点的正文：交互项的说明文字，空白时 `Input required`，与 Task 状态正文一致。其余单个
      中断正文仍取帧上的：端侧工具中断的投影 JSON 保留兼容读法，默认通道还通过 _interrupt
      给出完整工具交互值；只有锚点的中断与远端批次成员等输入，正文为空时默认信封不加
      `message` 键（`sync_envelope.legacy_sync_envelope`），换成 `Input required` 会改这一形态
    - 只有一个时帧上其余载荷原样保留、锚点取帧上的；多于一个时锚点按续接时同一条规则取
      （`recovery_point_of`，一般中断的批量等待点为空）

    上游依据：自定义 REST 桥把请求交给标准执行器（`CustomRestA2ABridge.executeBlocking`／
    `executeStream`），对外投影的是执行器发出的那一个等待事件或最终 Task（宿主适配器的
    `fromA2ATask`／`fromA2AStreamEvent`），而执行器每轮只发一个
    （`JiuwenCoreAgentHandler.streamQuery` 与 `normalizeInterrupts`），正文取中断值的
    `message`（`A2AAgentExecutor.statusMessage`）。沿革见台账 NAR-0026。
    """
    point = _wait_point(chunks)
    # **出口前做与写进 Task 同一份 wire 规范化**（`json_safe`，同 `_interrupt_message`）：框架载荷里的元组
    # （工作流交互的 `(node_id, value)`）、日期时间等非 JSON 原生值原样交出去，同步信封在序列化时抛错、
    # 整条请求 500。它对整数是恒等变换，整数照样保持整数。
    interrupt = json_safe(point.interrupt()) or None
    if len(chunks) == 1:
        chunk = chunks[0]
        data = dict(chunk.data)
        if chunk.interaction is not None and chunk.pending_call is None and chunk.public_interrupt is None:
            data["content"] = point.text
        if interrupt is None:
            data.pop("interaction", None)
        else:
            data["interaction"] = interrupt
        return QueryChunk(type=chunk.type, data=data)
    anchor = recovery_point_of(interrupt) if interrupt is not None else ""
    return QueryChunk.of_interrupt(content=point.text, interaction_id=anchor, interaction=interrupt)


def _interaction_of(chunk: QueryChunk) -> dict[str, Any]:
    """一个中断帧在批量信封里的交互项。

    端侧工具中断取待决调用写出的那一项；一般中断取框架适配件写好的那一项。两者都没有
    （产出方不认识框架交互载荷：宿主事件翻译件、远端调用客户端、编排层暴露的远端待输入成员）
    时，只写能从帧上如实取到的：类别常量、提示文本（有才写）、续接锚点（有才写，键同单个
    一般等待点的中断键）——不编造框架流输出序号与原始载荷。
    """
    pending = chunk.pending_call
    if pending is not None:
        return pending.to_item()
    written = chunk.interaction
    if written is not None:
        return written
    item: dict[str, Any] = {INTERACTION_TYPE_FIELD: INTERACTION_TYPE}
    if chunk.content:
        item[INTERACTION_MESSAGE_FIELD] = chunk.content
    if chunk.interaction_id:
        item[RECOVERY_POINT_FIELD] = chunk.interaction_id
    return item


def completed_status_event(
    *,
    task_id: str,
    context_id: str,
    answer: str = "",
    response_metadata: Optional[Mapping[str, Any]] = None,
) -> TaskStatusUpdateEvent:
    """流正常结束 → COMPLETED 终态；**终答文本随终态上线**。

    终答若只作 artifact 而不随终态，A2A client（含远端工具消费方）只收到
    state=COMPLETED 而丢失最终答案——这是部署级 E2E 抓出过的线级缺陷。
    空答不塞 message（保持纯状态帧）。

    `response_metadata`（Feat-Func-001b §4.3）：非空时把保留键写进本事件的 `metadata`，
    协议库把它合并进最终 `Task.metadata`（`CL-0b2b1c065791`：Task metadata 物化到存储并
    经 `GetTask` 返回）。缺省为空 → 事件与今天逐字节相同（不写 `metadata` 字段）。
    """
    status = TaskStatus(
        state=TASK_STATE_COMPLETED,
        timestamp=_status_timestamp(),
        **({"message": _text_message(answer)} if answer else {}),
    )
    if response_metadata:
        struct = Struct()
        # 元数据专用入口：嵌套的非 dict 映射也按映射导出（通用载荷只认 dict，见 wire_values）。
        struct.update(
            response_metadata_json_safe({_RESPONSE_METADATA_META_KEY: response_metadata})
        )
        return TaskStatusUpdateEvent(
            task_id=task_id, context_id=context_id, status=status, metadata=struct
        )
    return TaskStatusUpdateEvent(task_id=task_id, context_id=context_id, status=status)


def submitted_task(*, task_id: str, context_id: str) -> Task:
    """构造首个 `Task` 供 executor 入队（FEAT-001 §4.1）。

    **SDK 要求 executor 先 enqueue Task，才能发任何 TaskStatusUpdateEvent**——
    否则 `active_task.py` 抛 `InvalidAgentResponseError`
    「Agent should enqueue Task before TaskStatusUpdateEvent event」，对外表面为 `-32006`。
    首帧即为中断时 executor 最先发的就是状态事件；SDK 在 artifact 上不做此校验，
    所以只有中断类首帧会撞上这一条。

    状态取 `TASK_STATE_SUBMITTED`：Task 已受理、尚未推进，与 L1 状态机的入口态一致。
    沿革见台账 NAR-0027。
    """
    return Task(
        id=task_id,
        context_id=context_id,
        status=TaskStatus(state=TASK_STATE_SUBMITTED, timestamp=_status_timestamp()),
    )


def working_status_event(*, task_id: str, context_id: str) -> TaskStatusUpdateEvent:
    """Task 开始推进：`WORKING`。

    权威把它写成状态机的必经态：

    - L1 `logical.md` 的 §4.1 状态机 `SUBMITTED ──▶ WORKING ──▶ COMPLETED`；同节
      「WORKING | Task 正在被 runtime 推进执行」
    - `CL-8b5e5539bc9c`「正常执行**至少应经过 submitted/working**，并以
      completed/failed/canceled 或 interrupted 类状态收束」
    - `CL-435fc9704bee` MUST：「同一 Task 必须支持顺序发生多轮
      `WORKING -> INPUT_REQUIRED -> WORKING`」

    缺了它，多轮场景下的状态序列是 `SUBMITTED → INPUT_REQUIRED`，而我方自己的转移守卫
    （`state_machine.check_transition`）判这条转移**非法**。

    照上游 `A2AAgentExecutor.execute`：`startWork()` 在 `if (task == null) { emitter.submit(); }`
    之外，新轮与续接轮都发 WORKING，这正是那条多轮 MUST 的落地形态。沿革见台账 NAR-0028。
    """
    return TaskStatusUpdateEvent(
        task_id=task_id,
        context_id=context_id,
        status=TaskStatus(state=TASK_STATE_WORKING, timestamp=_status_timestamp()),
    )


def canceled_status_event(*, task_id: str, context_id: str) -> TaskStatusUpdateEvent:
    return TaskStatusUpdateEvent(
        task_id=task_id,
        context_id=context_id,
        status=TaskStatus(state=TASK_STATE_CANCELED, timestamp=_status_timestamp()),
    )


def failed_status_event(*, task_id: str, context_id: str) -> TaskStatusUpdateEvent:
    """执行失败的终态：`FAILED`，**不带诊断文案**。

    协议入口这一侧的失败终态由 `result_to_status_event` 从错误块产出、带处理器给的文案；
    本函数是给**没有错误块可依据**的调用方用的——自定义 REST 入口的执行链路
    以异常驱动失败，捕获点手上只有异常，而异常原文不得进对外表面
    （同文件 `output_to_artifact_event` 一族的既定口径：原文只进日志）。

    不带文案也与存量一致：存量在 `run()` 捕获异常后入队的失败状态事件
    （`.legacy-oracle/applications/a2a_service/api/dispatch.py` 的 `run`）
    同样不带 message。
    """
    return TaskStatusUpdateEvent(
        task_id=task_id,
        context_id=context_id,
        status=TaskStatus(state=TASK_STATE_FAILED, timestamp=_status_timestamp()),
    )
