# WebUI L1 架构

## 1. 模块功能

WebUI 是 IntentAgent Builder 面向用户的统一入口。用户在统一页面中通过自然语言与系统交互：发起构建任务、补充材料、查看构建进度和评测结果。需要引用文件时，使用工作区相对路径。

WebUI 只与 Intent Agent Orchestrator 交互。Intent Ingestion Agent、Data Factory Agent、
Intent Agent Developer 和 Evaluation Agent 是由 Orchestrator 编排的四个专业 Agent，WebUI不直接调用或控制它们。

本模块负责：

- 提供单一对话式任务入口和完整的用户可见会话；
- 创建 Builder Session，并为每个 Session 创建独立本地工作区；
- 根据构建类型配置文件展示所需上传文件清单与模版，接收用户上传并写入当前 Session 工作区；
- 将当前增量输入、其中引用的工作区相对路径和 Workspace Context 传递给 Orchestrator；
- 保存并展示 Orchestrator 返回的消息、进度、反问、状态、文件和安全错误；
- 提供取消入口，并把控制请求交给 Orchestrator；
- 提供当前 Session 的工作区文件浏览、下载和删除能力。

本模块不负责：

- 实现意图验收、数据生成、Agent 开发、评测或编排决策；
- 直接调用、恢复或取消四个专业 Agent 的 A2A Task；
- 读取或修改任一 Agent 的内部 Session、Checkpoint 或模型上下文；
- 建设企业级资产管理或复杂权限体系；
- 重新定义 Builder 公共契约已约定的消息、Session、Workspace、流式和取消语义。

## 2. 输入输出

### 2.1 输入

| 输入                | 来源           | 说明                                                                    |
| ----------------- | ------------ | --------------------------------------------------------------------- |
| 当前用户消息            | 用户           | 自然语言任务、补充说明、确认或反问回复，可以引用当前工作区内文件或目录的相对路径；只提交当前增量，不重传完整历史              |
| 用户上传内容            | 用户           | 已分层 Intent 清单及其它必要文件；上传只负责写入当前 Session Workspace，不作为独立附件对象直接转发给 Agent |
| 构建类型文件需求配置        | 部署方          | `build-types.yml`：当前 Builder 类型所需的文件名称、格式说明、模版路径与目标目录                 |
| 任务控制              | 用户           | 取消当前 Builder 工作                                                       |
| Orchestrator 流式输出 | Orchestrator | 消息、进度、反问、状态、文件或数据、错误等 Runtime 公共语义                                    |
| 部署配置              | 部署方          | Runtime 统一 YAML 配置中与 WebUI 有关的监听地址、Orchestrator 地址、状态目录和共享工作区根目录      |

### 2.2 输出

| 输出                | 说明                                                 |
| ----------------- | -------------------------------------------------- |
| 用户可见会话            | 完整保存用户输入及 Orchestrator 返回的可展示事件，不受 Agent 内部上下文压缩影响 |
| 对话与控制栏            | 展示当前运行 Agent、进度、等待输入、失败和取消状态                       |
| 评估修正视图            | 展示 Orchestrator 返回的评测结果文本与结论                       |
| Session Workspace | 保存需求、测试集、Agent、评测结果和报告等当前会话文件                      |

## 3. 模块设计

### 3.1 系统位置与调用链

```mermaid
flowchart TB
    USER["用户"] --> FE["WebUI 前端"]

    subgraph WEBUI["WebUI"]
        FE --> BE["WebUI 后端\nBuilder Session + 用户会话"]
        BE --> WS["Session Workspace"]
        BE --> HISTORY["用户可见会话存储"]
    end

    BE -->|"会话式调用 / SSE"| ORCH["Intent Agent Orchestrator"]
    ORCH -->|"A2A"| INGEST["Intent Ingestion Agent"]
    ORCH -->|"A2A"| DATA["Data Factory Agent"]
    ORCH -->|"A2A"| DEV["Intent Agent Developer"]
    ORCH -->|"A2A"| EVAL["Evaluation Agent"]

    RUNTIME["Runtime 契约"] -.-> ORCH
    RUNTIME -.-> INGEST
    RUNTIME -.-> DATA
    RUNTIME -.-> DEV
    RUNTIME -.-> EVAL
```

调用约束：

- 浏览器只调用 WebUI 后端，不持有 Orchestrator 或专业 Agent 的服务地址；
- WebUI 后端通过 Orchestrator 的 AgentApp 会话式入口提交当前输入并接收 SSE 流；
- Orchestrator 通过 A2A 调用四个专业 Agent，WebUI 不感知具体 A2A 端点、`taskId`、调用顺序或修正路由；
- 专业 Agent 的事件先由 Orchestrator 汇总，再通过同一会话式流返回 WebUI；
- WebUI 自行保存用户可见事件和决定展示方式，不把界面组件或样式写入 Agent 协议。

不提供绕过 Orchestrator 的专业 Agent 页面。L0 中独立调用核心 Agent 的一般能力不在 WebUI 范围内。

### 3.2 页面布局

页面分为三栏，不为每个 Agent 建立独立操作页：

