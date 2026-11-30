# Scheduling Agent Builder WebUI L1 架构

## 1. 模块功能

WebUI 是 Scheduling Agent Builder 面向方案开发者和集成工程师的统一构建入口。用户在浏览器中
填写 Knowledge Service、Schedule System 与可选管理规则，提交一次受约束的构建任务，查看
Orchestrator 的执行状态、校验结果、风险和 Adapted Solution 产物。

本文中的Adapted Solution指可安装到JiuwenSwarm的Scheduling Expert Harness Package，而不是独立Scheduling服务源码。

WebUI 只调用 Scheduling Agent Orchestrator，不直接调用或控制 Developer。Orchestrator 负责
创建Builder Session、校验输入、委托Developer、汇总结果，并在显式启用时启动隔离的候选Swarm Runtime、安装Package并运行评测Profile。

本模块负责：

- 提供结构化构建表单，阻止浏览器指定服务端 Built-in Solution 和 Workspace 绝对路径；
- 创建 Web Build Session，异步提交一次构建并维护用户可见状态；
- 将部署侧可信配置与用户输入组合为严格 `BuilderRequest`；
- 保存并展示构建终态、输入问题、Solution Gap、校验、风险和下一步建议；
- 通过 SSE 推送 Web Build Session 快照，并支持断线后按 Session 重新查询；
- 在 Builder Session 边界内只读浏览和下载 Adapted Solution 与构建报告；
- 提供近期构建记录和独立的结果视图。

本模块不负责：

- 实现 Developer 的代码适配、校验或 Orchestrator 的编排决策；
- 直接调用 Developer A2A 服务或向浏览器暴露 Agent 服务地址；
- 把单次结构化构建包装成当前尚不存在的自然语言多轮会话；
- 在 Orchestrator 尚无控制契约时提供暂停、继续或取消；
- 允许用户上传任意代码、编辑服务端文件或删除 Builder Session；
- 实现 Evaluation、自动优化循环、JiuwenSwarm 注册或生产级身份权限系统。

## 2. 输入输出

### 2.1 输入

| 输入 | 来源 | 说明 |
|---|---|---|
| 构建目标 | 用户 | 本次 Scheduling Agent 适配目标 |
| Knowledge Service 描述 | 用户 | Base URL、Schema 引用、身份/租户 Scope Keys 和能力 |
| Schedule System 描述 | 用户 | Base URL、标准操作、契约模式和可选 Adapter Factory |
| 管理规则 | 用户 | 可选的确认、授权、协作等业务规则；不接受 Secret |
| 构建选项 | 用户 | 可编辑区域、本地校验、服务连通性探测及候选服务启动开关 |
| 可信路径配置 | 部署方 | Built-in Solution 根目录、Builder Workspace 根目录和 Web 状态目录，只在后端使用 |
| Orchestrator 结果 | Orchestrator | `BuildResult`，包含 Builder Session、状态、校验、风险和产物引用 |

### 2.2 输出

| 输出 | 说明 |
|---|---|
| Web Build Session | 用户可见的排队、运行和终态记录，并映射到完成后返回的 Builder Session |
| 构建状态流 | 通过 SSE 返回当前快照、心跳和终态，不虚构 Orchestrator 未提供的细粒度进度 |
| 构建结果 | 状态、输入问题、Solution Gap、校验、变更摘要、风险和下一步建议 |
| 产物视图 | 当前 Builder Session 内 Adapted Solution 和报告的相对路径树及下载入口 |
| 候选服务信息 | 仅在用户显式启用且启动成功时展示 Service URL 和 Agent Card URL |

## 3. 模块设计

### 3.1 系统位置与调用链

```mermaid
flowchart TB
    USER["用户"] --> FE["WebUI 前端"]

    subgraph WEBUI["Scheduling Builder WebUI"]
        FE -->|"HTTP / SSE"| BE["WebUI 后端"]
        BE --> STORE["Web Build Store"]
        BE --> ARTIFACT["只读产物网关"]
    end

    BE -->|"BuilderRequest"| ORCH["Scheduling Agent Orchestrator"]
    ORCH -->|"DeveloperClient / A2A"| DEV["Scheduling Agent Developer"]
    ORCH --> BWS["Builder Session Workspace"]
    ARTIFACT --> BWS
```

调用约束：

