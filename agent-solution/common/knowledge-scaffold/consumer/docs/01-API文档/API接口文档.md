# knowledge-scaffold API 接口文档

## 目录

- [0. 概览](#0-概览)
- [1. 全局调用约定](#1-全局调用约定)
- 第一部分：Consumer Agentic API
  - [2. 健康检查与认证](#2-健康检查与认证)
  - [3. Runs](#3-runs)
  - [4. Sessions](#4-sessions)
  - [5. Memory、Skill 与 Skill Evolution](#5-memoryskill-与-skill-evolution)
  - [6. 知识包与业务数据源](#6-知识包与业务数据源)
  - [7. Evidence](#7-evidence)
  - [8. Workspaces](#8-workspaces)
  - [9. Operation Evolution](#9-operation-evolution)
- 第二部分：平台与集成 API
  - [10. 系统与可观测配置](#10-系统与可观测配置)
  - [11. MCP](#11-mcp)
  - [12. Solver](#12-solver)
- 第三部分：协议 API
  - [13. A2A](#13-a2a)
  - [14. ACP](#14-acp)
  - [15. SSE 事件协议](#15-sse-事件协议)
- [16. 内部、兼容与退役接口](#16-内部兼容与退役接口)
- [17. 错误码与接入建议](#17-错误码与接入建议)

---

## 0. 概览

`knowledge-scaffold` 的对外能力由 Consumer Backend 统一承载。默认示例地址为：

```text
http://localhost:5055
```

```mermaid
flowchart LR
    C["Web / API Client"] --> B["Consumer Backend :5055"]
    B --> R["Agentic Runs / Sessions"]
    B --> K["知识包 / Skill / Memory"]
    B --> P["A2A / ACP / MCP"]
    B --> S["Solver Coordination"]
    R --> E["agent-stream.v2 SSE"]
    K --> W["Workspace 隔离存储"]
    S --> W
```

主要接口族如下：

| 接口族 | 前缀 | 作用 |
| --- | --- | --- |
| Agentic | `/agentic` | Run、Session、知识包、Skill、Memory、Workspace 等核心能力 |
| 平台管理 | `/api` | 系统配置、Solver、运行观测 |
| A2A | `/.well-known`、`/a2a` | A2A Agent Card、任务创建与查询 |
| ACP | `/acp` | ACP Agent 与 Run 协议适配 |
| MCP | `/agentic/mcp`、独立 MCP 路径 | MCP 运行状态、Token 和工具 Transport |

服务启动时主动关闭了 FastAPI 的 Swagger、ReDoc 和 OpenAPI 地址，即 `docs_url=None`、`redoc_url=None`、`openapi_url=None`。不要依赖 `/docs` 或 `/openapi.json` 获取契约。

---

## 1. 全局调用约定

### 1.1 认证

除健康检查、登录注册能力探测和公开发现接口外，接口通常要求：

```http
Authorization: Bearer <access-token>
```

登录示例：

```bash
curl -X POST http://localhost:5055/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"user@example.com","password":"<redacted>"}'
```

成功响应：

```json
{
  "token": "<access-token>",
  "expires_in": 3600,
  "user": {
    "username": "user@example.com",
    "role": "user"
  }
}
```

标记为“管理员”的接口要求全局 `admin`；标记为“Owner/Admin”的接口要求当前用户是工作空间 Owner 或全局管理员。

### 1.2 Workspace 隔离

涉及用户数据和运行数据的请求应显式携带：

```http
X-Workspace-Id: workspace_demo
```

Workspace ID 约束：

- 以小写字母开头；
- 仅包含小写字母、数字、下划线 `_` 和短横线 `-`；
- 最大 64 个字符；
- URL 路径中的 `{workspace_id}` 与请求头工作空间必须满足对应访问控制。

同一 `run_id`、`session_id`、知识包、数据源、证据、MCP Token 和 Solver Job 只在其用户/工作空间边界内可见。

### 1.3 通用请求头

| 请求头 | 使用场景 | 说明 |
| --- | --- | --- |
| `Authorization` | 受保护接口 | Bearer Access Token |
| `X-Workspace-Id` | 工作空间接口 | 明确数据隔离范围 |
| `Idempotency-Key` | 创建 Run、Evidence 重建、部分 Solver/清理接口 | 同一业务请求重试时保持不变；新业务请求必须换新值 |
| `Last-Event-ID` | SSE 重连 | 从已接收的事件序号后继续；也可使用 `after_seq` |
| `traceparent` | Run、Solver 等链路 | 可选 W3C Trace Context；格式错误返回 `400` |
| `X-Request-Id` | 知识包变更审计 | 可选请求关联 ID |

### 1.4 SSE

SSE 响应使用：

```http
Content-Type: text/event-stream
Cache-Control: no-cache
X-Accel-Buffering: no
```

断线重连时，客户端应保存最后一个 `id`，通过 `Last-Event-ID` 或 `?after_seq=<seq>` 续读。二者同时存在时必须相同。

### 1.5 响应与错误体

代码中存在三类历史错误体，客户端应优先按 HTTP 状态码判断，再兼容读取 `error.error_code`、顶层 `error_code`、`code` 或 `detail`：

```json
{
  "error": {
    "type": "async_run_error",
    "error_code": "INVALID_ARGUMENT",
    "detail": "request is required",
    "retriable": false
  }
}
```

```json
{"error":"Session not found","error_code":"SESSION_NOT_FOUND"}
```

```json
{"code":"invalid_solver_input","status":"error","retryable":false}
```

---

# 第一部分：Consumer Agentic API

## 2. 健康检查与认证

### 2.1 端点总览

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/health` | 公开 | 进程与 Runtime 状态 |
| `HEAD` | `/health` | 公开 | 轻量存活探测 |
| `GET` | `/ready` | 公开 | 就绪返回 `200`，未就绪返回 `503` |
| `GET` | `/health/runtime` | 公开 | Runtime 指标；容器未创建时返回 `503` |
| `GET` | `/auth/capabilities` | 公开 | 查询是否开放注册 |
| `POST` | `/auth/register` | 公开/按配置 | 注册用户 |
| `POST` | `/auth/login` | 公开 | 登录并返回 Access Token |
| `POST` | `/auth/refresh` | Refresh Cookie | 刷新 Access Token；仅支持相应认证模式 |
| `POST` | `/auth/logout` | Refresh Cookie | 吊销 Refresh Token 并清理 Cookie |
| `GET` | `/auth/me` | 已认证 | 当前用户信息 |
| `GET` | `/auth/users` | 管理员 | 无参数返回全量用户列表；可选 `page`、`page_size` 分页 |
| `POST` | `/auth/users` | 管理员 | 创建用户 |
| `PUT` | `/auth/users/{username}` | 管理员 | 修改密码或角色 |
| `DELETE` | `/auth/users/{username}` | 管理员 | 删除用户并执行关联清理 |
| `PUT` | `/auth/change-password` | 已认证 | 修改当前用户密码 |

健康响应示例：

```json
{
  "status": "ok",
  "runtime": {
    "ready": true,
    "state": "ACCEPTING"
  }
}
```

用户管理常用请求：

`GET /auth/users?page=1&page_size=50` 是分页示例，返回 `{"users":[...],"total":N,"page":1,"page_size":50,"has_next":true|false}`。接口不带分页参数时返回全量；传入分页参数时，`page` 默认 1，`page_size` 默认 50，可设置每页 1～100 条。用户与授权页面默认 20 条，可选 10、20、50 条。参数无效返回 400 `{"error":"分页参数不合法"}`；超出末页返回空列表和实际总数。

管理员建号和自助注册达到配置的用户数量上限时返回 400 `{"error":"用户数量已达上限: N"}`，`N` 是当前配置值。

```json
{
  "username": "user@example.com",
  "password": "<redacted>",
  "role": "user"
}
```

修改当前密码请求字段为 `old_password`、`new_password`；成功响应包含 `requires_relogin=true`。

---

## 3. Runs

### 3.1 端点总览

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/agentic/model-profiles` | 当前工作空间可用的公开模型 Profile |
| `POST` | `/agentic/runs` | 创建异步 Run，推荐主入口 |
| `POST` | `/agentic/runs/sync` | 同步兼容入口，等待 Run 终态后返回 JSON |
| `GET` | `/agentic/runs/{run_id}` | 查询 Run 快照 |
| `GET` | `/agentic/runs/{run_id}/events` | 订阅或重放 Run SSE |
| `POST` | `/agentic/runs/{run_id}/cancel` | 取消 Run |
| `POST` | `/agentic/runs/{run_id}/feedback` | 提交 `up`、`down` 或 `none` 反馈 |

### 3.2 创建异步 Run

```http
POST /agentic/runs
Authorization: Bearer <access-token>
X-Workspace-Id: workspace_demo
Idempotency-Key: run-request-0001
Content-Type: application/json
```

请求体：

```json
{
  "session_id": "session_demo",
  "request": "请基于知识包分析这条合成问题。",
  "agent_mode": "thinking",
  "llm_request_mode": "stream",
  "model_profile_id": "",
  "requested_operation_key": "",
  "arguments": null,
  "include_trace": false
}
```

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | :---: | --- |
| `session_id` | string | 是 | 既有 Session ID；同一 Session 同时只允许一个非终态 Run |
| `request` | string | 是 | 当前 Turn 的用户请求 |
| `agent_mode` | string | 否 | `quick`、`thinking` 或 `multi_agent` |
| `llm_request_mode` | string | 否 | `stream` 或 `sync`；不改变 create-then-stream HTTP 契约 |
| `model_profile_id` | string | 否 | 空值使用工作空间默认 Profile |
| `requested_operation_key` | string | 否 | 指定希望执行的知识包 Operation |
| `arguments` | object/null | 否 | 结构化业务参数 |
| `include_trace` | boolean | 否 | 是否在允许的终态响应中包含脱敏执行摘要 |
| `interaction_response` | object/null | 否 | 回答上一 Turn 的 HITL Checkpoint |

首次创建成功返回 `202`：

```json
{
  "created": true,
  "run_id": "run_demo_0001",
  "session_id": "session_demo",
  "turn_id": 1,
  "status": "queued",
  "last_seq": 0,
  "links": {
    "self": "/agentic/runs/run_demo_0001",
    "events": "/agentic/runs/run_demo_0001/events",
    "cancel": "/agentic/runs/run_demo_0001/cancel"
  }
}
```

同一幂等键与同一请求精确重试返回 `200`、`created=false`；同一键对应不同请求返回 `409 IDEMPOTENCY_CONFLICT`。同一 Session 已有活动 Run 时返回 `409 SESSION_BUSY`。

### 3.3 查询与订阅

`GET /agentic/runs/{run_id}` 返回字段包括：

- `run_id`、`session_id`、`turn_id`；
- `status`：`queued`、`running`、`awaiting_input`、`completed`、`failed`、`cancelled`；
- `last_seq`、时间戳、`result`、`error`、`pending_interaction`、`links`。

订阅：

```bash
curl -N "http://localhost:5055/agentic/runs/run_demo_0001/events?after_seq=0" \
  -H "Authorization: Bearer <access-token>" \
  -H "X-Workspace-Id: workspace_demo"
```

服务重启后，如果 live 事件回放窗口已不可用，接口返回 `410 EVENT_REPLAY_UNAVAILABLE`；终态仍可通过 Run 快照或 Session 历史读取。

### 3.4 HITL Checkpoint

当事件流出现 `interaction.requested`，且终态为 `awaiting_input` 时，必须用同一 `session_id`、新的 `Idempotency-Key` 再创建一个 Run：

```json
{
  "session_id": "session_demo",
  "request": "选择合成选项 A",
  "interaction_response": {
    "interaction_id": "interaction_demo",
    "type": "single_choice",
    "option_id": "option_a",
    "value": "value_a"
  }
}
```

服务端消费旧 Checkpoint，并创建新的 `run_id` 和递增 `turn_id`；旧 Run 不会被复活。对同一 Checkpoint 提交不同回答会产生 `409 INTERACTION_ALREADY_CONSUMED` 等冲突。

### 3.5 同步兼容入口

`POST /agentic/runs/sync` 接受 `request`、可选 `session_id`、`context`、`arguments`、`include_trace` 等字段。它不要求 `Idempotency-Key`，也不支持 HITL。业务执行失败可能仍返回 HTTP `200`，由顶层 `status=error` 和 `error` 表达。

```json
{
  "status": "success",
  "final_answer": "合成回答",
  "session_id": "session_demo",
  "run_id": "run_demo_0001"
}
```

### 3.6 取消与反馈

取消请求：

```json
{"reason":"user_stop"}
```

反馈请求：

```json
{"vote":"up"}
```

反馈可选值为 `up`、`down`、`none`；响应包含是否持久化以及受影响的 Evolution Memory 指纹数量。

---

## 4. Sessions

### 4.1 端点总览

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/agentic/sessions` | 会话列表；支持 `limit`、`cursor` |
| `POST` | `/agentic/sessions` | 创建会话 |
| `GET` | `/agentic/sessions/{session_id}` | 会话详情、消息及运行态摘要 |
| `PATCH` | `/agentic/sessions/{session_id}` | 修改 `pinned` |
| `DELETE` | `/agentic/sessions/{session_id}` | 删除会话及执行记录 |
| `GET` | `/agentic/sessions/{session_id}/messages` | 消息列表；支持 `limit` |
| `GET` | `/agentic/sessions/{session_id}/turns` | Turn 列表；支持 `status`、`has_feedback` |
| `POST` | `/agentic/sessions/{session_id}/generate-title` | 根据消息生成标题 |
| `POST` | `/agentic/sessions/{session_id}/interactions/{interaction_id}/cancel` | 取消待处理交互；要求幂等键 |
| `GET` | `/agentic/sessions/{session_id}/runs/{run_id}/tool-outputs/{output_ref}` | 下载完整工具输出 |

### 4.2 创建会话

```json
{
  "title": "合成示例会话",
  "agent_mode": "quick",
  "llm_request_mode": "stream",
  "model_profile_id": "",
  "selected_ontology_id": "knowledge_package_demo"
}
```

`selected_ontology_id` 必须指向当前工作空间内已启用的知识包。创建时会锁定所选知识包版本，并把 `selected_ontology_id`、`selected_ontology_version` 和 `selected_ontology_name` 写入 Session Metadata。成功返回 `201`。

### 4.3 分页与并发约束

- `GET /agentic/sessions?limit=50&cursor=...` 的 `limit` 范围是 1～100；传 `cursor` 时必须同时传 `limit`。
- 索引重建期间可能返回 `index_status=rebuilding`，此时结果来自有界权威存储回退读取。
- 删除有活动 Run 的 Session 返回 `409 SESSION_RUN_ACTIVE`。
- `PATCH` 请求体必须为 `{"pinned":true|false}`。

取消待处理交互：

```http
POST /agentic/sessions/session_demo/interactions/interaction_demo/cancel
Idempotency-Key: cancel-interaction-0001
```

### 4.4 工具输出下载

完整工具输出以文件响应返回，常见响应头包括：

- `X-Tool-Output-Ref`
- `X-Tool-Call-Id`
- `X-Tool-Output-Size`
- `X-Tool-Output-SHA256`
- `Content-Security-Policy: sandbox; default-src 'none'`

---

## 5. Memory、Skill 与 Skill Evolution

### 5.1 Memory

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/agentic/memories` | 当前用户长期记忆；支持 `memory_type`、`include_archived`、`limit`、`query` |
| `POST` | `/agentic/memories` | 新建长期记忆 |
| `PUT` | `/agentic/memories/{memory_id}` | 替换活动记忆 |
| `DELETE` | `/agentic/memories/{memory_id}` | 归档记忆，不是物理删除 |

创建或更新请求：

```json
{
  "content": "这是用于接口文档的合成偏好描述。",
  "session_id": "session_demo"
}
```

`content` 去除首尾空白后至少 8 个字符。创建遇到重复或可合并记忆时返回 `200`，新增时返回 `201`。`memory_id` 是从内部来源标识计算出的稳定公开 ID。

### 5.2 Skill

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/agentic/skills` | 已认证 | Skill 列表 |
| `GET` | `/agentic/skills/{skill_name}` | 已认证 | Skill 内容与允许工具 |
| `POST` | `/agentic/skills/upload` | 管理员工作空间 | 上传 `.zip`、`.tar`、`.tar.gz` 或 `.tgz` |
| `DELETE` | `/agentic/skills/{skill_name}` | 管理员工作空间 | 删除 Skill |

上传包根目录必须只有一个以 Skill 命名的文件夹，并包含带有效 YAML Frontmatter 的 `SKILL.md`；其中 `name` 必须与目录名一致。压缩包上限 50 MiB，展开后上限 200 MiB，成员数上限 10000。

### 5.3 Skill Evolution

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `POST` | `/agentic/skill-evolution/start` | 已认证 | 从 Session Trace 发起进化任务 |
| `GET` | `/agentic/skill-evolution/tasks` | 已认证 | 任务列表；支持 `ontology_id`、`pending_only` |
| `GET` | `/agentic/skill-evolution/tasks/{task_id}` | 发起人/管理员 | 任务详情及可用的 Drift 状态 |
| `GET` | `/agentic/skill-evolution/tasks/{task_id}/diff` | 发起人/管理员 | 文件 Diff |
| `POST` | `/agentic/skill-evolution/tasks/{task_id}/approve` | 管理员 | 审批并发布 |
| `POST` | `/agentic/skill-evolution/tasks/{task_id}/reject` | 管理员 | 拒绝任务 |
| `POST` | `/agentic/skill-evolution/tasks/{task_id}/cancel` | 管理员 | 取消任务 |
| `DELETE` | `/agentic/skill-evolution/tasks/{task_id}` | 管理员 | 删除任务记录 |

启动请求：

```json
{
  "session_id": "session_demo",
  "ontology_id": "knowledge_package_demo"
}
```

`session_id` 必填；`ontology_id` 可省略并尝试从 Trace 推断。成功返回 `202`。任务公开字段包括 `task_id`、`ontology_id`、`session_id`、`run_id`、`status`、`stage`、`active_version`、`change_summary`、时间戳和审批结果。

审批请求：

```json
{
  "mode": "new_version",
  "version_name": "1.1.0"
}
```

只有 `completed`、`approved`、`rejected` 状态可读取 Diff；源码漂移可能使审批门禁失败并返回 `409`。

---

## 6. 知识包与业务数据源

### 6.1 知识包端点

| 方法 | 路径 | 权限/说明 |
| --- | --- | --- |
| `GET` | `/agentic/ontologies` | 列出知识包、版本、启用状态、Checkpoint 与数据源摘要 |
| `GET` | `/agentic/ontologies/{ontology_id}/capabilities/business-checkpoint` | 查询 Business Checkpoint 能力 |
| `PUT` | `/agentic/ontologies/{ontology_id}/capabilities/business-checkpoint` | Owner/Admin；启停能力 |
| `PUT` | `/agentic/ontologies/{ontology_id}/status` | Owner/Admin；启用或禁用知识包 |
| `PUT` | `/agentic/ontologies/{ontology_id}/active-version` | Owner/Admin；切换活动版本 |
| `DELETE` | `/agentic/ontologies/{ontology_id}` | Owner/Admin；删除知识包 |
| `DELETE` | `/agentic/ontologies/{ontology_id}/versions/{version}` | Owner/Admin；删除指定版本 |
| `GET` | `/agentic/ontologies/{ontology_id}/download` | 下载知识包 ZIP |
| `GET` | `/agentic/ontologies/{ontology_id}/graph` | 图视图 |
| `GET` | `/agentic/ontologies/{ontology_id}/tree` | 目录树视图 |
| `GET` | `/agentic/ontologies/{ontology_id}/raw-file` | 读取包内原始文件 |
| `GET` | `/agentic/ontologies/{ontology_id}/files` | 列举 `operations`、`objects` 或 `assets` 文件 |
| `GET` | `/agentic/ontologies/{ontology_id}/file` | 读取 Markdown 或只读 Asset |
| `PUT` | `/agentic/ontologies/{ontology_id}/file` | Owner/Admin；修改既有 Markdown |
| `POST` | `/agentic/ontologies/{ontology_id}/upload` | Owner/Admin；上传 Markdown |
| `POST` | `/agentic/ontologies/import-zip` | Owner/Admin；导入 v0.1 知识包 ZIP |

常见查询参数：

- 文件浏览接口：`folder=operations|objects|assets`、`name=<file>`、可选 `version=<version>`；
- `assets` 只读，不能通过编辑器修改或上传；
- 确定性 Operation 声明及锁定包不能原地修改，必须发布新知识包版本。

### 6.2 Business Checkpoint 能力

启用请求：

```json
{
  "enabled": true,
  "expected_revision": "<current-revision>"
}
```

启用前，活动版本必须存在可读的 `assets/business-checkpoint-template.md`；否则返回 `409`。`expected_revision` 用于乐观并发控制，版本不匹配返回 `409`。

### 6.3 导入知识包

```bash
curl -X POST http://localhost:5055/agentic/ontologies/import-zip \
  -H "Authorization: Bearer <access-token>" \
  -H "X-Workspace-Id: workspace_demo" \
  -F "file=@knowledge-package-demo.zip" \
  -F "action=new_version" \
  -F "new_version=1.1.0"
```

表单字段：

| 字段 | 必填 | 说明 |
| --- | :---: | --- |
| `file` | 是 | `.zip`；必须是可导入的 v0.1 ontology package |
| `overwrite` | 否 | 覆盖模式兼容开关 |
| `action` / `import_action` | 否 | 冲突处理动作，例如发布新版本 |
| `new_version` / `version` | 否 | 目标版本名 |

导入会校验 `manifest.yaml`、知识包 ID、版本、对象/字段别名、目录安全性和文件限制。已存在且未指定处理动作时可返回 `409 requires_confirmation=true`。成功响应包含 `created`、`overwritten`、`ontology_id`、`version`、`active_version`、对象/Operation 数量、警告与预览等字段。

### 6.4 业务数据源

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/agentic/business-data/provider-schemas` | 已认证 | Provider 配置 Schema |
| `GET` | `/agentic/ontologies/{ontology_id}/data-source` | 已认证 | 查询知识包数据源，敏感字段已脱敏 |
| `PUT` | `/agentic/ontologies/{ontology_id}/data-source` | Owner/Admin | 保存数据源 |
| `DELETE` | `/agentic/ontologies/{ontology_id}/data-source` | Owner/Admin | 删除数据源 |
| `POST` | `/agentic/ontologies/{ontology_id}/data-source/test` | Owner/Admin | 测试已保存或请求体中的临时配置 |

当前注册的 Provider：

- `api_gateway`
- `nl2sql_http`
- `nl2sql_template`
- `mindsdb`
- `dataagent`
- `neo4j`
- `hugegraph`

先调用 `provider-schemas` 获取对应 Provider 的必填字段、字段类型和 Secret 标识，不要把某个 Provider 的配置结构套到其他 Provider。

通用保存形态：

```json
{
  "mode": "remote",
  "provider": "api_gateway",
  "config": {
    "base_url": "https://service.example.net/api",
    "api_token": "${API_TOKEN}"
  }
}
```

测试接口请求体非空时测试临时配置；请求体为空时测试已保存配置。响应形如：

```json
{
  "success": true,
  "message": "connection succeeded",
  "tested_at": "2026-09-18T10:00:00Z"
}
```

---

## 7. Evidence

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/agentic/evidence/{evidence_id}` | 已认证 | 按 Evidence ID 解析证据 |
| `GET` | `/agentic/ontologies/{ontology_id}/evidence-index/status` | 已认证 | 索引能力、状态、代次、计数及构建信息 |
| `POST` | `/agentic/ontologies/{ontology_id}/evidence-index/rebuild` | 管理员工作空间 | 手动重建索引；要求幂等键 |
| `POST` | `/agentic/ontology-evidence/cleanup` | 管理员工作空间 | 清理静态 Evidence 代次 |
| `POST` | `/agentic/runtime-facts/cleanup` | 管理员工作空间 | 清理 Runtime Facts |

重建请求：

```http
POST /agentic/ontologies/knowledge_package_demo/evidence-index/rebuild
Idempotency-Key: evidence-rebuild-0001
```

```json
{
  "reason": "管理员主动重建合成示例索引",
  "semantic": "inherit"
}
```

`reason` 长度为 1～200；`semantic` 可为 `inherit`、`enable`、`disable`。当前版本请求 `enable` 但缺少相应能力时返回 `503 INDEX_CAPABILITY_MISSING`。新任务返回 `202`；精确幂等重试可返回 `200`。

索引状态可能包括：`disabled`、`epoch_pending`、`queued`、`building_base`、`lexical_ready`、`building_semantic`、`ready`、`base_failed`、`semantic_degraded`、`stale`、`manual_required`。

清理请求：

```json
{
  "dry_run": true,
  "ontology_id": "knowledge_package_demo",
  "older_than_days": 30,
  "max_items": 1000,
  "reason": "合成示例清理"
}
```

- `max_items` 范围 1～5000；
- 静态 Evidence 最小保留 7 天，Runtime Facts 最小保留 30 天；
- 默认 `dry_run=true`；实际删除时 `reason` 和 `Idempotency-Key` 必填。

---

## 8. Workspaces

### 8.1 端点总览

| 方法 | 路径 | 权限/说明 |
| --- | --- | --- |
| `GET` | `/agentic/workspaces` | 当前用户可见工作空间 |
| `POST` | `/agentic/workspaces` | 创建工作空间 |
| `GET` | `/agentic/workspaces/{workspace_id}` | 工作空间详情 |
| `PATCH` | `/agentic/workspaces/{workspace_id}` | 更新名称、描述；仅管理员可转移 Owner |
| `PUT` | `/agentic/workspaces/{workspace_id}/members` | Owner/Admin；替换成员列表 |
| `POST` | `/agentic/workspaces/{workspace_id}/members/validate` | Owner/Admin；验证成员身份 |
| `DELETE` | `/agentic/workspaces/{workspace_id}` | Owner/Admin；有活动 Run 时拒绝 |
| `POST` | `/agentic/workspaces/{workspace_id}/default` | 管理员；设为全局默认 |
| `GET` | `/agentic/workspaces/current/runtime-config` | 当前请求工作空间运行配置 |
| `GET` | `/agentic/workspaces/{workspace_id}/runtime-config` | 指定工作空间运行配置 |
| `PATCH` | `/agentic/workspaces/{workspace_id}/runtime-config` | 管理员 |
| `GET` | `/agentic/workspaces/{workspace_id}/llm-profiles` | 可访问成员 |
| `PATCH` | `/agentic/workspaces/{workspace_id}/llm-profiles` | 管理员 |
| `POST` | `/agentic/workspaces/{workspace_id}/llm-profiles/test` | 管理员 |

### 8.2 创建与成员管理

```json
{
  "id": "workspace_demo",
  "name": "合成示例工作空间",
  "description": "仅用于文档示例",
  "owner": "user@example.com",
  "set_as_default": false
}
```

普通用户创建时 Owner 固定为自己；仅管理员可指定 `owner` 和 `set_as_default`。成员替换请求：

```json
{"members":["user@example.com"]}
```

成员验证请求：

```json
{"username":"user@example.com"}
```

删除工作空间前必须没有活动 Run；否则返回 `409 WORKSPACE_RUN_ACTIVE` 并携带相关 `run_id`、`session_id` 和状态。

### 8.3 运行与 LLM Profile 配置

- `runtime-config` 控制当前工作空间 Runtime 行为；PATCH 请求体不能为空。
- 观测不再按工作空间配置，全局配置见 10.2。
- `llm-profiles` GET 返回 `{"profiles":[...]}`；PATCH 支持工作空间级 Profile 覆盖；`test` 测试指定 Profile 连接。
- 全局管理员权限不等于可以省略 `X-Workspace-Id`，调用工作空间数据接口仍建议显式携带。

---

## 9. Operation Evolution

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/agentic/operations/proposals` | 已认证 | 跨 Operation 聚合列表；`status` 过滤 |
| `GET` | `/agentic/operations/proposals/export` | 已认证 | 导出 Proposal JSON；支持 `records_limit` |
| `GET` | `/agentic/operations/{ontology_id}/{operation_key}/proposals` | 已认证 | 单个 Operation Proposal；可 `include_records=true` |
| `POST` | `/agentic/operations/{ontology_id}/{operation_key}/proposals/{fingerprint}/endorse` | 已认证 | 背书 Proposal |
| `POST` | `/agentic/operations/{ontology_id}/{operation_key}/proposals/{fingerprint}/reject` | 已认证 | 拒绝 Proposal |
| `PATCH` | `/agentic/operations/{ontology_id}/{operation_key}/proposals/{fingerprint}` | 已认证 | 修改规范化内容 |
| `POST` | `/agentic/operations/{ontology_id}/{operation_key}/rescan` | 已认证 | 请求 Patcher 重新扫描 |
| `GET` | `/agentic/operations/pending` | 已认证 | 待审批 Staged Patch |
| `GET` | `/agentic/operations/{ontology_id}/{operation_key}/staged` | 已认证 | 原文、暂存内容与 Metadata |
| `POST` | `/agentic/operations/{ontology_id}/{operation_key}/staged/apply` | 管理员工作空间 | 应用暂存 Patch |
| `POST` | `/agentic/operations/{ontology_id}/{operation_key}/staged/reject` | 管理员工作空间 | 丢弃暂存 Patch |

编辑 Proposal：

```json
{"content":"这是新的合成 Operation 建议内容。"}
```

`content` 至少 4 个字符。Apply 会校验原文件 SHA、知识包活动版本、确定性包不可变约束和 Mutation Revision；成功后归档旧 `.md`、提交新内容、清理 Staged 文件，并把合并的 Proposal 转为 `applied`。并发漂移返回 `409`。

---

# 第二部分：平台与集成 API

## 10. 系统与可观测配置

### 10.1 System Config

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/api/model-profile-references` | 管理员 | 查询 Profile 引用；可传 `profile_id` |
| `GET` | `/api/system-config` | 已认证 | 脱敏系统配置；响应头含配置代次和 Profile 指纹 |
| `GET` | `/api/system-config/readiness` | 已认证 | 配置就绪状态 |
| `GET` | `/api/system-config/template` | 管理员 | 下载 JSON 配置模板 |
| `PATCH` | `/api/system-config` | 管理员 | 更新一个配置 Section |
| `POST` | `/api/system-config/import` | 管理员 | 导入多个 Section |
| `POST` | `/api/system-config/test` | 管理员 | 测试指定 Section 的连接 |

更新请求：

```json
{
  "section": "llm_profiles",
  "data": {
    "profiles": []
  },
  "precondition": {
    "generation": 3
  }
}
```

导入请求为 `{"config":{...}}`；测试请求为 `{"section":"llm","data":{...}}`。Profile 前置条件不满足返回 `409`。

### 10.2 运行观测

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/api/local-observability/status` | 已认证 | 观测状态：`enabled`、`retention_days`；管理员另含 `storage` 容量占用 |
| `GET` | `/api/local-observability/config` | 管理员 | 全局观测配置与容量占用 |
| `PATCH` | `/api/local-observability/config` | 管理员 | 修改 `enabled`、`retention_days`（1–3650）、`max_storage_bytes`（≥ 1）的任意子集；未知字段或越界返回 `400`；保存后立即生效 |
| `GET` | `/api/local-observability/overview` | 已认证 | 总览：运行量、成功率、失败 / 取消、耗时分位、Token、趋势、工具排行、环节耗时、最近运行、筛选项 |
| `GET` | `/api/local-observability/runs` | 已认证 | 运行列表，游标分页 |
| `GET` | `/agentic/performance/runs/{run_id}` | 已认证 | 运行详情：头部、耗时四分段、调用链明细、LLM 合计、工具聚合；状态为 `awaiting_input` 时附 `next_run`（同一会话的后续运行 `run_id` / `status` / `start_ms`，尚无时为 `null`）；可选参数 `workspace` 只作查找提示，可见性照常校验 |
| `GET` | `/agentic/internal/modeling/performance/runs/{run_id}` | Modeling 服务令牌 | Modeling 评测回退：直接工具调用列表 |

- 统计口径：只统计已创建的运行；在创建运行之前就被拒绝的请求（如未配置模型、参数校验失败、限流）不计入运行量与失败数。
- 数据范围：管理员看到全部运行，总览筛选项的 `users` 含全部账号；其他用户只看到本人发起、且在其有权访问的工作空间内的运行（`user` 参数对其不生效），他人的或不存在的运行详情返回 `404`。
- 总览参数：`window=1h|24h|7d|30d`（默认 `24h`）、`user`、`workspace`、`status`（`success` / `error` / `cancelled` / `awaiting_input`，其他取值返回 `400`）、`model`；列表的 `from` / `to` / `min_ms` / `limit` 无法解析为整数时同样返回 `400`。1h / 24h 由当前未满的时段加之前的整段组成，7d / 30d 按整 UTC 日计；时间窗不超过保留天数。
- 列表参数：总览参数外加 `session`、`tool`、`from` / `to`（运行开始时间区间，毫秒）、`min_ms`（总耗时下限）、`sort=start_ms|duration_ms`、`order=desc|asc`、`cursor`（原样回传上一页的 `next_cursor`）、`limit`（默认 50，取值 1–200，超出范围按最近的边界取值）。
- 总览筛选项：`workspaces` 每项含 `id`、`name`、`owner`（无所有者为空串）、`is_default`（是否全局默认工作空间），管理员为全部工作空间，其他用户为本人是所有者或成员的工作空间（与工作空间切换器一致）；`user_workspaces` 按用户给出其为所有者或成员的工作空间，对管理员账号也不放宽。用户在其他工作空间发起的运行，在工作空间选“全部”时可见。
- 总览 `recent_runs` 与运行详情的 `run` 另含 `workspace_name`、`workspace_owner`（所有者只在名称与其他可见空间重复时给出，否则为空串），用于显示"名称 · 所有者"。
- 总览 `trend` 每个时段含 `start_ms`、`end_ms`、`run_count`、`error_count`、`cancelled_count`；成功（含请求输入）为三者之差。
- 无样本时成功率、耗时分位、平均耗时与环节耗时为 `null`，计数类为 `0`。
- 本地观测关闭时，总览、列表与运行详情返回 `409 {"code":"OBSERVABILITY_DISABLED"}`；Modeling 回退接口不受影响。
- Modeling 回退接口响应：`{"run_id","session_id","status","tools":[{"labels":{"tool_name"},"status","duration_ms"}]}`，`tools` 为直接调用、按开始时间排序；`session_id` 参数不匹配或运行不存在返回 `404`。

---

## 11. MCP

### 11.1 管理 API

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| `GET` | `/agentic/mcp/runtime/status` | 已认证 | Runtime、Transport、工作空间 Endpoint 及服务 URL |
| `GET` | `/agentic/mcp/runtime/concurrency` | 已认证 | 流式并发设置，范围 1～32 |
| `PATCH` | `/agentic/mcp/runtime/concurrency` | 管理员 | 更新并发 |
| `GET` | `/agentic/mcp/tokens` | 已认证 | 当前用户、当前工作空间 Token 元数据 |
| `POST` | `/agentic/mcp/tokens` | 已认证 | 创建 Token，明文只在本次响应出现 |
| `DELETE` | `/agentic/mcp/tokens/{token_id}` | 已认证 | 吊销 Token |

并发更新请求：

```json
{"stream_user_workspace_concurrency":5}
```

Token 创建请求：

```json
{
  "name": "synthetic-client",
  "scopes": ["mcp:search", "mcp:chat"],
  "expires_in": 86400,
  "ontology_id": "knowledge_package_demo"
}
```

`ontology_id` 可选；一旦传入必须是当前工作空间内有效的非空知识包 ID。应立即安全保存创建响应中的 Token，后续列表不会再次返回明文。

### 11.2 MCP Transport

MCP 工具不是普通 Consumer REST。运行时为每个工作空间生成 `mcp_endpoint_id`，典型路径为：

```text
/<mcp_endpoint_id>/search/mcp
/<mcp_endpoint_id>/chat/mcp
```

支持 Streamable HTTP/SSE。实际完整地址、Transport 和服务可用性必须从 `GET /agentic/mcp/runtime/status` 获取，不应在客户端硬编码 Endpoint ID。

---

## 12. Solver

### 12.1 公共稳定接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/solver/runs` | 创建/恢复 Solver Run；协调服务启用时要求幂等键 |
| `GET` | `/api/solver/runs/{run_id}` | 查询 Solver Run |
| `POST` | `/api/solver/validations` | 兼容的独立校验入口；集成协调服务启用时返回 `410` |
| `GET` | `/api/solver/history` | Job 历史；支持 `limit`、`cursor` |
| `POST` | `/api/solver/history/{job_id}/retry` | 对可重试失败 Job 创建新 Attempt |
| `GET` | `/api/solver/history/{job_id}/candidate-results` | 读取校验通过的 Candidate Artifact |
| `GET` | `/api/solver/history/{job_id}/evidence` | 读取公开校验证据 |

创建请求：

```http
POST /api/solver/runs
Idempotency-Key: solver-run-0001
```

```json
{
  "knowledge_package_id": "knowledge_package_demo",
  "knowledge_package_revision": "1.0.0",
  "operation_key": "synthetic_operation",
  "arguments": {
    "items": [
      {"id":"item_001","weight":1}
    ]
  }
}
```

如果省略 `operation_key`，可用 Solver 能力必须能够唯一确定；否则返回 `409 solver_capability_drift`。知识包版本、契约摘要或 Schema 发生漂移时不会静默切换能力。

重试请求：

```json
{"attempt_id":"attempt_demo_0002"}
```

`attempt_id` 可选；重试不能修改原 Job 的问题、Endpoint 或绑定。不存在返回 `404`，不可重试返回 `409 solver_retry_not_allowed`。

### 12.2 底层协调接口

以下接口属于低层集成契约，业务客户端优先使用 `/api/solver/*`：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/agentic/solver-coordination/v1/candidate-sets` | 持久化不可变 Candidate Set |
| `POST` | `/agentic/solver-coordination/v1/validation-runs` | 校验 Candidate Set；要求 `Idempotency-Key` |
| `GET` | `/agentic/solver-coordination/v1/runs/{run_id}` | 查询底层协调 Run |

Candidate Set 请求字段为 `knowledge_package_id`、`knowledge_package_revision`、`plan`。Validation 请求字段为 `source_run_id`（兼容 `parent_solve_run_id`）、`candidate_set_ref`、`candidate_set_digest`、可选 `candidate_digest`、`validator_revision`。

---

# 第三部分：协议 API

## 13. A2A

### 13.1 A2A 1.0 HTTP+JSON

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/.well-known/agent-card.json` | 标准 Agent Card，支持 ETag/304 |
| `POST` | `/a2a/rest/message:send` | 创建任务；默认阻塞至终态或交互中断 |
| `GET` | `/a2a/rest/tasks` | 任务列表 |
| `GET` | `/a2a/rest/tasks/{task_id}` | 查询任务 |
| `POST` | `/a2a/rest/tasks/{task_id}:cancel` | 取消非终态任务 |

标准消息示例：

```json
{
  "message": {
    "messageId": "message_demo_0001",
    "role": "user",
    "parts": [
      {"kind":"text","text":"请处理一条合成任务。"}
    ],
    "contextId": "session_demo"
  },
  "configuration": {
    "returnImmediately": false
  }
}
```

除标准 Agent Card 外，A2A 1.0 REST 请求还必须携带：

```http
A2A-Version: 1.0
```

也可在缺少请求头时使用同名查询参数；版本缺失、空值或不是 `1.0` 时返回 `400 UNSUPPORTED_VERSION`。

响应以 `{"task":{...}}` 返回。标准适配当前不支持客户端用既有 `message.taskId` 做多轮继续。

下列标准能力明确返回 `400` 不支持：

- `POST /a2a/rest/message:stream`
- `GET|POST /a2a/rest/tasks/{task_id}:subscribe`
- `GET /a2a/rest/extendedAgentCard`
- `GET|POST /a2a/rest/tasks/{task_id}/pushNotificationConfigs`
- `GET|DELETE /a2a/rest/tasks/{task_id}/pushNotificationConfigs/{config_id}`

### 13.2 Legacy A2A 兼容接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/.well-known/a2a/agent-card.json` | 旧 Agent Card |
| `POST` | `/a2a/tasks` | 创建后台 Task，返回 `202` |
| `GET` | `/a2a/tasks/{task_id}` | Task 快照 |
| `DELETE` | `/a2a/tasks/{task_id}` | 取消 Task |
| `GET` | `/a2a/tasks/{task_id}/events` | 以 `task.update` 重放事件 |
| `POST` | `/a2a/tasks/stream` | 创建并以 `task.update` 流式返回 |

Legacy 创建请求：

```json
{
  "message": "请处理一条合成任务。",
  "session_id": "session_demo",
  "context": {
    "agent_mode": "quick"
  }
}
```

Legacy Task 状态为 `pending`、`in_progress`、`completed`、`failed`、`canceled`、`not_found`。新接入优先使用标准 A2A 路径。

---

## 14. ACP

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/acp/agent` | Agent 详情、能力、认证与 Endpoint |
| `POST` | `/acp/runs` | 创建 ACP Run，返回 `202` |
| `GET` | `/acp/runs` | 当前用户 ACP Run 列表 |
| `GET` | `/acp/runs/{run_id}` | Run 状态 |
| `POST` | `/acp/runs/{run_id}/execute` | 等待既有 Run 终态并返回 JSON |
| `POST` | `/acp/runs/{run_id}/stream` | 流式读取既有 Run |
| `POST` | `/acp/runs/execute_stream` | 创建并流式执行 |
| `POST` | `/acp/runs/{run_id}/await` | 提交 HITL 回答并同步继续 |
| `POST` | `/acp/runs/{run_id}/interact_stream` | 提交 HITL 回答并流式继续 |
| `DELETE` | `/acp/runs/{run_id}` | 取消 Run |

Run 请求：

```json
{
  "messages": [
    {
      "role": "user",
      "parts": [
        {
          "type": "text",
          "content": "请分析合成知识包。",
          "content_type": "text/plain"
        }
      ]
    }
  ],
  "context": {
    "session_id": "session_demo",
    "selected_ontology_id": "knowledge_package_demo"
  },
  "arguments": null,
  "requested_operation_key": "",
  "lang": "zh"
}
```

ACP 从 `role=user` 的文本 Part 中抽取请求。`context` 和 `arguments` 必须是对象或 `null`。

HITL 回答支持：

```json
{
  "interaction_id": "interaction_demo",
  "response_text": "合成回答",
  "value": "value_demo",
  "option_id": "option_demo"
}
```

只有 Run 处于 awaiting 状态且 Checkpoint 仍有效时才能继续，否则返回 `409`。

---

## 15. SSE 事件协议

### 15.1 `agent-stream.v2`

Canonical Run SSE 外层的 `event` 是实际事件类型；事件数据中保留统一 Envelope：

```text
id: 7
event: tool.finished
data: {"schema_version":"1.0","event_id":"run_demo_0001:7","run_id":"run_demo_0001","seq":7,"event_type":"tool.finished","status":"running","payload":{}}
```

公共投影中的核心字段为：

| 字段 | 说明 |
| --- | --- |
| `event_id` | 事件唯一 ID，通常与 Run/Seq 关联 |
| `seq` | 同一 Run 内单调递增序号 |
| `ts` | 毫秒时间戳 |
| `session_id` / `run_id` / `turn_id` | 执行定位 |
| `type` 或 `event_type` | 事件类型 |
| `source` | 节点与组件来源 |
| `payload` | 事件载荷 |

主要事件类型：

- Run/Turn：`run.started`、`turn.started`、`turn.finished`
- 模型：`model.started`、`token.delta`、`reasoning.delta`、`reasoning.summary`、`iteration.completed`
- 工具：`tool.started`、`tool.progress`、`tool.finished`
- 业务检查点：`business.checkpoint`、`interaction.requested`
- Solver：`solver.*`
- Subagent：`subagent.started`、`subagent.delta`、`subagent.progress`、`subagent.finished`
- Subagent Group：`subagent_group.started`、`subagent_group.finished`

`turn.finished` 是唯一收口事件；客户端不应仅凭连接关闭判断成功或失败。

### 15.2 A2A `task.update`

Legacy A2A 流把 Canonical 事件投影为：

```json
{
  "task_id": "task_demo_0001",
  "session_id": "session_demo",
  "event_type": "tool.started",
  "timestamp": 1700000000000,
  "source": {
    "node": "agent_loop",
    "component": "tool"
  },
  "payload": {
    "tool_name": "ontology_context"
  }
}
```

### 15.3 ACP SSE

ACP 将 Canonical 事件投影为下列常用事件：

| ACP 事件 | 来源/含义 |
| --- | --- |
| `run.started` | `turn.started` |
| `message_delta` | 内容 `token.delta` |
| `thinking` | 推理 Token、工具启动或进度 |
| `result` | `tool.finished` |
| `answer` | 成功终态的最终输出 |
| `progress` | 性能或进度信息 |
| `run.awaiting` | 用户交互请求 |
| `run.failed` | 失败终态或执行异常 |
| `run.completed` | 流正常结束 |

---

## 16. 内部、兼容与退役接口

### 16.1 内部建模接口

这些接口是受信任服务间契约，不属于普通前端/SDK 的稳定公共 API：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/agentic/internal/modeling/business-data/search` | Modeling 使用同一工作空间数据源诊断查询 |
| `POST` | `/agentic/internal/modeling/shadow-workspaces/ensure` | 确保 Modeling 影子工作空间 |
| `GET` | `/agentic/internal/modeling/performance/runs/{run_id}` | Modeling 评测回退：获取一次运行的直接工具调用列表（见 10.2） |
| `POST` | `/agentic/mcp/internal/chat` | MCP 内部 Chat 桥接 |
| `POST` | `/agentic/mcp/internal/chat/stream` | MCP 内部流式 Chat 桥接 |

它们使用专用服务认证或 MCP Token Scope，不能用普通用户请求形态替代。

### 16.2 退役接口

`POST /agentic/runs/stream` 已永久退役，返回 `410 ENDPOINT_RETIRED`。替代流程：

1. `POST /agentic/runs` 创建 Run；
2. 读取响应中的 `links.events`；
3. `GET /agentic/runs/{run_id}/events` 订阅 SSE。

`GET|POST|PUT|PATCH|DELETE /agentic/runs/{unsupported_path:path}` 对非 Canonical Run 控制路径统一硬返回 `404`，不要猜测或依赖未文档化子路径。

---

## 17. 错误码与接入建议

### 17.1 常见 HTTP 状态码

| 状态码 | 含义 | 客户端建议 |
| --- | --- | --- |
| `200` | 查询/操作成功；也可能是精确幂等重试 | 检查业务 `status` |
| `201` | 资源创建成功 | 保存返回的资源 ID |
| `202` | 异步任务已受理 | 轮询状态或连接 SSE |
| `400` | 参数、格式或协议错误 | 修正请求，不原样重试 |
| `401` | 未认证或 Token 无效 | 刷新或重新登录 |
| `403` | 权限或工作空间访问不足 | 不自动重试 |
| `404` | 资源不存在或不在当前隔离范围 | 检查 ID 和 Workspace |
| `409` | 幂等、版本、活动 Run、Checkpoint 或变更冲突 | 读取错误码后重新同步状态 |
| `410` | 事件回放不可用或接口已退役 | 查询快照或迁移到替代接口 |
| `422` | 配置/Profile 等语义校验失败 | 修正配置 |
| `429` | TPS、并发或 Runtime 容量限制 | 按退避策略重试 |
| `500` | 服务内部错误 | 记录 Request ID，有限重试 |
| `502` | 上游服务或数据源失败 | 检查上游健康与配置 |
| `503` | Runtime draining、能力不可用或排队超时 | 仅当 `retriable=true` 时退避重试 |
| `504` | 同步等待超时 | 改用异步 Run/SSE 查询结果 |

### 17.2 推荐接入流程

1. 调用 `/health` 和 `/ready` 区分存活与就绪。
2. 登录后保存 Access Token；Remote Auth 模式按需使用 Refresh Cookie。
3. 调用 `/agentic/workspaces`，选择并持久化 `workspace_id`。
4. 调用 `/agentic/ontologies` 和 `/agentic/model-profiles` 获取当前可用能力。
5. 创建 Session，再以唯一 `Idempotency-Key` 创建 Run。
6. 使用响应中的 Event URL 消费 SSE，保存最后 `seq` 供重连。
7. 以 `turn.finished` 判定终态；遇到 `awaiting_input` 时创建新 Run 回答 Checkpoint。
8. 对管理变更、Evidence 重建和 Solver 任务保留幂等键、版本及错误码证据。

### 17.3 兼容性边界

- 公开 REST 的首选执行契约是 `/agentic/runs` 的 create-then-stream。
- A2A、ACP 和 MCP 是同一 Runtime 上的协议投影，不应混用各自的外部 Run/Task ID。
- `/agentic/internal/*` 和 MCP 内部 Chat 不作为普通 SDK 的稳定交付面。
- 系统不会暴露自动生成的 OpenAPI；升级时应以代码、正式文档和契约测试为准。
- Secret 字段只提交占位符或安全注入值，不写入日志、示例、URL 或前端持久化存储。