| 区域     | 作用                                                               |
| ------ | ---------------------------------------------------------------- |
| 会话导航   | 新建或切换 Builder Session，查看会话标题、时间和终态                               |
| 对话与输入  | 展示完整对话、上传文件、引用工作区相对路径、提交当前输入和回复 Orchestrator 转达的反问；展示所需文件清单与模版下载 |
| 工作区视图  | 浏览当前 Session 工作区中的需求、测试集、Agent、评测和报告文件；提供下载和删除                   |
| 评估修正视图 | 展示 Orchestrator 返回的评测结果文本与结论                                     |
| 控制栏    | 展示当前运行 Agent 与 SSE 连接状态；提供取消入口                                   |

布局线框：

```mermaid
flowchart LR
    subgraph LEFT["左栏"]
        NAV["会话导航\n新建 / 列表 / 切换"]
    end
    subgraph CENTER["中栏"]
        direction TB
        CHAT["对话与输入区\n对话历史 / 反问回复 / 上传 / 提交"]
        CTRL["控制栏\n当前运行 Agent / SSE 状态 / 取消"]
    end
    subgraph RIGHT["右栏"]
        direction TB
        WS["工作区视图\n文件树 / 下载 / 删除"]
        EVAL["评估修正视图\n评测结果文本与结论"]
    end
```

### 3.3 Builder Session 与用户可见会话

WebUI 后端创建全局唯一的 Builder `session_id`，浏览器只持有该不透明标识，不生成或指定
工作区根目录。WebUI 后端持久化 Builder Session、用户可见会话和工作区映射。

Builder Session 与 Agent Session 相互独立：

- WebUI 后端保存用户输入和可展示的 Orchestrator 事件，用于完整历史回溯；
- Orchestrator 和四个专业 Agent 使用各自隔离的 Checkpointer 管理内部 Session；
- WebUI 每轮只发送当前增量输入和 Builder `session_id`，不向 Agent 重传完整用户会话；
- Agent 内部上下文压缩、重置或恢复不改变 WebUI 已保存的用户可见历史；
- 删除用户可见会话、重置 Agent Session 和删除工作区是三个独立动作，不自动级联；
- WebUI 不读取 Agent Checkpoint，也不把 A2A `taskId` 当作 Builder Session 标识。

用户会话存储的具体数据库、表结构和并发策略由 L2 决定。

### 3.4 Session Workspace 与文件操作

WebUI 后端依据部署配置中的共享工作区根目录，为每个 Builder Session 创建独立工作区，并维护
`session_id -> workspace_root` 映射：

```text
{workspace_root}/{session_id}/
├─ requirements/
├─ testsets/
├─ agents/
├─ evaluations/
└─ reports/
```

文件约束：

- 上传文件写入当前 Session 的对应用途目录（如 Intent 清单写入 `requirements/`、测试集写入 `testsets/`），不使用跨会话的全局 `UPLOAD_DIR`；
- WebUI 文件树只展示当前 Session 工作区，不展示任意服务器目录或全局项目目录；
- 本期 WebUI 不建立独立的附件对象模型；页面中的"附件"只表示当前 Session Workspace 内
  文件或目录的相对路径引用；
- 用户先上传或在工作区中定位文件，再通过文件树复制相对路径并粘贴或插入自然语言输入；
- 相对路径以工作区根目录为基准并统一使用 `/`，例如 `requirements/intents.csv`，不得包含
  服务端工作区根目录；
- 文件操作最小集为**下载和删除**：用户可下载工作区文件，可删除文件（删除前需二次确认）；目录为工作区骨架，不可删除；
- 传给 Orchestrator 或浏览器的文件位置使用工作区相对路径，不暴露服务端绝对路径；
- 每次路径解析必须校验目标仍位于当前 Session 工作区内，并拒绝越界路径和越界符号链接；
- 上传、下载和删除都必须绑定当前 Builder Session，不能仅凭路径访问文件；
- 会话结束不自动删除文件，不设置自动过期清理；保留和删除由用户决定。

### 3.5 上传文件需求配置

WebUI 后端在启动时加载部署包自带的 `build-types.yml`，该配置文件声明当前 Builder 类型所需的输入文件：

| 字段     | 说明                              |
| ------ | ------------------------------- |
| 构建类型名称 | 如"意图识别 Agent 构建"                |
| 文件名称   | 如"意图清单"                         |
| 格式说明   | 如"JSON 格式，定义意图类别和示例"            |
| 模版路径   | 模版文件的相对路径，供用户下载                 |
| 目标目录   | 上传后写入的工作区相对目录，如 `requirements/` |

不同 Builder 独立部署时携带各自的 `build-types.yml` 与模版文件，WebUI 代码不变。
用户进入页面后即可看到需要准备哪些文件，并在对话前完成上传。

模版文件放置在 `build-types.yml` 同级的 `templates/` 目录中，由部署方在部署前准备并打包。WebUI 启动时校验 `build-types.yml` 引用的模版文件全部存在。

用户新建会话后，WebUI 在聊天区展示构建引导卡片，内容来自 `build-types.yml`：

- 构建类型名称与用途说明；
- 所需文件清单（文件名称、用途、格式、必需或可选、模版下载链接）；
- 操作引导（下载模版→上传文件→输入需求并提交）。

