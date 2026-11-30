---
status: draft
scope: webui
package_version: 0.1.1
engineering_tag: 0.1.1
updated: 2026-08-21
aligned_with:
  - FEAT-001  # proposed
  - FEAT-002  # proposed
  - FEAT-003  # proposed
  - FEAT-004  # proposed
  - FEAT-005  # proposed
  - FEAT-006  # proposed
feature_acceptance: proposed
implementation: community/finance/workshop/builder/intent-agent-builder/src/webui/
---

# WebUI L2 架构

## 1. 文档范围与职责边界

说明 IntentAgent Builder 统一 WebUI 的对内实现设计。

| 文档 | 内容 |
| --- | --- |
| [L1](./L1-architecture.md) | 对外：角色、页面职责、Session/Workspace、流式语义、安全边界 |
| L2（本文） | 对内：前后端组件、存储、HTTP/SSE 适配、工作区治理、配置 |
| 发布边界 | [Finance Builder Release Notes](../../../../RELEASE_NOTES.md) |

建议实现根目录（Feature 接受后冻结）：

```text
community/finance/workshop/builder/intent-agent-builder/src/webui/
├─ backend/          # HTTP API、SessionStore、Workspace、OrchestratorClient
├─ frontend/         # 三栏页面
└─ README.md
```

### 1.1 WebUI 负责的职责

1. WebUI 是**用户统一入口**（前端 + 后端），提供三栏页面布局：左栏会话导航，中栏对话与输入区（含控制栏），右栏工作区视图与评估修正视图。
2. WebUI 后端创建 Builder `session_id` 并持久化 `session_id` → 工作区目录映射；浏览器不得指定或改写服务端工作区绝对路径。
3. 对浏览器与用户可见交换一律使用**工作区相对路径**；服务端绝对路径仅用于后端内部及对 Orchestrator 的**受信通道**，不得回显到页面、普通日志或下载响应。
4. WebUI 后端**只**与 Intent Agent Orchestrator 交互（AgentApp 会话式入口 / SSE）；消费回流事件并映射为用户可见事件。
5. WebUI 后端启动时加载 `build-types.yml`，向前端提供文件需求清单与模版下载。
6. WebUI 与五个 Agent 共享本地文件系统。

### 1.2 WebUI 不负责的职责（非目标）

1. WebUI **不是**专业 Agent；不提供 AgentApp/A2A 业务实例，不维护 Agent Checkpointer。
2. 浏览器**只**调用 WebUI 后端；**不持有** Orchestrator 或四个专业 Agent 的服务地址。
3. WebUI 后端**不**直连四个专业 Agent，不感知 A2A `taskId`、调用顺序或修正路由。
4. **不**建设企业资产、多租户复杂权限。
5. WebUI **不**实现编排决策、评测重算、Agent Session 重置业务页。
6. **不**建设平行于 Runtime 的另一套事件协议。
7. **不**提供暂停和继续能力。
8. **不**实现独立产物交付界面（用户通过工作区视图下载文件）。

## 2. 结构

```mermaid
flowchart TB
    USER["用户浏览器"] --> FE["WebUI Frontend\n三栏页面"]
    FE -->|"HTTP / SSE（仅 WebUI 源）"| BE["WebUI Backend"]

    subgraph WEBUI["WebUI 进程"]
        FE
        BE --> API["HTTP API 层"]
        API --> SS["SessionStore\nBuilder Session +\n用户可见事件"]
        API --> WM["WorkspaceManager\n路径解析 / 上传 / 文件树"]
        API --> OC["OrchestratorClient\n增量提交 + SSE + 控制转发"]
        API --> CFG["Config\nYAML + build-types.yml 消费"]
        BE --> CFG
    end

    OC -->|"AgentApp 会话式调用\n+ 受信 Workspace 通道"| ORCH["Intent Agent Orchestrator"]
    WM --> WS["Session Workspace\n{workspace_root}/{session_id}/"]
    SS --> DB["状态目录存储\n（SQLite）"]
```

## 3. 组件与 FEAT 映射