- 浏览器只调用 WebUI 后端，不持有 Orchestrator、Developer 或本地文件系统地址；
- WebUI 后端负责把公开请求 DTO 映射为内部 `BuilderRequest`，可信路径只从部署配置取得；
- 首版后端可使用进程内 Orchestrator；后续可通过 Adapter 替换为 Orchestrator A2A Client，公开接口不变；
- WebUI 不改变 `BuilderRequest`、`BuildResult` 和 Developer 委托契约；
- Orchestrator 返回之前，WebUI 只展示 `QUEUED` 或 `RUNNING`，终态后再展示真实 Builder 状态。

### 3.2 构建控制台与结果界面

首版采用结构化构建控制台，而不是自然语言聊天界面。页面至少包含：

| 区域 | 作用 |
|---|---|
| 构建记录 | 新建构建、切换近期 Web Build Session，查看时间与终态 |
| 服务配置 | 填写 Knowledge 与 Schedule 服务描述，显示标准操作完整性 |
| 策略配置 | 填写可选管理规则、可编辑区域和校验选项 |
| 执行视图 | 展示排队、运行、等待修复、部分完成、可评估、失败等状态 |
| 结果摘要 | 展示变更、校验、Input Issue、Solution Gap、风险和下一步建议 |
| 产物视图 | 只读浏览 Adapted Solution 与报告，并下载当前 Session 内文件 |

候选服务默认关闭；开启时页面必须明确提示会在 Builder 主机启动本地进程。业务未达标、输入不完整、
技术失败和成功产物必须使用不同状态，不把 `PARTIAL` 或 `INPUT_REQUIRED` 表现为成功。

### 3.3 Web Build Session 与 Builder Session

WebUI 后端先创建全局唯一的 `web_session_id`，立即返回给浏览器并在后台调用 Orchestrator。
Orchestrator 在开始执行时自行创建 `builder_session_id`。二者相互独立：

```mermaid
sequenceDiagram
    participant U as 浏览器
    participant W as WebUI 后端
    participant O as Orchestrator
    U->>W: 提交公开构建请求
    W-->>U: 202 + web_session_id
    W->>O: build(BuilderRequest)
    O-->>W: BuildResult + builder_session_id
    W-->>U: SSE 终态快照
```

- `web_session_id` 用于查询页面状态和恢复 SSE；
- `builder_session_id` 是 Orchestrator 产物、委托和报告的权威边界，仅在 Orchestrator 返回后建立映射；
- WebUI 不使用 A2A `taskId` 替代上述任一标识；
- 浏览器刷新或 SSE 断开不取消后台构建；
- 首版使用单机 JSON 状态存储，进程重启后把遗留的 `QUEUED/RUNNING` 记录标记为中断失败；
- Web 状态存储可在 L2 替换为数据库，不改变公开能力。

WebUI 状态机：

```text
QUEUED -> RUNNING -> READY_FOR_EVALUATION | INPUT_REQUIRED | PARTIAL | FAILED
```

`COMPLETED` 与 `CANCELLED` 作为兼容终态展示；首版 WebUI 不主动产生取消。

### 3.4 可信配置与请求映射

公开请求不包含下列内部字段：

- `built_in_solution_ref`；
- `workspace_root`；
- 任意当前 Solution 的服务端绝对路径；
- Secret、Authorization Header 或任意可执行命令。

WebUI 后端从部署配置取得 Built-in Solution 和 Workspace，验证其存在且互不重叠，再创建
`BuilderRequest`。Schedule 的标准操作默认完整提供；只有选择 `ADAPTER_REQUIRED` 时才允许并要求
`adapter_factory`。未知字段必须拒绝，避免前端绕过受控映射。

### 3.5 状态流与恢复

WebUI 使用 SSE 发送用户可见快照，不把 UI 状态写入 Agent 协议：

| 事件 | 语义 |
|---|---|
| `snapshot` | 当前 Web Session 的完整、可幂等覆盖状态 |
| `heartbeat` | 保持连接并携带服务器时间，不表示业务进度 |
| `terminal` | 最终快照；发送后服务端可关闭本次 SSE |

客户端收到未知事件时安全忽略并继续监听。SSE 中断后，客户端先通过详情接口获取完整快照，再重新
连接事件流；不得重新提交构建请求。首版 Orchestrator 只返回终态，因此 WebUI 不展示虚构的 Developer
百分比、Token 流或内部推理。

### 3.6 产物浏览与下载

首版产物网关为只读能力：

