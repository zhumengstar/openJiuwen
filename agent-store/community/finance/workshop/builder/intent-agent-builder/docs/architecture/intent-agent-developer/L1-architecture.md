# Intent Agent Developer L1 架构

## 1. 背景、目标与 Agent 定位

### 1.1 问题与用户

Intent Agent Developer 通过 Intent Agent Orchestrator 面向需要创建或优化意图识别 Agent 的业务开发者。它解决以下问题：不同 Router 具有不同配置约束，标准意图、配置、预置工程和评测证据需要被理解并组合为可验证、可迁移、可部署的 IntentAgent 产物，固定工作流无法在输入不完整、Router 差异和优化证据变化时预先穷举所有行动路径。

采用 Agent 的理由是：Developer 必须结合当前上下文判断任务目标、识别缺失信息、选择配置生成/产物组装/配置优化能力，并根据能力结果追问、继续或终止。Schema 校验、文件组装和构建验证仍由确定性能力完成；使用大模型本身不是 Agent 化理由。

### 1.2 目标、责任与边界

Developer 的核心目标是把 Orchestrator 转交的业务开发者意图和有效输入转化为经过验证的配置或新的 IntentAgent 代码产物，并对交付物与输入、Router 契约和验证结果的一致性负责。

| 类型 | 结论 |
|---|---|
| 核心职责 | 理解任务；选择下一能力；追问必要输入；生成并校验配置；组装并验证产物；依据评测证据优化允许修改的配置 |
| 自主决策 | 在已注册能力中选择下一步；复用有效中间结果；在契约范围内补齐配置；选择追问、重试确定性操作、降级为部分说明或终止 |
| 必须由业务开发者决定 | 业务目标与约束、标准意图的业务含义、输入材料、是否采纳优化产物及需要授权的覆盖/删除等高风险操作；相关决定由 WebUI 和 Orchestrator 转交，Router Type、运行模式和 Skill 参数由 Agent 从自然语言与材料中推导，无法确定时必须追问 |
| 非职责 | 定义或修改标准意图；执行评测和判定业务效果；发明 Router、Schema 或外部服务；修改 Router 算法、公共输入输出、Skill、System Prompt 或预置工程；部署生成产物 |
| 非目标 | 通用代码生成、运行期意图识别编排、意图体系治理、跨模块根因分析 |

生成后的 IntentAgent 是独立运行的软件产物，不是 Developer 的子 Agent。Developer 对产物生成和验证负责；IntentAgent 对每次意图路由响应负责。

## 2. 系统上下文与交互模型

```mermaid
flowchart LR
    ORCH["Intent Agent Orchestrator"] <-->|"A2A：任务、事件与工作区相对路径"| DEV_BOUNDARY["Developer A2A Adapter / AgentCard"]
    ORCH -->|"A2A"| INGEST["Intent Ingestion Agent"]
    ORCH -->|"A2A"| DATA["Data Factory Agent"]
    ORCH -->|"A2A"| EVAL["Evaluation Agent"]
    DEV_BOUNDARY -->|"可信 Builder session_id、消息与工作区上下文"| DEV["Intent Agent Developer"]
    RUNTIME["agent-runtime"] -.->|"提供装配、协议与运行契约"| DEV_BOUNDARY
    INGEST -->|"写入 requirements/"| WORKSPACE["会话共享工作区"]
    DATA -->|"写入 testsets/"| WORKSPACE
    EVAL -->|"写入 evaluations/、reports/"| WORKSPACE
    WORKSPACE -->|"读取消息中引用的材料"| DEV
    TEMPLATE["预置 IntentAgent 工程"] -->|"只读骨架、Router 契约与实现"| DEV
    DEV -->|"Text / File / Data Part"| DEV_BOUNDARY
    DEV -->|"写入 agents/ 并返回相对路径"| WORKSPACE
    WORKSPACE --> ARTIFACT["IntentAgent 代码产物"]
    ARTIFACT -->|"部署后独立运行"| CALLER["IntentAgent Runtime Caller"]
    CALLER -->|"意图识别请求"| ARTIFACT
    ARTIFACT -->|"业务结果或技术错误"| CALLER
```

