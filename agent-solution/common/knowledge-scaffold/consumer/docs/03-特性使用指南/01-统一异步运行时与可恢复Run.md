# 特性 01：统一异步运行时与可恢复 Run

## 特性概述

Consumer 将一次智能体请求抽象为持久化 `Run`，并用 `Session` 组织多轮会话、用 `Turn` 表示每次输入及其执行结果。统一异步运行时负责准入、执行、公共事件、取消、终态收敛、人工交互和重启恢复，是聊天、HTTP API、A2A、ACP 等入口共同使用的执行底座。

## 解决的问题

- 长任务不能依赖单次 HTTP 连接存活。
- 同一会话并发请求容易产生历史覆盖和结果乱序。
- 客户端重试可能重复执行有副作用的任务。
- 模型、工具或服务异常时需要形成稳定、可查询的最终状态。
- 需要用户补充信息时，任务必须可暂停并在后续请求中继续。

## 核心能力

- 支持异步 `arun`/`astream` 主路径，并为同步调用提供兼容适配。
- `AsyncRunManager` 管理 Run 创建、执行、取消、终态和交互回答。
- 通过 `Idempotency-Key` 对同一请求执行精确重试；同一键对应不同请求时返回冲突。
- 对 Session 实施单飞约束，避免同一会话同时推进多个 Turn。
- 公共事件在持久化后发布，携带单调递增序号，支持 SSE 断线后重新读取。
- 支持 `completed`、`failed`、`cancelled`、`awaiting_input` 等稳定终态。
- `request_user_interaction` 生成待回答 checkpoint；回答会消费旧 checkpoint，并创建新的 Run/Turn，而不是篡改原 Run。
- 重启时根据持久化记录识别排队、执行中和终态 Run，按规则恢复或收敛。

## 工作机制

```text
客户端提交请求
  → 校验身份、Workspace、Session 和幂等键
  → 持久化 queued Run/Turn
  → Supervisor 调度 Agent Runtime
  → 持久化并发布 agent-stream.v2 事件
  → 完成、失败、取消或 awaiting_input
  → 客户端按 run_id 查询结果或重放事件
```

人工交互恢复时：

```text
原 Run → interaction.requested → awaiting_input
用户回答 + 新 Idempotency-Key → 消费 checkpoint → 新 Run/Turn → 继续执行
```

## 使用入口

- 异步运行：`POST /agentic/runs`
- 查询 Run：`GET /agentic/runs/{run_id}`
- 订阅/补读事件：`GET /agentic/runs/{run_id}/events`
- 取消：`POST /agentic/runs/{run_id}/cancel`
- 同步兼容入口：`POST /agentic/runs/sync`

## 前置条件

- 已通过认证，并具有目标 Workspace 的访问权限。
- 请求携带有效的 `session_id`、`X-Workspace-Id` 和 `Idempotency-Key`。
- 后端运行数据目录可写；生产部署需持久化 `.onto-runtime/data`。
- 需要恢复用户交互时，回答必须携带未消费的 `interaction_id`。

## 边界与注意事项

- `awaiting_input` 是原 Run 的终态；恢复会创建新 Run，不会“复活”原 Run。
- 普通消息不能绕过同一 Session 中尚未消费的交互 checkpoint。
- 相同幂等键只能用于语义相同的请求。
- SSE 是事件传输方式，不是事实存储；断线后应按 Run 事件接口重新获取。

## 主要代码依据

- `consumer/backend/agent/runtime/manager.py`：`AsyncRunManager`
- `consumer/backend/agent/runtime/contracts.py`：Run、事件和终态契约
- `consumer/backend/agent/runtime/supervisor.py`：任务监督与取消
- `consumer/backend/persistence/execution_store.py`：Run/Turn、幂等和交互 checkpoint
- `consumer/backend/api/routes/workflows.py`：Canonical Run API
- `consumer/backend/agent/tools/request_user_interaction.py`：人工交互工具