| 组件 | 职责 | 主要 FEAT |
| --- | --- | --- |
| Frontend Shell | 三栏页面路由；不嵌入上游地址 | 001 |
| SessionNav | 新建/列表/切换/删除会话记录；展示标题/时间/生命周期状态 | 002 |
| ChatInput | 对话展示、提交增量、反问回复；上传入口用户体验；文件需求清单与模版下载 | 004（上传写入磁盘→003） |
| GuideCard | 新会话首条消息：展示构建类型名称、用途、所需文件清单与操作引导（数据来自 build-types.yml） | 003 |
| EvalFixView | 评测结果文本与结论展示 | 004 |
| WorkspaceView | 文件树展示、下载、删除 | 003 |
| ControlBar | 当前运行 Agent 展示（来自 progress 事件）；取消入口；SSE 连接状态 | 004、005 |
| SessionStore | `session_id`、元信息、用户可见事件、映射 | 002 |
| WorkspaceManager | 目录骨架、上传写入磁盘、越界拒绝、文件删除 | 003 |
| OrchestratorClient | 组装增量请求、受信 workspace、消费 SSE、转发取消意图 | 004、005 |
| Config / Health | YAML、build-types.yml、就绪检查 | 001 |
| 端到端验收组件 | 用户旅程验收（不新增业务） | 006 |

### 3.1 FEAT → 组件 → 页面/API（摘要）

| FEAT | 前端 | 后端 |
| --- | --- | --- |
| 001 | 入口页面骨架、静态资源 | 进程启动、`GET /health`、配置装载（含 build-types.yml） |
| 002 | SessionNav | 见 §4 sessions API |
| 003 | WorkspaceView（浏览/下载/删除）、GuideCard（构建引导卡片） | 见 §4 workspace API |
| 004 | ChatInput、EvalFixView、ControlBar（当前运行 Agent） | 见 §4 `POST …/query`、`GET …/events/stream` |
| 005 | ControlBar（取消按钮） | 见 §4 `POST …/control` |
| 006 | — | tests 旅程（调用上述能力） |

## 4. 后端 HTTP API

约定：除特别说明外，浏览器请求均携带当前 `session_id`（Header 或路径参数）。响应**禁止**含服务端绝对路径。

| 能力 | 方法与资源 | 语义 |
| --- | --- | --- |
| 健康检查 | `GET /health` | 进程与状态目录/工作区根可访问 → 就绪 |
| 文件需求清单 | `GET /api/build-types` | 返回 build-types.yml 内容：文件名称、格式说明、模版路径、目标目录 |
| 模版下载 | `GET /api/templates/{filename}` | 下载模版文件 |
| 列会话 | `GET /api/sessions` | 标题、时间、生命周期状态 |
| 建会话 | `POST /api/sessions` | 后端生成 `session_id`；创建工作区骨架；**忽略/拒绝**客户端自定义工作区绝对路径 |
| 取会话+历史 | `GET /api/sessions/{id}` | 元信息 + 用户可见事件；可选 `?after_seq=` 仅返回水位之后事件（断线补齐，见 §10.1） |
| 事件推送流 | `GET /api/sessions/{id}/events/stream?after_seq=`（SSE） | **不**向 Orchestrator 提交新输入；推送已写入数据库及后续增量事件（断线重挂实时流，见 §10.1） |
| 删会话记录 | `DELETE /api/sessions/{id}` | 只删用户可见会话记录，**不**删工作区 |
| 删工作区 | `DELETE /api/sessions/{id}/workspace` | 明确确认后删工作区文件；**不**自动删会话记录 |
| 列目录 | `GET /api/sessions/{id}/workspace/tree` | 仅当前 Session |
| 上传 | `POST /api/sessions/{id}/workspace/upload` | 对话与输入区上传；写入用途目录 |
| 删除文件 | `DELETE /api/sessions/{id}/workspace/files` | 删除文件（目录不可删）；**必须** `confirm=true` |
| 下载文件 | `GET /api/sessions/{id}/workspace/files?path=` | 下载工作区文件；仅绑定 Session 边界校验 |
| 提交编排 | `POST /api/sessions/{id}/query`（SSE） | 增量文本 + 相对路径引用 → Orchestrator；回流六类事件；支持幂等键见 §10.1 |
| 任务控制 | `POST /api/sessions/{id}/control` | `cancel` → Orchestrator |

## 5. Builder Session 与事件存储

### 5.1 与 Agent Session 隔离

