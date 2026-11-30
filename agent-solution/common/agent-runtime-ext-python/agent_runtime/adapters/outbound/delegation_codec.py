# coding: utf-8

"""委派中断载荷的编解码——**出站适配层的公共件，不属于任何一个适配器包**。

## 为什么在这里，不在某个适配器包里

这四件东西被两个出站适配器共用：`remote` 包里的委派中断轨**构造**委派载荷，
`agentcore` 包里的流翻译件**识别**它。放在任一适配器包里（例如 `remote/delegation_rail.py`），
`agentcore/stream_adapter.py` 就要反过来导入 `remote` 包——**一个适配器依赖另一个适配器**，
两侧耦合在一个谁也不拥有的约定上。

同层横向依赖门禁 `tools/layer_lateral_guard.py` 自己的判词逐字是：
「共享的东西不属于任何一侧时，**它就该下沉**」。

放在 `outbound/` 顶层而不是 `domain/`：这套标记键与字段名是**我方与 agent-core
之间关于中断值形态的约定**，是适配细节，上浮进领域层会让领域知道框架的中断值格式。
同目录的 `interruptible.py` 是同一档的公共件，两者位置一致。

## 委派中断必须与纯用户交互中断可区分

否则会把委派投影给用户看（撞 FEAT-008 的边界）。故用**显式标记键**包裹，
不靠载荷形状猜测——形状会撞，标记不会。沿革见台账 NAR-0283。
"""
from __future__ import annotations

import base64
from typing import Any, Optional

from agent_runtime.domain.message_part import (
    KIND_DATA,
    KIND_RAW,
    KIND_TEXT,
    KIND_URL,
    MessagePart,
)
from agent_runtime.domain.remote.delegation import RemoteDelegation

#: 委派中断的显式标记键——靠标记而非载荷形状识别，避免与用户交互中断混淆。
DELEGATION_MARKER = "__remote_delegation__"

#: 载荷里承载本次委派要带给远端的片段（Feat-Func-036b §4.8）。
PARTS_FIELD = "parts"

#: 程序化调用方传附件用的关键字。**不进面向大模型的那层工具 schema**——
#: 大模型携带不了文件字节，给它这个参数只会以「附件已带上」的形态静默失败（§13）。
ATTACHMENTS_ARGUMENT = "attachments"


def part_to_payload(part: MessagePart) -> dict:
    """中立片段 → 载荷里的普通字典。

    **两处用它**：委派中断载荷（本模块），与批次快照成员条目的 `parts`（批次执行件把首轮委派的片段
    写进快照，续轮投递据它带回；上游 `RemoteInvocationBatchMapper.snapshot` 同样存成员的 `parts`）。

    **`raw` 在载荷里是 base64 字符串，不是字节**：这份载荷要经检查点持久化，
    也可能被以 JSON 落盘，字节在那里表达不出来。字段名沿用权威出站映射表的
    `bytesBase64` 与 `mediaType`，不另起一套——两套名字之间的映射表是一处
    只会静默出错的地方。

    **只写有值的键**：读回侧对缺键与空值一视同仁，而少写一个键能让载荷在
    纯文本委派时与本批之前逐字节相同。

    **`raw` 片段带 `byteSize`**（待修清单 S7），值为解码后的字节数，零字节也写 0：
    照上游 `A2AProtocolAdapter.extractParts` 的归一化片段（`bytesBase64` 之后紧跟
    `byteSize`，取 `decodedByteSize`），上游 `RemoteInvocationBatchMapper.normalizedParts`
    把它原样存进委派与快照成员的 `parts`。它只在载荷里，不上 wire：协议库片段没有这个字段，
    上游 `A2ARemoteAgentClient.toSdkPartOrEmpty` 也不读它；读回侧（`part_from_payload`）同样不读。
    """
    out: dict[str, Any] = {"kind": part.kind}
    if part.kind == KIND_RAW:
        out["bytesBase64"] = base64.b64encode(part.raw).decode("ascii")
        out["byteSize"] = len(part.raw)
    elif part.kind == KIND_URL:
        out["url"] = part.url
    elif part.kind == KIND_DATA:
        out["data"] = part.data
    else:
        out["text"] = part.text
    if part.filename:
        out["filename"] = part.filename
    if part.media_type:
        out["mediaType"] = part.media_type
    if part.metadata:
        # 片段自带的元数据随片段走，照上游 `A2AProtocolAdapter.copyMetadata`：
        # 非空才写、键名 `metadata`、排在最后；`A2ARemoteAgentClient.toSdkPartOrEmpty` 据它给
        # 出站片段带上元数据。不写则续轮从快照读回的片段没有元数据可带。沿革见台账 NAR-0284。
        out["metadata"] = dict(part.metadata)
    return out


