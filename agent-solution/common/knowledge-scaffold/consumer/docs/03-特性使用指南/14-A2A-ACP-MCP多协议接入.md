# 特性 14：A2A、ACP 与 MCP 多协议接入

## 特性概述

平台提供原生 Agent API、A2A、ACP 和 MCP 多种接入方式。各协议只负责认证、请求/事件映射和传输，不维护第二套 Agent 引擎；最终都复用统一 Run Manager、Session、工具链和 Workspace 权限。

## A2A

- 提供 Agent Card、消息发送、任务列表、任务查询和取消。
- 支持 A2A 1.0 HTTP+JSON 的核心互操作子集，同时保留旧任务接口兼容路径。
- 将内部 Run/Turn 状态映射为 Task 状态和 `task.update` 事件。
- 使用 message ID/幂等契约防止重复任务。

## ACP

- 提供 Agent 发现、Run 创建、流式事件、历史和取消。
- 将 ACP 输入和交互回答映射到 Canonical Run。
- 支持 `awaiting_input` 及后续 interaction response。

## MCP

- 独立 FastMCP 进程，支持 Streamable HTTP 与 SSE transport。
- 每个 Workspace 持久化随机 Endpoint ID。
- Chat 入口重新校验 Token、ACL 和 Endpoint 绑定后进入统一 Agent 工作流。
- Search 入口提供受控原子图查询，不启动完整对话推理。
- Transport Session 与首次使用的 Workspace Endpoint 绑定。
- 支持会话空闲过期、活动数上限、Token 吊销和独立密钥。

## 前置条件

- A2A/ACP 调用者具有有效认证和 Workspace 权限。
- MCP 已启动独立服务并配置 `MCP_TOKEN_SECRET`。
- MCP 客户端使用目标 Workspace 的 Endpoint 和有效 Token 初始化。
- Chat/Agent 请求仍需可用模型；Search 还需要对应图数据源。

## 边界与注意事项

- 协议适配不会绕过 Workspace ACL、知识包版本或数据源 scope。
- MCP Session 不能跨 Workspace Endpoint 复用。
- MCP 服务重启后内存 Transport Session 失效，客户端应重新初始化。
- MCP Search 是原子数据工具，不等同于 Chat 的多步推理。
- 各协议的外层状态名称可能不同，但事实来源仍是 Canonical Run。

## 主要代码依据

- `consumer/backend/api/routes/a2a.py`
- `consumer/backend/api/protocols/a2a/`
- `consumer/backend/api/protocols/acp/`
- `consumer/backend/api/routes/mcp.py`
- `consumer/backend/api/protocols/mcp/`
- `consumer/backend/integration/mcp/`
- `consumer/backend/api/protocols/mcp/server.py`
- `consumer/docs/api.md`