| 对象 | 所有者 | WebUI 行为 |
| --- | --- | --- |
| Builder Session | WebUI 后端 | 创建、持久化、映射工作区 |
| 用户可见事件 | WebUI 后端 | 保存用户输入与可展示的 Orchestrator 事件 |
| Agent Session / Checkpoint | 各 Agent | **不读、不写、不重置** |
| A2A Task | 协议 | **不用** `taskId` 当 Session |

删除用户可见会话、重置 Agent Session、删除工作区：**三个独立动作，不自动级联**。

### 5.1.1 并发策略

- 同一 `session_id` **同时仅允许一条**「本轮编排消费」：指 WebUI 仍在消费**尚未结束**的 Orchestrator SSE。该条件成立时，再开 `POST …/query` 返回可操作冲突错误。
- **`waiting_input` 例外**：当 `lifecycle_state=waiting_input`，且 Orchestrator 流已结束或处于等输入时，**允许** `POST …/query` 作为反问回复/补充输入。
- `GET …/events/stream` **不是**新一轮编排：可在本轮消费仍活跃时挂接，用于断线后继续接收已写入数据库/增量事件。
- **前端推送单通道**：同一浏览器会话对前端**只保留一条**事件推送——`POST …/query` 的响应 SSE 进行中时以前者为主；断开后改挂 `GET …/events/stream?after_seq=`。
- **消费架构（防 Orchestrator 断连取消）**：`POST …/query` 仅触发提交并返回后端已缓冲的事件流；Orchestrator SSE 消费始终由后端独立任务持有，与浏览器连接生命周期**解耦**。浏览器断开不传导给 Orchestrator（Orchestrator `/query` 端点检测到客户端断连会 set `cancel_event` 取消编排，见 `orchestrator/session/lifecycle.py` 断连取消语义），后端消费任务继续运行并写库（§10.1）。
- `POST …/control` 可与进行中的编排消费并行（取消）。
- 文件上传与文件树读写可与编排并行，但仍须绑定同一 Session 边界校验。

### 5.2 字段级设计（SQLite）

**sessions**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| session_id | TEXT 主键 | 后端生成，不透明 |
| title | TEXT | 可默认取首条用户输入截断 |
| created_at / updated_at | TEXT | ISO-8601 |
| lifecycle_state | TEXT | `pending` / `running` / `waiting_input` / `passed` / `unmet` / `cancelled` / `technical_error` |
| workspace_rel | TEXT | 相对共享根的目录名 |
| deleted_at | TEXT NULL | 会话记录软删（可选） |

**events**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | INTEGER 主键 | |
| session_id | TEXT | 外键关联 sessions |
| seq | INTEGER | 会话内序 |
| role | TEXT | `user` / `system` / `orchestrator` |
| kind | TEXT | `message` / `progress` / `ask` / `status` / `file` / `error` / `control` |
| client_submit_id | TEXT NULL | 用户提交幂等键；与 `session_id` **唯一** |
| payload_json | TEXT | 可展示内容；**禁止**存绝对路径、凭据、完整提示词 |
| created_at | TEXT | |

唯一性：`(session_id, seq)` 唯一；`(session_id, client_submit_id)` 在 `client_submit_id IS NOT NULL` 时唯一。

## 6. 工作区路径与文件操作

### 6.1 布局

```text
{workspace_root}/{session_id}/
├─ requirements/
├─ testsets/
├─ agents/
├─ evaluations/
└─ reports/
```

新建 Session 时创建上述骨架（可空目录）。

### 6.2 解析与拒绝

对任意相对路径 `p`：

1. 统一 `/`、拒绝 `\0`、拒绝绝对路径；
2. `norm = realpath(join(workspace_abs, p))`；
3. 要求 `norm` 仍位于 `workspace_abs` 之下（含拒绝越界 `..` 与越界符号链接）；
4. 失败返回可操作错误，**不**回显绝对路径。

上传、下载、删除均必须绑定 `session_id`。

### 6.3 上传入口

| 界面入口 | 归属 | 后端 |
| --- | --- | --- |
| 对话与输入区上传（含文件需求清单引导） | FEAT-004 用户体验 | `POST …/workspace/upload`（FEAT-003） |

工作区视图只提供浏览、下载和删除，不提供上传入口。