def part_from_payload(raw: Any) -> Optional[MessagePart]:
    """载荷里的普通字典 → 中立片段；形状不符返回 ``None``。

    **坏载荷整条丢掉、不抛**：载荷可能来自上一版本写的检查点，或被别的写入方
    动过。为一条读不懂的片段让整次续接失败，代价远大于少带一个附件。
    """
    if not isinstance(raw, dict):
        return None
    kind = str(raw.get("kind") or KIND_TEXT)
    filename = str(raw.get("filename") or "")
    media_type = str(raw.get("mediaType") or "")
    # 元数据不是对象时按没有处理（上游 `toSdkPartOrEmpty` 同此：`metadata` 不是映射即取空）。
    raw_metadata = raw.get("metadata")
    metadata: dict[str, Any] = dict(raw_metadata) if isinstance(raw_metadata, dict) else {}
    if kind == KIND_RAW:
        try:
            decoded = base64.b64decode(str(raw.get("bytesBase64") or ""), validate=True)
        except Exception:  # noqa: BLE001  见函数文档：坏载荷整条丢掉
            return None
        return MessagePart(
            kind=KIND_RAW, raw=decoded, filename=filename, media_type=media_type, metadata=metadata
        )
    if kind == KIND_URL:
        return MessagePart(
            kind=KIND_URL,
            url=str(raw.get("url") or ""),
            filename=filename,
            media_type=media_type,
            metadata=metadata,
        )
    if kind == KIND_DATA:
        return MessagePart(
            kind=KIND_DATA,
            data=raw.get("data"),
            filename=filename,
            media_type=media_type,
            metadata=metadata,
        )
    return MessagePart(
        kind=KIND_TEXT,
        text=str(raw.get("text") or ""),
        filename=filename,
        media_type=media_type,
        metadata=metadata,
    )


def _parts_from_arguments(arguments: dict) -> tuple[dict, tuple[MessagePart, ...]]:
    """把附件从委派参数里**摘出来**，返回（剩余参数，片段元组）。

    **必须摘，不能只是复制一份。** 成员调用把委派参数整份当元数据发给远端；
    附件留在参数里，文件字节就会从元数据这条路上 wire——那既不是权威规定的
    承载面，也让「raw 不四处流动」的安全基线失效（§4.8）。

    取值容忍两种形态：中立片段对象，或已经是载荷字典。前者是程序化调用方
    直接传的，后者是从落盘载荷里读回来的。
    """
    if ATTACHMENTS_ARGUMENT not in arguments:
        return arguments, ()
    rest = {k: v for k, v in arguments.items() if k != ATTACHMENTS_ARGUMENT}
    raw = arguments.get(ATTACHMENTS_ARGUMENT)
    if not isinstance(raw, (list, tuple)):
        return rest, ()
    parts: list[MessagePart] = []
    for item in raw:
        if isinstance(item, MessagePart):
            parts.append(item)
            continue
        parsed = part_from_payload(item)
        if parsed is not None:
            parts.append(parsed)
    return rest, tuple(parts)


def build_delegation_payload(
    *,
    agent_id: str,
    tool_name: str,
    arguments: dict,
    node_id: str,
    tool_call_id: str = "",
) -> dict:
    """构造委派中断载荷。`tool_call_id` 原样写入，**为空也不代为生成**。

    它是全程关联身份，只能取框架登记中断用的工具调用标识：框架续接时按那个标识交回
    回灌值，另造一个就对不上号。空白标识由编排层整批拒绝（照上游
    `RemoteInvocationBatchMapper.parse` 的 `CORE_INTERRUPT_CORRELATION_MISSING`）。

    **附件从参数里摘到独立的 `parts` 键**（§4.8）：留在参数里会随元数据上 wire。
    不带附件时不写这个键，载荷与本批之前逐字节相同。
    """
    rest, parts = _parts_from_arguments(dict(arguments or {}))
    inner: dict[str, Any] = {
        "toolCallId": tool_call_id,
        "agentId": agent_id,
        "toolName": tool_name or agent_id,
        "arguments": rest,
        "nodeId": node_id,  # agent-core 回灌定位键，随委派一起过河
    }
    if parts:
        inner[PARTS_FIELD] = [part_to_payload(p) for p in parts]
    return {DELEGATION_MARKER: inner}


def is_delegation_interrupt(value: Any) -> bool:
    """该中断值是否为远端委派（区别于纯用户交互中断）。"""
    return isinstance(value, dict) and isinstance(value.get(DELEGATION_MARKER), dict)


def parse_delegation(value: Any) -> Optional[RemoteDelegation]:
    """委派载荷 → 领域对象；非委派返回 ``None``（调用方据此走用户交互中断路径）。"""
    if not is_delegation_interrupt(value):
        return None
    inner = value[DELEGATION_MARKER]
    raw_parts = inner.get(PARTS_FIELD)
    parsed = [
        p
        for p in (part_from_payload(item) for item in (raw_parts or []))
        if p is not None
    ] if isinstance(raw_parts, (list, tuple)) else []
    return RemoteDelegation(
        tool_call_id=inner.get("toolCallId", ""),
        agent_id=inner.get("agentId", ""),
        tool_name=inner.get("toolName", ""),
        arguments=dict(inner.get("arguments") or {}),
        node_id=inner.get("nodeId", ""),
        parts=tuple(parsed),
    )