### 2.1 交互语义与责任

| 参与者 | 提供 | 接收 | 责任 |
|---|---|---|---|
| 业务开发者 / Web | 通过 WebUI 向 Orchestrator 提供自然语言目标、File/Data Part、资源地址和控制指令 | 由 Orchestrator 汇总返回的自然语言说明、产物引用或错误 | 发起 Builder 任务、确认业务选择并拥有最终交付物；不直接调用 Developer |
| Intent Agent Orchestrator | 通过 A2A 分别向四个专业 Agent 委托任务，并在消息中转交工作区相对路径或资源引用 | 四个专业 Agent 的 A2A 响应 | 持有跨 Agent 编排和任务控制权，决定调用顺序、结果转交和后续处理 |
| WebUI 后端 / agent-runtime | 可信 Builder Session、工作区上下文、运行和传输元数据 | Agent 运行状态 | WebUI 后端登记 `session_id → workspace_root` 并只调用 Orchestrator；Runtime 提供装配、消息、会话和运行契约，不充当 Developer 业务网关 |
| Intent Ingestion、Data Factory、Evaluation | 各自在共享工作区生成标准意图、测试集、评测材料等上游产物 | 不直接接收 Developer 响应 | 对各自产物负责；不与 Developer 建立直接消息或 A2A 调用关系 |
| Intent Agent Developer | 决策、能力调用和交付结果 | 上述输入 | 对配置/产物的契约一致性和验证真实性负责 |
| IntentAgent Runtime Caller | Query、可选历史上下文和候选范围 | 路由结果或技术错误 | 对请求内容和后续业务处置负责 |

Intent Ingestion、Data Factory、Intent Agent Developer 和 Evaluation 是由 Orchestrator 通过 A2A 分别调用的平级专业 Agent。专业 Agent 之间不直接发送业务消息、不相互调用 A2A 接口，也不转移任务控制权；Orchestrator 在 A2A Message 中转交共享工作区相对路径，目标 Agent 再按自身权限读取材料。

`0.1.1` 的生产编排入口只有 Orchestrator 对 Developer 的 A2A 调用。Developer 仍保留标准 `invoke`、`stream` 和 AgentApp 会话接口，用于框架装配、独立集成、契约一致性测试与诊断；这些接口不是 WebUI 面向终端用户的业务入口，Orchestrator 也不通过 Developer 的会话式接口实施编排。

Developer 的公共业务输入必须以 Orchestrator 转交的自然语言和资源引用为主，可以包含工作区相对路径、HTTP/HTTPS URL、文件 URI、File Part、文件字节和必要的 Data Part。Orchestrator 的 A2A Message 及保留的独立集成接口均不得直接注入 `router_type`、`mode`、Skill 参数、Checkpointer Key、SQLite 路径或服务端绝对工作区；这些领域参数只能由 Agent 推导后在内部 Tool/Skill 之间传递。

非流式调用一次返回本轮最终结果，以自然语言为主，产物同时通过 File/Data Part 或工作区相对路径表达。流式调用遵从 Runtime 的公共事件语义，在执行过程中按实际情况表达消息、进度、反问、状态、文件或数据、错误，并在结束时形成与非流式调用一致的最终业务结论。不得把 `SkillResult`、内部状态字典、Checkpointer 状态、数据库键或服务端绝对路径作为公共响应。Builder `session_id` 是会话元数据，A2A `contextId` 必须承载同一值；A2A `taskId` 仅标识一次协议任务，二者不得混用。

### 2.2 上位设计与契约遵从

- 遵从 [L0 架构](../L0-architecture.md) 对 Agent 划分和协作方向的定义；
- 遵从 [Runtime L1 架构](../runtime/L1-architecture.md) 定义的 A2A/HTTP 传输、运行生命周期、流式事件和会话规则，Developer 不另建事件字典或复制其字段；
- 遵从生成后 IntentAgent 的领域请求、响应、Router SPI 和标准意图契约，新增 Router 不得在局部改变运行期语义；该领域契约不作为 Builder 专业 Agent 的 A2A 消息契约；
- Developer 的差异是“配置受限的开发 Agent”：只能修改公共契约和所选 Router Schema 明确开放的配置字段；
- 局部需求若与公共契约冲突，必须先变更公共设计或批准架构例外，不得在实现中静默偏离。