### 6.4 工作区文件操作清单

- 文件操作：**下载、删除**（仅文件可删，目录不可删）。破坏性操作需用户确认，API 侧以 `confirm=true` 表达。
- **复制相对路径**：文件树提供"复制相对路径 / 插入到输入框"操作（纯前端，复用已有文件树 API，无需新增后端端点），对应 L1 §3.4。

**会话结束不自动删除文件，不设置自动过期清理（无 TTL）**；保留和删除由用户决定。

## 7. Orchestrator 适配

### 7.1 增量提交

每轮浏览器只提交：

- 当前自然语言增量（及反问回复）；
- 可选工作区**相对路径**引用；
- `session_id`；
- `client_submit_id`（幂等键，见 §10.1）。

WebUI **不**向 Orchestrator 重传完整用户可见历史。后端负责：

1. 校验 Session 存在；
2. 将用户输入写入 `events`；
3. 经受信通道调用 Orchestrator（AgentApp 会话式入口）：携带 Builder Session 关联与已校验的工作区信息；
4. 由**后端独立消费任务**消费 Orchestrator SSE，映射为用户可见事件写入数据库并推给前端；`POST …/query` 的响应 SSE 推送的是后端已缓冲的事件（与浏览器连接生命周期解耦，见 §5.1.1 消费架构）。

### 7.2 SSE 事件映射

Orchestrator 经 `/query` SSE 发送两类事件块：

| SSE 事件 type | 字段 | WebUI 界面落点 |
| --- | --- | --- |
| `progress` | `stage`、`agent`、`state`、`text` | ControlBar 展示当前运行 Agent（`agent` 字段）；对话区展示进度文本 |
| `result` | `text`、`stopped_by_disconnect`、`waiting_input`、`downstream_error`、`evaluation_passed` | 对话区展示终态/反问/错误文本 |

Orchestrator progress 事件的 `state` 字段（五态：`working`/`waiting-input`/`completed`/`failed`/`cancelled`）映射到 `lifecycle_state` 更新。

`result.evaluation_passed`（仅评测终态轮次出现）推导 `lifecycle_state`：`true` → `passed`，`false` → `unmet`。

反问（`waiting_input`）：对话区展示反问文本，用户在同一 Session 回复。

未知 `type`：降级为通用消息展示，不得丢弃整条流。

#### L1 §3.6 六类语义映射

L1 §3.6 定义的消息、进度、反问、状态、文件或数据、错误六类语义，由上述两类 SSE 事件块覆盖：

| L1 §3.6 语义 | SSE 来源 | WebUI 界面落点 |
| --- | --- | --- |
| 消息 | `result.text`（终态文本） | 对话区；当 `result` 携带评测结论时同步展示于评估修正视图 |
| 进度 | `progress.stage`、`progress.agent`、`progress.text` | ControlBar（当前运行 Agent）；对话区（进度文本）；当 `progress.agent` 为评测阶段 Agent 时同步展示于评估修正视图 |
| 反问 | `result.waiting_input=true` 时的 `result.text` | 对话区展示反问文本；用户在同 Session 回复 |
| 状态 | `progress.state`（五态） | 映射到 `lifecycle_state`；ControlBar 展示连接/运行状态 |
| 文件或数据 | `result` 中携带的工作区相对路径引用 | 对话区展示用途与相对路径；工作区视图展示文件 |
| 错误 | `result.downstream_error` | 对话区展示脱敏摘要及可执行处理建议 |

> **EvalFixView 数据来源**：评估修正视图展示 Orchestrator 返回的评测结果文本与结论。具体来源为 `progress` 事件中 `agent` 字段指示评测阶段 Agent 时的进度文本，以及 `result` 事件中携带评测结论的 `result.text`。WebUI 根据 `progress.agent` 字段判断是否为评测阶段，将对应文本镜像到评估修正视图。`progress.agent` 的具体取值（枚举）在接口契约冻结时补列。

## 8. 任务控制

控制 API 路径见 §4（`POST /api/sessions/{id}/control`）。控制意图由 OrchestratorClient 转发给 Orchestrator。

| 用户操作 | WebUI 行为 |
| --- | --- |
| 取消 | 发送 `control=cancel` → Orchestrator 取消级联 |
| SSE 断开 | 显示连接中断；**不等于**用户取消（恢复见 §10.1） |

