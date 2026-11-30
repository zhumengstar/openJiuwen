# coding: utf-8

"""标准 A2A JSON-RPC 接入（access-layer，FEAT-001）。

a2a-sdk（RequestContext/EventQueue/AgentExecutor/protobuf 事件/routes）绑定只出现在本包
与 bootstrap（洋葱纪律）。executor 桥接：RequestContext ↔ ServeRequest（去协议化）、
QueryChunk → A2A Task/Artifact/Status 事件。
"""