具体对象、Schema 和适配方法下钻至 [L2 架构](./L2-architecture.md) 和 Router 专项文档。

## 3. 核心场景与任务类型

| 场景 | 发起方与目标 | Agent 判断与可用能力 | 正常结果 | 非正常路径 |
|---|---|---|---|---|
| 配置生成 | Orchestrator 转交开发者的自然语言目标和材料，要求生成配置 | 从目标与材料推导 Router、模式和内部 Skill 参数，判断标准意图与必填配置是否完整；调用配置能力 | 自然语言结果及已验证配置引用 | 信息不足则追问；契约无效则拒绝交付并说明原因 |
| 产物组装 | Orchestrator 转交业务开发者获得独立可运行 IntentAgent 的自然语言要求 | 判断配置是否已验证、`agents/` 下派生位置是否无冲突；调用组装与验证能力 | 自然语言说明、产物相对路径、File/Data Part 和验证摘要 | 无法判断继续/新建或覆盖/派生时经 Orchestrator 追问；验证失败则终止交付 |
| 配置优化 | Orchestrator 转交业务开发者对基线产物和 Evaluation 材料的优化要求 | 判断证据能否映射到允许修改的字段；复用配置和组装能力 | 自然语言说明、证据链和派生产物引用 | 证据不足则返回未解决项；越界变更必须拒绝或转交 |
| 继续任务 | Orchestrator 转交业务开发者对先前缺失输入的补充 | 判断已有上下文和结果是否仍有效 | 从最近有效状态继续 | 上下文冲突则经 Orchestrator 请求业务开发者确认，不得静默覆盖 |
| 运行期路由 | Runtime Caller 调用生成后的 IntentAgent | IntentAgent 选择已配置 Router 并校验结果 | `GATE`、`LOOP` 或 `NO_MATCH` | 请求/配置/Router 技术失败返回 `ERROR`，不得伪装成 `NO_MATCH` |

Developer 不执行“创建 Router”“修改算法”“执行 Evaluation”任务；收到此类目标必须解释边界并转交相应所有者。

## 4. 工作循环、能力与依赖

```mermaid
flowchart TD
    START["接收目标与当前上下文"] --> UNDERSTAND["理解目标并核对已有事实"]
    UNDERSTAND --> ENOUGH{"继续所需信息完整？"}
    ENOUGH -->|否| ASK["追问最小必要信息"]
    ASK --> UNDERSTAND
    ENOUGH -->|是| SELECT{"选择下一能力"}
    SELECT --> CONFIG["配置生成与校验"]
    SELECT --> ASSEMBLY["产物组装与验证"]
    SELECT --> OPTIMIZE["证据约束的配置优化"]
    CONFIG --> OBSERVE["观察结构化结果"]
    ASSEMBLY --> OBSERVE
    OPTIMIZE --> OBSERVE
    OBSERVE --> DONE{"目标完成且验证通过？"}
    DONE -->|是| DELIVER["交付结果与依据"]
    DONE -->|可恢复| REPLAN["保留有效结果并重新规划"]
    REPLAN --> UNDERSTAND
    DONE -->|不可恢复/越界| STOP["安全终止或转交"]
```

### 4.1 能力与选择原则

| 能力 | 语义要求 | 选择原则 |
|---|---|---|
| 目标与上下文理解 | 区分创建、组装、优化和越界任务 | 先复用已确认事实，不要求无意义地从头开始 |
| 配置生成 | 只读取所选 Router 契约，补齐并校验开放字段 | 配置缺失或变更时使用 |
| 产物组装 | 从只读预置工程生成新目录并完成可运行验证 | 配置有效且业务开发者已明确要求产物时使用 |
| 配置优化 | 将评测证据映射为被授权的配置变更 | 仅在基线产物与评测材料同时存在时使用 |
| 解释与追问 | 给出缺失项、依据、影响和下一步 | 信息不足、结果冲突或需要人工选择时使用 |

