# coding: utf-8

"""自定义 REST 入向的通道中立请求模型（对齐存量 channels/base.ParsedRequest 语义）。

parse_request 的产物：解析北向 HTTP 后、构造 ServeRequest 前的中间结构。
仅 inbound/rest 内部使用（RestChannel.parse_request → 此 → build_context）。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

from agent_runtime.domain.message_part import MessagePart


@dataclass(frozen=True)
class ParsedRestRequest:
    conversation_id: str
    agent_id: str
    query: str
    body: dict[str, Any] = field(default_factory=dict)
    headers: dict[str, Any] = field(default_factory=dict)
    params: dict[str, Any] = field(default_factory=dict)
    stream: bool = True
    trace_id: str = ""
    #: 本轮携带的完整片段集合（FEAT-036 R-RT-4，详设 §4.9）。
    #:
    #: multipart 请求经通道适配后落在这里：文件字段转 raw 片段、普通表单字段转
    #: data 或 text 片段，文件在前、字段在后。**JSON 请求恒为空元组**——
    #: 那条路上的内容在 `query` 与 `body` 里，与本批之前一字不变。
    #:
    #: **空元组不等于「没有输入」**：纯文本调用与只带控制字段的 multipart 调用
    #: 都是空元组，其内容分别在 `query` 里。构造执行上下文时按此退化为纯文本形态，
    #: 不写出一个空的片段键（理由见 `ServeRequest.of_parts`）。
    parts: tuple[MessagePart, ...] = ()
    #: 租户标识。权威 `CL-1468a0b8a111`（MUST）要求「把用户映射产生的 tenant 传入标准
    #: Agent 执行请求，并用于 conversation/Task 隔离」。
    #:
    #: **取值来自路径里的项目标识**：存量的自定义 REST 面没有租户这个概念
    #: （全仓查证：存量代码里租户只出现在一处测试的查询参数中），
    #: 故不能凭空发明一个请求头——那是新造对外契约。路径里的项目标识是这条入口上
    #: 唯一由调用方提供、且天然承担隔离语义的东西。
    #:
    #: **补它不破坏兼容**：存量不读该字段，本版把它填进执行请求属新增内部语义，
    #: 对外报文一字未改。
    tenant_id: str = ""