- 仅当构建结果包含 Adapted Solution 或 Report 时建立可见产物根；
- 浏览器只看到语义根名称与 `/` 分隔的相对路径，不看到服务端绝对路径；
- 每次列出或下载都同时校验 `web_session_id`、映射的 Builder Session 和允许的产物根；
- 路径解析后必须仍位于允许根目录内，并拒绝越界、符号链接和非普通文件下载；
- 不提供上传、覆盖、重命名、移动和删除，避免 WebUI 绕过 Developer 的受控写入边界；
- 构建输入、委托请求和服务端内部日志默认不作为浏览器产物暴露。

### 3.7 异常与安全

- Orchestrator 调用失败时记录脱敏的异常类型和摘要，状态置为 `FAILED`，不伪造 `BuildResult`；
- 请求校验失败返回字段级问题，不创建后台构建；
- 状态文件采用原子替换写入，避免浏览器读到半写 JSON；
- 页面、普通日志、状态接口和下载响应不得包含凭据、模型内部推理、服务端绝对路径或完整 Prompt；
- URL 只允许 HTTP/HTTPS 契约；是否访问由用户显式选择的连通性探测控制；
- Web 服务默认只监听 `127.0.0.1`。身份认证、RBAC、TLS、审计与多租户隔离属于生产部署前置项；
- 候选启动是显式高影响选项，默认关闭，且继续复用 Orchestrator 的固定启动与超时策略。

## 4. 模块依赖

| 关联模块 | 依赖关系 | 通信方式 |
|---|---|---|
| Scheduling Agent Orchestrator | 接收严格 `BuilderRequest` 并返回 `BuildResult` | 进程内调用；可替换 A2A Adapter |
| Scheduling Agent Developer | 由 Orchestrator 委托，WebUI 不直接依赖 | 间接依赖 |
| Web Build Store | 保存公开请求摘要、状态和 Builder Session 映射 | 单机 JSON 文件 |
| Builder Session Workspace | 保存 Adapted Solution、校验与报告 | 只读文件系统访问 |
| FastAPI / Uvicorn | 提供 HTTP、SSE 和静态页面 | Python Web Runtime |

WebUI 不依赖 Knowledge Service 和 Schedule System 的业务 API；连通性检查由 Orchestrator 的
`ServiceProbe` 执行。

## 5. 对外接口

L1 定义以下能力；精确 DTO 以实现和后续 L2 契约为准：

| 能力 | 建议接口 | L1 语义 |
|---|---|---|
| 健康检查 | `GET /api/v1/health` | 返回 WebUI 后端与配置就绪状态 |
| 创建构建 | `POST /api/v1/builds` | 校验公开输入，返回 `202` 与 `web_session_id` |
| 构建列表 | `GET /api/v1/builds` | 返回近期 Web Session 的脱敏摘要 |
| 构建详情 | `GET /api/v1/builds/{id}` | 返回完整用户可见快照，不返回绝对路径 |
| 状态事件 | `GET /api/v1/builds/{id}/events` | 返回 `snapshot/heartbeat/terminal` SSE |
| 产物列表 | `GET /api/v1/builds/{id}/artifacts` | 返回当前 Session 的只读相对路径树 |
| 产物下载 | `GET /api/v1/builds/{id}/artifacts/{root}/{path}` | 在允许产物根内下载普通文件 |

错误响应使用稳定错误码、可操作摘要和可选字段名。不存在的 Session 返回 `404`；路径越界或不属于
当前 Session 的资源不通过错误信息泄露实际服务器路径。

## 6. 版本范围与后续下钻

### 6.1 首版范围

- 单机、单进程 Web Build Store；
- 结构化构建表单与近期构建记录；
- 进程内 Orchestrator 调用；
- SSE 快照、构建结果与只读产物下载；
- 响应式桌面优先界面；
- 默认不启动候选服务。

### 6.2 后续能力

- Orchestrator A2A Client Adapter 与独立部署；
- Orchestrator 增量事件契约形成后的真实阶段进度；
- 明确取消契约形成后的取消及传播；
- Evaluation 接入后的评估/修正视图与自动优化循环；
- JiuwenSwarm 注册、入口问答与 Collaboration Gateway；
- 认证、RBAC、审计、多租户状态存储和 Workspace Service。

### 6.3 关联文档

- [Scheduling Agent Builder L0](../L0-architecture.md)
- [Scheduling Agent Orchestrator L1](../scheduling-agent-orchestrator/L1-architecture.md)
- [Scheduling Agent Developer L1](../scheduling-agent-developer/L1-architecture.md)
- [标准 Schedule Tool 契约](../scheduling-agent-solution/standard-schedule-tool-contract.md)