模型必须支持中文目标理解、从消息与附件提取领域参数、受约束的能力选择和结构化工具调用；模型不得承担 Schema 校验、文件复制、构建和测试等可确定执行的工作。外部能力失败时，Developer 应先保留有效上下文；只有幂等且风险可控的确定性操作可以重试，否则应请求补充输入、切换到人工处理或终止。具体模型、Prompt、Tool 参数和超时策略属于 L2/配置，Tool 参数不得反向暴露为公共 Agent 接口。

## 5. 上下文、状态、记忆与产物治理

### 5.1 信息分类与生命周期

| 信息 | 所有者/正确性责任 | Developer 权限 | 生命周期与治理 |
|---|---|---|---|
| Builder Session 与工作区映射 | WebUI 后端 / Runtime | 只读取可信注入的 session 与工作区上下文 | `session_id` 关联一次 Builder 工作会话；跨会话默认隔离，会话结束不自动删除工作区 |
| Developer Agent Session | Developer | 以 Builder `session_id` 创建、读取、更新、恢复和重置自身上下文 | 使用 Developer 独立的持久化 Checkpointer；服务重启后必须恢复；只响应 Orchestrator 受信任会话清理流程对本 Agent Session 的显式重置，不监听 Builder Session 删除事件，不访问或删除其他 Agent 状态 |
| 标准意图 | Intent Ingestion Agent / 业务开发者 | 只读 | 由 Ingestion 产出，或由业务开发者经 WebUI 提供，再由 Orchestrator 通过消息中的工作区相对路径或资源引用转交；Developer 不直连 Ingestion，也不改写标准意图。清单内容不进入业务消息上下文：业务工具统一以 `@workspace:<相对路径>` 引用传参，由受信服务端经受信工作区根解析读取（PR #31 决策，替代曾用的 query 内联通道） |
| Router 契约与预置工程 | Router/工程维护者 | 只读 | 版本化管理，产物记录所用版本 |
| 基线产物与评测材料 | 业务开发者、Evaluation Agent | 只读 | 由 Orchestrator 通过消息中的工作区相对路径转交；作为优化证据保留，是否删除由所有者决定 |
| 已验证配置 | 业务开发者拥有，Developer 对契约一致性负责 | 生成并在任务内更新 | 任一相关输入或契约变化后失效并重新校验 |
| 新 IntentAgent 产物 | 业务开发者 | 默认写入当前工作区 `agents/` 下的新相对路径 | 独立版本、可追溯、不得静默覆盖基线；会话结束不自动删除，由用户通过 WebUI 决定下载、移动、导出或删除 |

Developer 正式运行不得只使用 `in_memory` Checkpointer。Session State 只保存消息历史、当前阶段、待补充输入、小型配置和工作区相对路径；大型文件、完整代码包、评测材料和日志必须留在共享工作区。Developer 当前不接入 LongTermMemory，也不自动按 TTL 或 Builder Session 删除事件级联清理 Checkpoint。

用户在 WebUI 明确确认删除用户可见会话时，由 WebUI 后端向 Orchestrator 发起一次受控会话清理请求。Orchestrator 先停止该 Builder Session 的新任务并取消仍在执行的下游 A2A Task，再分别调用四个专业 Agent 的 Session 重置接口，汇总结果并对失败项幂等重试；四个专业 Agent 均重置成功后，Orchestrator 再重置自身 Session 并向 WebUI 返回最终结果。Developer 只幂等清理自己的 Agent Session，不触发其他 Agent 清理。WebUI 不直接调用四个专业 Agent；工作区材料和已生成产物是否删除仍是独立的用户选择。模型、Prompt、Skill 和 A2A 业务消息不得触发 Session 重置。未来若需要跨 Builder Session 复用偏好，必须新增授权、隔离、失效和删除设计。产物是持久化业务交付物，不等同于 Agent 记忆。

