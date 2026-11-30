# coding: utf-8

"""北向 REST 请求 → A2A 协议消息的投射。

## 为什么落在协议适配层

它产的是协议类型。**领域层与应用层不认识协议类型**——那是既定的分层边界：
`ServeRequest` 才是它们的入参。本投射只在需要把请求转成协议消息时使用。

## 报文形态逐字对齐存量

两个部分、顺序固定：**先文本后数据**。文本部分是查询本身，
数据部分把请求体、查询参数、请求头装进一个结构值。
顺序颠倒时按位置取值的下游会拿错——存量的消费方正是按位置取。
"""
from __future__ import annotations

import uuid
from typing import Any


def build_send_message_request(parsed: Any) -> Any:
    """由解析结果构造发送消息请求。

    **消息标识每次新生成**：同一会话的多轮请求各自独立，
    复用标识会让下游把两轮当成同一条消息的重投。

    **任务标识留空**：首轮没有任务，续轮的任务关联由会话标识承担。
    """
    from a2a.types.a2a_pb2 import Message, SendMessageRequest  # noqa: PLC0415
    from google.protobuf.struct_pb2 import Struct, Value  # noqa: PLC0415

    body_struct = Struct()
    body_struct.update(
        {
            "body": getattr(parsed, "body", {}) or {},
            "params": getattr(parsed, "params", {}) or {},
            "headers": getattr(parsed, "headers", {}) or {},
        }
    )
    body_value = Value()
    body_value.struct_value.CopyFrom(body_struct)

    msg = Message()
    msg.message_id = str(uuid.uuid4())
    msg.context_id = getattr(parsed, "conversation_id", "") or ""
    msg.task_id = ""
    #: 角色取值 1 表示用户侧。**用字面量而非枚举名**：存量在此处写的就是它，
    #: 换成枚举名要引入协议枚举的导入，而取值必须与存量一致。
    msg.role = 1  # type: ignore[assignment]
    text_part = msg.parts.add()
    text_part.text = getattr(parsed, "query", "") or ""
    data_part = msg.parts.add()
    data_part.data.CopyFrom(body_value)
    return SendMessageRequest(message=msg)