WebUI 展示从 Orchestrator 收到的状态；前端只发控制意图，不本地伪造终态。

## 9. 配置

从 Runtime 统一 YAML 消费（语义固定）：

| 语义 | 用途 |
| --- | --- |
| WebUI 监听地址 | 绑定 HTTP |
| Orchestrator 基址 | **仅后端** OrchestratorClient |
| 状态目录 | SessionStore 文件/SQLite 位置 |
| 共享工作区根目录 | `workspace_root` |

从部署包自带 `build-types.yml` 消费：

| 语义 | 用途 |
| --- | --- |
| 构建类型名称 | 展示给用户 |
| 文件名称、格式说明 | 文件需求清单 |
| 模版路径 | 模版下载 |
| 目标目录 | 上传后写入的工作区相对目录 |

`build-types.yml` 字段结构：

| 字段 | 说明 |
| --- | --- |
| `builder.name` | Builder 名称，展示于构建引导卡片 |
| `builder.purpose` | Builder 用途说明 |
| `builder.scenario` | 适用场景 |
| `files[].name` | 文件显示名称 |
| `files[].purpose` | 文件用途说明 |
| `files[].format` | 文件格式 |
| `files[].required` | 是否必需 |
| `files[].template` | 模版文件名（位于 `templates/` 目录） |
| `files[].target` | 上传后写入的工作区相对目录，如 `requirements/` |

模版文件位于 `build-types.yml` 同级的 `templates/` 目录。WebUI 启动时校验 `build-types.yml` 引用的每个模版文件存在，缺失则启动告警。

`GET /api/templates/{filename}` 路径安全（`templates/` 目录不在 Session workspace 体系内，§6.2 相对路径解析规则不适用，单独校验）：

- `filename` 必须逐字节命中 `build-types.yml` 引用的模版文件名（白名单）；
- 含路径分隔符、`..` 或未命中白名单时返回 404，不访问文件系统。

GuideCard 数据流：前端调用 `GET /api/build-types` 获取配置内容，本地渲染构建引导卡片。用户新建会话后在聊天区自动展示；不发起 Orchestrator 调用，不参与 SSE 事件流。

就绪检查：配置齐全且状态目录、工作区根可访问 → `/health` 就绪。
受信调用凭据（如认证令牌）：仅后端环境/配置，永不下发浏览器。

## 10. 错误与安全

| 场景 | 行为 |
| --- | --- |
| Orchestrator 不可用 | 保留用户输入；可重试错误；不伪造业务结果 |
| SSE 中断 | 显示连接状态；按 §10.1 继续读取/重新提交与幂等 |
| 上传失败/越界/不存在 | 可操作错误，不泄露绝对路径 |
| 日志与响应 | 无凭据、Authorization、完整提示词、模型推理、绝对路径、未脱敏敏感原文 |

### 10.1 SSE 断线恢复与提交幂等

1. **继续消费**：浏览器断开 SSE 时，后端继续消费 Orchestrator 流并写入数据库，不自动取消。
2. **断线重连**：前端用 `GET /api/sessions/{id}?after_seq=` 补齐历史，再挂接 `GET …/events/stream?after_seq=` 接收增量。
3. **幂等提交**：每次提交携带 `client_submit_id`，后端以 `(session_id, client_submit_id)` 去重。
4. **反问回复**：`lifecycle_state=waiting_input` 时允许 `POST …/query` 作为反问回复（见 §5.1.1 并发例外）。

## 11. 追溯表

### 11.1 FEAT ↔ L2

| FEAT | L2 章节 |
| --- | --- |
| 001 | §1.1、§3、§4 `/health` + `/build-types` + `/templates`、§9（含模版校验） |
| 002 | §5、§5.1.1 并发、§4 sessions / events/stream、§3 SessionNav |
| 003 | §6、§4 workspace API（含 `confirm`）、§3 WorkspaceView + GuideCard、§4 build-types/templates、§9 GuideCard 数据流 |
| 004 | §7、§7.2 事件映射、§3 Chat/Eval/ControlBar、§4 query SSE、§10.1 |
| 005 | §8、§4 control、§10.1 |
| 006 | 实现于 tests（不新增 §3 业务组件） |