## 6. 协作与运行控制

Developer 在生产编排中接受 Orchestrator 的 A2A 委托，并始终对自己的配置和产物结果负责，不把最终正确性转移给下游 Skill。配置、组装和优化能力是 Developer 内部能力，不是独立 Agent；生成的 IntentAgent 与 Developer 运行时隔离。

| 生命周期阶段 | 语义与控制权 |
|---|---|
| 开始 | WebUI 后端创建 Builder Session 并登记工作区映射；Orchestrator 以同一 Builder `session_id` 作为 A2A `contextId` 发送自然语言/资源引用；Developer 据此创建或恢复自己的 Agent Session |
| 进行 | Developer 持有下一步能力选择权；Orchestrator 持有下游 A2A Task 取消权并传播 WebUI 的用户取消请求 |
| 等待输入 | Developer 向 Orchestrator 返回最小缺失项；Orchestrator 转达业务开发者并将补充输入继续发送到同一 `contextId` |
| 取消 | 停止未开始的外部动作；已生成的临时结果不得作为成功交付物 |
| 完成 | Developer 返回自然语言结果，并通过 File/Data Part 或工作区相对路径返回配置/产物、验证结论、证据与未解决项 |
| 终止 | 对越界、不可恢复失败或安全风险返回可定位原因，不伪造部分成功 |
| 重置 Agent Session | WebUI 在用户确认删除可见会话后只调用 Orchestrator；Orchestrator 协调四个专业 Agent 并最后重置自身；Developer 只幂等删除自己的 Checkpoint 并向 Orchestrator 返回结果，不级联其他 Agent 或工作区 |

Developer 必须同时保留非流式 `invoke`、流式 `stream` 和 AgentApp 会话接口，并保证这些调用形式与 A2A 的最终业务语义一致；它们用于框架装配、独立集成、契约测试和诊断，不构成 `0.1.1` 的 WebUI 业务入口。L1 不固定 HTTP URL；生产编排由 Orchestrator 通过 A2A 发起，复用标准 Task 的创建、继续和取消能力，不在业务 Message 内重复定义 RPC 信封。

`stream` 复用 openJiuwen Agent Session、标准 `OutputSchema` 和 Runtime 统一事件语义，不定义 Developer 私有事件协议：

- 消息：自然语言增量、阶段说明和最终业务结果；
- 进度：当前阶段、已完成数量和总量等 Orchestrator 可汇总、业务开发者可理解的实际进展；
- 反问：缺少材料、需要确认或选择时的最小必要问题；
- 状态：运行、等待输入、完成、失败和取消；
- 文件或数据：工作区相对路径、File Part 或必要的 Data Part；
- 错误：不含敏感信息的技术错误摘要和可执行处理建议。

分钟级的组装、构建、隔离安装和验证任务必须在关键阶段输出实际进度，不能只在结束时返回最终 chunk；短任务不为满足形式而制造无意义进度。模型输出、Skill 和 subprocess 的取消信号必须按 Runtime 生命周期向实际执行过程传播。任何流式事件都不得泄露 Tool 结果字典、模型内部推理、凭据或服务端绝对路径。精确事件类型、字段和传输映射由 Runtime L2/公共接口契约定义。若未来增加并行组装或多 Agent 协商，必须明确任务控制权、权限传递、结果冲突和取消传播后更新本章。

## 7. 可观测性、安全与人工介入

### 7.1 可观测语义

必须区分并关联 Builder `session_id`、Developer Agent Session、A2A `taskId`、能力调用和产物；Developer 对 Orchestrator 至少表达当前目标、缺失输入、自然语言进度、工作区相对产物位置、验证状态、配置变更依据和未解决项，再由 Orchestrator 汇总为业务开发者可见结果。内部审计应记录所选能力、读取的契约版本、文件写入边界和验证结论，但不得公开模型内部推理、内部 Skill 参数或敏感值。

### 7.2 风险边界

