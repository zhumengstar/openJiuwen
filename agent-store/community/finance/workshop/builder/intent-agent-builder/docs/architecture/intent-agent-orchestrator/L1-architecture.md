# Intent Agent Orchestrator L1 架构

> 状态：Proposed / Architecture Review Draft
>
> 目标版本：IntentAgent Builder 0.1.1
>
> 来源：内部议题 Orchestrator Issue #2（链接不入库）
> （当前 `status/new-issue`，待接受后本 L1 方可进入 Feature 拆分）
>
> 本文以旧仓 `feature/intent-agent-orchestrator` 分支的 L1 草案为基础，按已接受的
> Builder 公共契约对齐重写：材料改为工作区相对引用、会话标识对齐 Builder Session 契约、
> 暂停/取消改为 A2A 原生 Task 与断连语义。

## 1. 模块功能

Intent Agent Orchestrator 是负责构建 Intent Agent 的编排 Agent，具备以下能力：

- 接收并理解用户 query；
- 管理 Builder Session 关联的编排上下文；
- 根据目标、材料和执行结果动态决策下一步；
- 通过 A2A 调用 Intent Ingestion、Data Factory、Intent Agent Developer、Evaluation 四个专业
  Agent 并编排其执行；
- 请求 Builder 待测 Agent 运行控制拉起待测实例，并把稳定网络入口转交 Evaluation；
- 汇总专业 Agent 的结果并回复用户。

本模块不负责：

- 实现四个专业 Agent 的领域逻辑；
- 管理待测实例的进程生命周期（Builder 待测 Agent 运行控制负责）；
- 创建或删除 Builder Session 与本地工作区（WebUI 后端负责）；
- 把协作过程实现成固定状态机。

## 2. 输入输出

### 2.1 输入

| 输入 | 是否必需 | 说明 |
| --- | --- | --- |
| 用户 query | 必需 | 构建目标、当前要求、补充说明或对 Orchestrator 反问的回答 |
| Builder Session | 必需 | 由 WebUI 后端创建并传递的 `session_id`；AgentApp 会话式调用中
`conversation_id = builder_session_id`；Orchestrator 调用专业 Agent 时 A2A `contextId`
关联同一个 `session_id` |
| Workspace Context | 必需 | 当前 Session 的可信工作区上下文（经 Runtime FEAT-002 注入适配层传递）；
Orchestrator 不自行指定工作区根目录 |
| 材料 | 按需 | 当前工作区的相对路径、HTTP/HTTPS URL 或 A2A File/Data Part |
| 验收目标 | 按需 | Evaluation Agent 判断构建结果是否达标的依据 |

用户可以在首次 query 中提交完整目标和材料，也可以在同一 Builder Session 的后续 query 中
补充。Orchestrator 从 Agent Session 中恢复已有信息，不要求用户重复提交。

#### 2.1.1 材料约束

- 材料只接受工作区相对路径、URL 或 File/Data Part；公共消息中不得出现服务端绝对路径、
  Checkpointer Key 或 `{operation, payload}` 等 RPC 信封；
- Orchestrator 按目标 Agent 的输入契约转交材料引用，不复制材料内容到公共消息正文；
- 大对象通过相对路径或 Part 引用传递，不嵌入消息正文。

### 2.2 输出

Orchestrator 对外输出 Agent 消息：

| 输出 | 说明 |
| --- | --- |
| Agent 回复 | 对用户 query 的直接回答、当前判断或下一步说明 |
| 过程消息 | 流式调用时返回当前调用的专业 Agent、实际进度和有效进展 |
| 补充输入请求 | 说明缺少的材料、需要用户确认的问题及原因（反问） |
| 最终结果 | 达标的 Intent Agent 产物，或未达标、暂停、失败时的当前结果和原因 |

流式与非流式调用使用同一套编排逻辑，最终消息必须表达相同的本轮结论。产物位置一律以
工作区相对路径返回。

## 3. 模块设计

### 3.1 总体架构

```mermaid
flowchart LR
    USER["用户 / WebUI"] -->|"会话式调用"| RUNTIME["agent-runtime\nAgentApp"]
    RUNTIME -->|"invoke / stream"| ENTRY

    subgraph ORCHESTRATOR["Intent Agent Orchestrator"]
        direction TB
        ENTRY["Agent 执行入口"] --> SESSION["会话管理"]
        SESSION --> CONTEXT["上下文管理"]
        CONTEXT --> DECISION["理解、决策与编排"]
        DECISION --> COMMUNICATION["Agent 通信"]
        DECISION --> RESPONSE["回复生成"]
        DECISION --> CONTEXT
    end

    COMMUNICATION <-->|"A2A"| INGESTION["Intent Ingestion Agent"]
    COMMUNICATION <-->|"A2A"| DATA["Data Factory Agent"]
    COMMUNICATION <-->|"A2A"| DEVELOPER["Intent Agent Developer"]
    COMMUNICATION <-->|"A2A"| EVALUATION["Evaluation Agent"]
    DECISION -->|"受信拉起请求"| RUNNER["Builder 待测 Agent 运行控制"]
    RESPONSE --> RUNTIME
```