引导卡片是 WebUI 本地渲染，不参与 Orchestrator SSE 事件流。用户提交首条消息后引导卡片保留在对话历史中不删除。

### 3.6 流式展示与任务控制

WebUI 复用 Runtime 约定的公共语义，不建立平行事件协议：

| 语义    | WebUI 行为                          |
| ----- | --------------------------------- |
| 消息    | 按到达顺序展示文本增量和业务结果                  |
| 进度    | 展示当前运行 Agent、当前阶段与进度信息            |
| 反问    | 展示材料补充、确认或选择请求，并允许用户在原 Session 回复 |
| 状态    | 区分运行、等待输入、完成、失败和取消                |
| 文件或数据 | 展示用途、工作区相对路径和可用操作                 |
| 错误    | 展示脱敏摘要及可执行处理建议                    |

未知事件或数据类型必须安全降级显示，不得因前端版本较旧而丢失整个流。

任务控制语义：

- 取消表示 Orchestrator 终止本轮工作并向仍在运行的 A2A Task 传播协议取消；
- 浏览器断开 SSE 只表示传输中断，不等同于用户主动取消；
- 不提供暂停和继续能力。

### 3.7 异常与安全

- Orchestrator 不可用时，WebUI 保留用户输入并返回可重试错误，不伪造业务结果；
- SSE 中断时显示连接状态；继续读取或重新提交策略由 L2 定义；
- 文件上传失败、文件越界、目标不存在和权限不足必须返回可操作且不泄露路径的错误；
- 页面、普通日志和下载响应不得包含凭据、Authorization Header、完整提示词、模型内部推理、
  服务端绝对路径或未脱敏敏感内容；
- WebUI 后端只记录完成用户会话和问题定位所需的脱敏信息，不复制生产环境的大体量运行日志。

## 4. 模块依赖

| 关联模块                      | 依赖关系                                                                                          | 通信方式              |
| ------------------------- | --------------------------------------------------------------------------------------------- | ----------------- |
| Runtime L1 / Builder 公共契约 | 装配、部署与 Workspace Context 约定见 Runtime L1；消息、流式和取消见 Builder Agent 行为契约；会话关联见 Builder Session 契约 | 架构依赖              |
| Intent Agent Orchestrator | 接收当前输入和工作区上下文，返回统一事件并控制四个专业 Agent                                                             | AgentApp HTTP/SSE |
| WebUI 用户会话存储              | 保存 Builder Session、用户可见消息和工作区映射                                                               | 单机持久化存储           |
| Session Workspace         | 保存当前会话的输入、中间文件、最终 Agent 和报告                                                                   | 本地文件系统            |
| Runtime YAML 配置           | 提供 WebUI 监听地址、Orchestrator 地址、状态目录和共享工作区根目录                                                   | 部署配置              |
| 构建类型文件需求配置                | 提供 `build-types.yml` 与模版文件，声明所需上传文件清单                                                         | 部署配置              |

WebUI 不依赖四个专业 Agent 的业务 API、服务地址、内部状态或 A2A 协议细节。

## 5. 对外接口

L1 只定义 WebUI 后端需要提供的能力，不固定 URL、DTO、数据库表或事件 JSON：

| 能力                 | L1 语义                                                        |
| ------------------ | ------------------------------------------------------------ |
| Builder Session 管理 | 创建、列出、查看用户可见历史，并分别处理会话记录和工作区删除                               |
| 提交当前输入             | 将自然语言、其中引用的工作区相对路径和 Builder Session 传给 Orchestrator，持续返回统一事件 |
| 任务控制               | 向 Orchestrator 提交取消意图，并展示确认后的状态                              |
| 文件上传与管理            | 在当前 Session 工作区内上传、浏览、下载和明确删除文件                              |
| 文件需求配置             | 加载 `build-types.yml`，向前端提供当前 Builder 类型所需文件清单与模版下载           |

WebUI 后端调用 Orchestrator 时复用 AgentApp 已提供的会话式能力；精确 HTTP 路径、请求字段、
工作区相对路径的消息映射、SSE 序列化和错误码由 L2 确定。

## 6. 其他说明

### 6.1 与 Runtime 契约的对齐

- [Runtime L1](../runtime/L1-architecture.md) 是装配、部署与 Workspace Context 语义的权威
  来源；[Builder Agent 行为契约](../../../../base/docs/architecture/contracts/agent-behavior.md) 规定消息、流式和取消语义；
  [Builder Session 契约](../../../../base/docs/architecture/contracts/builder-session.md) 规定 Builder Session 与各 Agent
  Session 的关联；WebUI L1 只描述页面与后端职责；
- 部署配置统一采用 YAML，不在 WebUI L1 中声明不存在的 Runtime 环境变量；
- WebUI 后端而非浏览器创建 Builder Session 和本地工作区；
- Session Workspace 替代全局上传目录和全局项目文件树；
- WebUI 只调用 Orchestrator，Orchestrator 通过 A2A 编排四个专业 Agent；
- WebUI 提供文件操作，但文件的保留和删除由用户决定。