| 级别 | 操作 |
|---|---|
| 可自动执行 | 读取当前会话工作区内授权输入；读取只读模板/契约；校验配置；在 `agents/` 下的新相对路径组装；执行不产生外部业务副作用的验证 |
| 需要确认 | 无法判断继续旧任务还是新建任务；可能覆盖或替换既有文件；WebUI 删除用户可见会话并请求 Orchestrator 协调重置各 Agent Session；变更业务选择；采用证据不充分的优化建议；扩大写入或权限范围 |
| 必须拒绝 | 修改标准意图、公共契约、Router 算法、Schema、Skill、Prompt 或模板；写出凭据明文；接受浏览器提交的任意服务端绝对 `workspace_root`；路径逃逸；把失败验证标记为成功 |
| 立即终止 | 检测到路径逃逸、敏感信息泄漏、输入/产物完整性不可验证或收到 Orchestrator 传播的取消信号 |

凭据必须保持环境变量占位符，不得写入配置、产物清单、日志或响应。Developer 和各能力遵循最小权限，只接收完成当前任务所需的上下文。发生契约冲突、越界请求、结果冲突或高风险写入时必须请求人工介入；人工决策后从最近仍有效的状态继续，相关输入变化导致的结果必须重新校验。

## 8. 异常策略、架构决策与下钻导航

### 8.1 异常处理矩阵

| 情况 | 首选策略 | 可选降级 | 终止条件 |
|---|---|---|---|
| 目标不清或必要输入缺失 | 通过 Orchestrator 追问最小必要信息 | 返回可填写的缺失清单 | 业务开发者取消或持续要求猜测关键事实 |
| Router/Schema 不存在或无效 | 返回契约错误并转交维护者 | 无 | 无法建立可信配置边界 |
| 模型或能力暂时失败 | 保留有效状态，对幂等操作有限重试 | 人工调用确定性能力 | 重试仍失败或结果不确定 |
| 工作区产物路径冲突 | 请求确认继续旧任务、派生新版本或由用户移动既有文件 | 只返回配置，不生成产物 | 无法确认新建/继续语义或存在覆盖风险 |
| 构建、隔离安装或路由验证失败 | 标记产物不可交付并返回证据 | 返回配置和失败报告 | 必需验证未通过 |
| Evaluation 证据不足或冲突 | 返回未解决项并请求人工判断 | 仅应用无冲突且被授权的变更 | 无法建立 Finding 到配置的证据链 |
| 用户取消或运行超时 | 停止后续动作并返回取消/超时状态 | 返回明确标记的已有诊断 | 不得继续写入或宣称完成 |

具体重试次数、超时时间和错误对象映射在 L2 或配置中定义。

### 8.2 关键架构决策

| 决策 | 原因与影响 | 未采用方案 |
|---|---|---|
| Agent 决策与确定性能力分离 | 保留动态任务判断，同时让 Schema、文件和验证边界可测试 | 让模型直接生成任意配置和文件 |
| Developer Plane 与 IntentAgent Runtime Plane 隔离 | 产物可独立部署，运行期不依赖 Developer | Runtime 回调 Developer 完成路由 |
| 配置受公共契约和所选 Router Schema 双重限制 | 防止局部生成破坏公共语义 | 从实现代码猜测配置或允许任意字段 |
| 优化只消费 Evaluation 证据 | 保持评测责任和开发责任清晰 | Developer 自行评测并判定效果 |
| 新产物派生而非覆盖基线 | 保留可追溯性与回滚能力 | 原地修改基线产物 |

### 8.3 下钻与追踪

- 上位设计：[L0 架构](../L0-architecture.md)
- 技术实现：[Intent Agent Developer L2 架构](./L2-architecture.md)
- Router 专项：[Vector Similarity Router 架构](./vector-similarity-router.md)
- 发布边界：[Finance Builder Release Notes](../../../../RELEASE_NOTES.md)
- 使用与验收：[使用指南](../../guides/intent-agent-developer-usage.md)、[0.1.0 发布验收](../../releases/0.1.0/README.md)

待确认事项：公共接口契约未来是否独立成文。角色、决策边界、所有权、高风险操作或公共契约发生变化时必须重新评估本 L1。
