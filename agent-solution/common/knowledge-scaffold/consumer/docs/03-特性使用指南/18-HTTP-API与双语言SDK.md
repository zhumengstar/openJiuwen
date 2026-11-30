# 特性 18：HTTP API 与 Python/TypeScript SDK

## 特性概述

Consumer 通过 HTTP API 暴露认证代理、Run、Session、知识包、工作空间、数据源、配置、证据、MCP 和 Solver 能力，并提供 Python 与 TypeScript SDK 封装常用调用、类型、错误和 SSE 流处理。

## API 能力域

- Canonical Run：创建、同步调用、查询、事件和取消。
- Session：创建、列表、消息、标题和删除。
- 知识包：导入、下载、版本、状态、文件、树和图。
- Workspace：成员、默认空间和运行配置。
- 运行观测：状态、全局配置、总览、运行列表与运行详情。
- 数据源：Provider schema、读取、保存、删除和连接测试。
- 证据、记忆、Operation Evolution 和 Skills。
- A2A、ACP、MCP 管理和 Solver 协调。
- 系统配置、readiness、导入和测试。

## SDK 能力

Python SDK 和 TypeScript SDK 均提供：

- 客户端初始化、Bearer Token 和 Workspace Header；
- Run 创建、同步请求、状态查询、事件流和取消；
- HITL interaction response；
- Session、知识包、Workspace 等协议封装；
- A2A Agent Card/Task 接口；
- 统一错误对象、超时和 SSE 解析。

SDK 目录使用统一 `build.sh` 和 `package.sh`，可以整体或单独构建、打包。

## 使用方式

调用方通常先登录获得 Token，再创建 Session，随后用新的 `Idempotency-Key` 创建 Run 并订阅事件。若终态为 `awaiting_input`，使用同一 Session、新幂等键和返回的 `interaction_id` 发起下一 Run。

## 前置条件

- Consumer API 可访问，调用者获得有效 Token。
- 请求指定目标 Workspace，并具有相应权限。
- SSE 客户端支持断线和事件 ID 续读。
- SDK 版本与服务端协议兼容。

## 边界与注意事项

- SDK 是协议封装，不内置模型、知识包或数据源。
- SDK 不应绕过服务端权限、幂等和交互 checkpoint 规则。
- 流式事件可能包含增量事件和终态事件，调用方应以最终 `turn.finished`/Run 状态收敛。
- 长任务不要只依赖单次网络连接；应保留 `run_id` 以便查询和恢复事件。

## 主要代码依据

- `consumer/docs/api.md`
- `consumer/backend/api/routes/`
- `consumer/sdk/python-sdk/src/onto_agent_sdk/`
- `consumer/sdk/typescript-sdk/src/`
- `consumer/sdk/build.sh`
- `consumer/sdk/package.sh`
- `consumer/sdk/PUBLISHING.md`