`AgentApp` 负责将外部请求适配为 Agent 调用。会话、上下文、编排决策和专业 Agent 通信
均由 Orchestrator Agent 自身负责。

### 3.2 内部组成

| 组成 | 职责 |
| --- | --- |
| Agent 执行入口 | 接收 `invoke`、`stream` 和取消信号，校验 query 与材料引用，并将请求交给对应会话 |
| 会话管理 | 创建、装载、隔离和保存 Agent Session，维护运行、等待输入和已取消状态 |
| 上下文管理 | 组装本轮推理上下文，控制上下文长度，并将新增信息写回 Session |
| 理解、决策与编排 | 理解用户目标，根据当前上下文选择下一位专业 Agent 或直接回复用户 |
| Agent 通信 | 通过 A2A 向指定专业 Agent 发送请求并接收结果；请求运行控制拉起待测实例 |
| 回复生成 | 将编排结果转换为面向用户的流式或非流式 Agent 消息 |

### 3.3 会话与上下文管理

Orchestrator 的 Agent Session 以 Builder `session_id` 关联（`conversation_id` 与其同值）。
每个 Session 保存：

- 会话状态：运行中、等待用户输入或已取消；
- 用户目标、验收目标和必要的对话历史；
- 已提供材料的工作区相对引用、四个专业 Agent 的有效结果引用，以及恢复动态工作流
  所需的少量有界结构化结果摘要；
- 当前步骤、下一步候选 Agent 和停止位置；
- Evaluation 归因、修正预算（系统默认值与用户覆盖值）与已用轮次、最佳候选产物引用、
  待用户回答的问题。

每次 query 进入时，会话管理先创建或装载 Agent Session；上下文管理再合并用户最新 query、
必要的历史消息、已有材料和专业 Agent 结果，形成工作上下文。本轮执行过程中持续更新
工作上下文，并在本轮结束、等待输入或取消时写回 Session。

Session State 只保存小型结构化状态和工作区相对路径，不保存完整测试集、产物包、大体量
日志或服务端绝对路径。长对话保留最近消息，并将较早但仍有效的信息压缩为摘要。上下文裁剪
不得丢失用户目标、验收目标、当前步骤、待回答问题和有效材料引用。不同 Builder Session 的
上下文必须隔离。服务重启后从持久化 Checkpointer 恢复；恢复失败返回明确错误，不得静默
创建空上下文。

专业 Agent 的结构化结果摘要只用于衔接后续用户轮次，不替代工作区中的正式产物；实现必须
限制条数和单条大小，并剔除原始 Query 等非必要内容。旧 Session 未包含该字段时按空列表
恢复，不需要迁移或重写既有 Checkpoint。

### 3.4 专业 Agent 通信与动态编排

Orchestrator 通过 A2A 与四个专业 Agent 点对点通信：

| 专业 Agent | Orchestrator 调用目的 |
| --- | --- |
| Intent Ingestion Agent | 校验 Intent 层级与语义冲突，取得标准 Intent 清单 |
| Data Factory Agent | 合成、质检和整理构建或测试所需数据 |
| Intent Agent Developer | 生成、组装或调整 Intent Agent |
| Evaluation Agent | 测试 Intent Agent，判断是否达标并输出问题归因 |

每次调用传递明确的工作目标、材料的工作区相对引用、会话关联标识和输出要求；一个
Evaluation Run 使用独立的 A2A `taskId`。专业 Agent 只返回自身领域的结果或补充输入请求，
不决定整个构建流程的下一步。

编排决策以结构化的下一步动作输出（参考 Scheduling Builder 的 `NextAction` 枚举模式：
继续调用指定专业 Agent、请求运行控制拉起待测实例、反问用户、结束本轮），不实现为固定
状态机。常见完整路径为"Intent Ingestion → Data Factory → Intent Agent Developer →
Evaluation"，但不是固定流水线。Orchestrator 必须支持：

- 根据用户已有材料从任意专业 Agent 开始；
- 根据专业 Agent 返回结果跳过、重试或重新选择下一步；
- Evaluation 归因后重新调用 Intent Ingestion、Data Factory 或 Intent Agent Developer；
- 评测前请求运行控制拉起待测实例，取得健康入口后转交 Evaluation；
- 材料不足或需要业务判断时先反问用户，收到同一会话的后续 query 后继续。

修正闭环的预算语义：

- 修正次数使用系统默认预算，用户可以在任务开始时覆盖；
- 评测达标立即结束，返回达标产物与评估报告；
- 预算耗尽时结束并明确返回未达标状态、当前最佳候选产物和评估报告，不得继续修正，
  也不得把未达标伪装为技术失败或成功。

### 3.5 取消与暂停处理

取消与暂停复用 A2A 与 AgentApp 的既有语义，不定义 `pause` 等自定义 RPC 操作：

1. 调用方经 A2A 原生 Task 取消能力取消任务，或会话式调用客户端断开触发取消信号；
2. Orchestrator 停止派发新的专业 Agent 请求；
3. 使用 A2A 原生 Task 取消仍在运行的下游 Task，并向待测 Agent 运行控制通知停止本次
   Run 的实例；
4. 保存当前步骤、已有结果和待执行步骤；
5. 收到同一 Builder Session 的后续 query 后恢复上下文，并根据用户最新指令继续或
   重新规划。

取消停止执行，但不自动删除已写入的工作区文件和 Agent Session。

## 4. 模块依赖

| 依赖 | 关系 |
| --- | --- |
| agent-runtime `v0.1.0` | 部署 Orchestrator Agent，提供 `/query`、健康检查和取消信号 |
| agent-core `v0.1.16` | 提供 Agent Session、Checkpoint、流式事件以及 A2A 客户端和服务端 |
| Runtime（装配与上下文注入） | 统一部署配置装配（FEAT-001）与可信 Builder Context 注入（FEAT-002） |
| Builder 待测 Agent 运行控制 | 按受信请求校验并拉起待测实例，返回稳定网络入口（Runtime FEAT-003） |
| Intent Ingestion Agent | 提供 Intent 校验结果和标准 Intent 清单 |
| Data Factory Agent | 提供数据集及相关检查结果 |
| Intent Agent Developer | 提供生成、组装或调整后的 Intent Agent 产物 |
| Evaluation Agent | 提供测试结果、验收结论和问题归因 |

四个专业 Agent 彼此独立，不直接传递编排状态或调用彼此。Orchestrator 负责选择调用对象，
并将上一位 Agent 的有效结果转换为下一位 Agent 所需的输入。

## 5. 对外接口

Intent Agent Orchestrator 的服务入口由 agent-runtime 提供。L1 只定义以下能力：

| 接口能力 | 形式 | 功能 |
| --- | --- | --- |
| 会话式调用 | AgentApp `/query`（SSE） | 发送新问题、材料引用或对反问的回答；流式返回过程消息和最终消息 |
| 会话重置 | AgentApp `/reset_conversation` | 只清理 Orchestrator 对应 Session 的内部上下文，不删除工作区 |
| 健康检查 | AgentApp `/health` | 表示进程和必要持久化依赖是否可用 |
| 取消 | AgentApp 断连 / A2A 原生 Task 取消 | 停止当前编排并保存可恢复上下文 |

非流式和流式调用共用同一个 Orchestrator、Session 和编排过程。本模块不对外提供任务 CRUD、
产物 CRUD、订阅管理或工作流管理接口；不新增 `/invoke`、`/pause` 等自定义 HTTP 路径。
调用方通过 query 继续会话和获取结果。

## 6. 架构约束

- 会话管理和上下文管理属于 Orchestrator Agent，不由 `AgentApp` 或专业 Agent 代管；
- 取消后不得继续派发新的专业 Agent 请求；
- 专业 Agent 返回材料不完整时，Orchestrator 不得将其视为成功结果；
- Evaluation Agent 只负责测试和归因，不直接修改 Intent Agent；Orchestrator 不重新计算
  评测结论；
- Orchestrator 负责编排和材料传递，不实现四个专业 Agent 的领域逻辑；
- 公共消息不含服务端绝对路径、凭据或 `{operation, payload}` 信封；材料以工作区相对路径、
  URL 或 File/Data Part 传递；
- 流式连接断开时，应通知当前执行停止，避免继续无人接收的编排；
- 反问由 Orchestrator 转达用户，专业 Agent 不直接联系用户。

## 7. 下钻文档

- [IntentAgent Builder L0 架构](../L0-architecture.md)
- [公共 Runtime L1](../../../../base/docs/architecture/runtime/L1-architecture.md)
- [Builder Agent 行为契约](../../../../base/docs/architecture/contracts/agent-behavior.md)
- [Builder Session 契约](../../../../base/docs/architecture/contracts/builder-session.md)
- [Evaluation Agent L1 架构](../evaluation-agent/L1-architecture.md)
- Intent Agent Orchestrator L2 架构（待补充）
