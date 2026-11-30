# Evaluation Agent L1 架构

> 状态：Proposed / Architecture Review Draft
>
> 目标版本：IntentAgent Builder 0.1.1
>
> 来源：Requirement #1（内部议题，链接不入库）、
> Evaluation Agent Issue #3（内部议题，链接不入库）
>
> 本文先于 Feature Catalog 接受。Feature 只能在本 L1 经人工评审后据此拆分。

> 需求校准：Issue #3 原文包含 Evaluation Agent 独立调用能力；本轮架构评审已明确该能力暂不纳入
> `0.1.1`，Issue #3 已同步修订。
>
> 运行边界：Orchestrator 请求 Builder 待测 Agent 运行控制为每个 Evaluation Run 拉起独立实例，
> 并将健康检查通过后的入口转交 Evaluation。Evaluation 不管理实例生命周期；待测 Agent 的
> 可观测性与轨迹能力由 Intent Agent Developer 在生成产物中构筑。

## 1. 模块功能

Evaluation Agent 对一个待测 Intent Agent 执行评测，允许在一个或多个测试集上分别运行和
计算指标。它依据引用这些指标的可计算验收规则给出达标、未达标或无法判定结论，并生成可复核
的 Evaluation Result 和 Evaluation Report。

本模块负责：

- 固定一个待测 Intent Agent、实际生效配置和服务入口；
- 固定一个或多个测试集的版本和内容，并逐样本调用同一个待测 Agent；
- 分别计算每个测试集适用的覆盖率、准确率、精确率、召回率和 F1 等指标；
- 使用 `AND`、`OR` 和括号组合“测试集—指标—阈值”条件，计算整体验收结论；
- 按显式开关生成 Bad Case 分析，包括意图类别级分析及证据允许的模块级分析；
- 仅在测试集快照集合完全相同时，将当前结果与用户明确指定的历史评测记录比较；
- 将逐样本结果写入当前 Session 的 `evaluations/`，将用户可读报告写入 `reports/`。

本模块不负责：

- 修改 Intent 清单、测试集、Router 配置或待测 Agent 产物；
- 生成或执行优化方案；
- 决定后续修正交给哪个 Agent、是否继续迭代或是否发布；
- 管理 Builder 的跨 Agent 流程、修正轮次、工作区生命周期或最终交付；
- 拉起、停止或清理待测 Intent Agent 运行实例，或管理其进程生命周期；
- 建设通用评测平台、完整可观测平台、跨 Session 隐式记忆或模型训练平台。

## 2. 输入输出

### 2.1 输入

| 输入 | 是否必需 | 来源 | 说明 |
|---|---|---|---|
| Builder Session 与 Workspace Context | 必需 | WebUI 后端，经 Orchestrator 转交 | 标识当前 Builder Session 和可信工作区；属于运行元数据，不是用户可任意指定的业务参数 |
| 待测 Intent Agent | 必需，且只能 1 个 | Intent Agent Developer，经 Orchestrator 转交 | 包括 `agents/` 下的 Manifest、实际生效配置和可部署产物等工作区相对路径；运行前必须完成 Manifest 与 hash 校验 |
| 测试集 | 必需，允许 1 个或多个 | Data Factory Agent，经 Orchestrator 转交 | 使用 `testsets/` 下的工作区相对路径、URL 或 File/Data Part；每个测试集在评测期间固定版本和内容 |
| 标准 Intent 清单 | 必需 | Intent Ingestion Agent，经 Orchestrator 转交 | 使用 `requirements/` 下的工作区相对路径、URL 或 File/Data Part，提供类别名称、描述和层级边界 |
| Intent Agent 架构描述 | 模块级 Bad Case 归因分析时必需 | Intent Agent Developer，经 Orchestrator 转交 | 描述实际模块、处理阶段和可提供的诊断信息，不包含源码绝对路径或敏感配置；类别级分析不依赖该输入 |
| 验收规则 | 可选 | 用户经 Orchestrator | 未提供时使用有版本号的默认规则；只能引用本次可计算指标 |
| Bad Case 分析开关 | 可选 | 用户经 Orchestrator | 默认关闭；开启后执行类别级分析，并在证据允许时执行模块级分析 |
| 诊断模式开关 | 可选 | 用户经 Orchestrator | 默认关闭；仅在 Bad Case 分析开启且待测 Agent 支持已约定诊断信息时生效 |
| 历史比较请求 | 可选 | 用户经 Orchestrator | 显式指定历史 Evaluation Result/Report；同 Session 使用相对路径，跨 Session 使用用户重新提供的文件、URL 或 File Part |
| 执行约束 | 可选 | Orchestrator | 单样本超时、样本并发量和单样本失败处理；整体任务超时与取消使用 A2A Task 能力 |

Evaluation Agent 不接收公共消息中的服务端绝对路径、内部 Checkpointer Key 或 `{operation,
payload}` RPC 信封。单机内部适配可以把可信工作区相对路径解析为绝对路径，但不得将解析结果写入
公共事件、普通日志或报告。

#### 2.1.1 测试集

每次任务允许输入一个或多个测试集。同一个待测 Intent Agent 必须在这些测试集上评测，不能在
同一 Evaluation Run 中为不同测试集指定不同 Agent。

每个测试集至少提供：

| 内容 | 说明 |
|---|---|
| 测试集标识 | 在本次任务和历史记录中稳定引用该测试集 |
| 测试集版本或内容摘要 | 内容变化后必须形成新的快照身份 |
| 样本标识 | 在测试集内唯一，用于关联结果和 Bad Case 证据 |
| Query | 当前待识别的用户表达 |
| Context | 可选的历史对话上下文 |
| 期望 Intent | 一个或多个标准 Intent 名称 |

指标必须分别按测试集计算，不得先混合多个测试集的样本再产生无法区分来源的指标。

#### 2.1.2 验收规则

验收规则回答“怎样算过关”，必须由可量化、可计算的指标条件组成。每个条件包含测试集引用、
指标名称、比较运算和阈值。多个条件可以使用 `AND`、`OR` 和括号组合，例如：

```text
(测试集A.F1 > 0.80 AND 测试集B.准确率 > 0.90)
OR
(测试集A.准确率 > 0.80 AND 测试集B.召回率 > 0.90)
```

验收规则不执行任意代码。规则引用的测试集和指标必须属于本次任务；任一被引用指标不可计算时，
整体结论为“无法判定”，不得判为达标。最终报告记录默认规则版本、任务级调整和最终生效规则。

#### 2.1.3 分析与历史比较

- Bad Case 分析默认关闭；关闭时仍生成逐样本结果、指标和验收结论；
- 开启后必须执行类别级分析；模块级分析只在取得架构描述和充分诊断证据时执行；
- 诊断模式默认关闭，不能因开启 Bad Case 分析而自动收集全部 DEBUG 日志；
- 历史比较只处理用户或 Orchestrator 显式提供的历史记录，不隐式扫描其它 Builder Session；
- 当前评测与历史评测的测试集数量、标识、版本和内容摘要必须完全相同，否则拒绝比较；
- 待测 Agent 可以不同；同名指标的计算方法或版本不一致时，只展示原始值，不判断改善或退化。

### 2.2 输出

Evaluation Agent 的业务输出保持为两类：

| 输出 | 默认位置 | 说明 |
|---|---|---|
| Evaluation Result | `evaluations/` | 每个测试集的逐样本结果、指标、生效规则、各条件判断及整体达标、未达标或无法判定结论 |
| Evaluation Report | `reports/` | 待测 Agent 与测试集身份、指标及分母、异常和未执行项；按开关包含 Bad Case 分析和历史比较章节 |

Evaluation Result 和 Evaluation Report 默认只记录样本标识、真实与预测标签、指标、错误分类及
脱敏或截断后的必要证据，不记录完整 Query、用户原文、Prompt 或模型内部推理。`0.1.1` 不提供
完整样本文本导出能力；需要复核原始样本时，通过样本标识回到当前 Session 中受访问边界保护的
原测试集查看。

Agent 的最终自然语言回复说明评测结论、关键指标、未执行项以及上述文件的工作区相对路径。任务的
运行、等待输入、完成、失败和取消属于 A2A Task 状态，不是第三类业务产物。“未达标”是成功
完成评测后的业务结论，不等同于技术失败。

历史比较仅在测试集快照集合完全相同时生成。同名指标的计算方法或版本不一致时，不判断改善或
退化；验收规则不同时，可以比较计算方法和版本相同的指标，但不得直接比较两个运行的整体达标
结论。

Bad Case 分析分为：

| 分析层次 | 内容 |
|---|---|
| 意图分类类别级 | 各 Intent 的精确率、召回率、F1、错误数量；最常相互误判的 Intent 对；`NO_MATCH`、错误路由和技术失败分布 |
| Intent Agent 模块级 | 结合架构描述、实际配置和诊断信息，指出可能的问题模块、证据和不确定性；可按 Router 类型继续分析其内部阶段 |

没有通过已约定方式取得诊断信息时，不得仅根据最终输出反推并声称某个内部模块已经确定故障。

## 3. 模块设计

### 3.1 系统位置

Evaluation Agent 的唯一调用方是 Intent Agent Orchestrator。Orchestrator 通过 openJiuwen
agent-core 的 A2A 能力调用四个专业 Agent。Evaluation 开始执行样本前，Orchestrator 请求
Builder 待测 Agent 运行控制为本次 Evaluation Run 拉起一个 Intent Agent 实例，并将健康检查
通过后的网络入口转交 Evaluation；Evaluation 随后通过该入口逐样本调用同一个待测 Intent Agent。

```mermaid
flowchart LR
    WEBUI["统一 WebUI"] --> ORCH["Intent Agent Orchestrator"]

    ORCH -->|"A2A"| INGEST["Intent Ingestion Agent"]
    ORCH -->|"A2A"| DATA["Data Factory Agent"]
    ORCH -->|"A2A"| DEV["Intent Agent Developer"]
    ORCH -->|"请求运行 / 取得入口"| RUNNER["Builder 待测 Agent 运行控制"]
    RUNNER -->|"一 Run 一实例"| TARGET["待测 Intent Agent"]
    ORCH -->|"A2A + 待测入口"| EVAL["Evaluation Agent"]
    EVAL -->|"稳定网络入口"| TARGET

    PY_RUNTIME["Python openJiuwen Runtime 装配"] -.-> ORCH
    PY_RUNTIME -.-> INGEST
    PY_RUNTIME -.-> DATA
    PY_RUNTIME -.-> DEV
    PY_RUNTIME -.-> EVAL
    PY_RUNTIME -.-> TARGET
```

本次源码核验基线为 `openJiuwen/agent-core` 仓库的 `v0.1.16` 标签和
`openJiuwen/agent-runtime` 仓库的 `v0.1.0` 标签；对应 Python 分发包分别为
`openjiuwen==0.1.16` 和 `openjiuwen-runtime-service==0.1.0`。

Evaluation Agent 的 A2A AgentCard、Message/Part 映射及 Task 入口由 agent-core 提供；
AgentApp 的会话式入口、健康检查和取消信号由 agent-runtime 提供。Evaluation 调用待测 Agent
时可以使用其 AgentApp 或 A2A 等稳定网络入口，具体端点和字段映射由 L2 与生成模板共同确定。

Evaluation 不直接创建子进程、分配端口或管理待测 Agent 生命周期。Orchestrator 请求 Builder
待测 Agent 运行控制校验本次产物，并为本次 Evaluation Run 拉起独立实例；健康检查通过后，
Orchestrator 将稳定网络入口转交 Evaluation。精确接口、运行句柄和端口分配在双方 L2 中对齐。

### 3.2 Session、A2A Task 与工作区

Evaluation 遵守 [Builder Session 契约](../../../../base/docs/architecture/contracts/builder-session.md)和
[Builder Agent 行为契约](../../../../base/docs/architecture/contracts/agent-behavior.md)：

- Orchestrator 传播 Builder Session 关联信息；A2A `contextId` 的精确映射由 L2 确定，且一次
  Evaluation Run 使用独立的 A2A `taskId`；
- Evaluation Agent 使用自己的持久化 Checkpointer 恢复 Agent Session，不读取其它 Agent 的
  Checkpoint；
- 同一 Builder Session 可以包含多次 Evaluation Run，每次运行分别固定输入快照并写入独立
  子目录；
- Session State 只保存小型执行状态和工作区相对路径，不保存完整测试集、报告、代码包或
  服务端绝对路径；
- 输入默认从当前工作区的 `requirements/`、`testsets/` 和 `agents/` 读取；输出默认写入
  `evaluations/` 和 `reports/`；
- 取消或失败不自动删除已经写入的部分结果；工作区文件的保留和删除由用户通过 WebUI 决定；
- 跨 Builder Session 的历史报告必须由用户或 Orchestrator 显式重新提供，不使用隐式长期记忆。

### 3.3 职责与数据所有权

| 参与方 | 主要职责 | 拥有的数据 | 不负责或不决定 |
|---|---|---|---|
| Evaluation Agent | 固定输入，执行样本，计算指标和结论，按开关生成分析 | 默认验收规则、自己的 Agent Session、评测记录、样本结果、指标和报告 | 不修改输入和待测产物，不决定修正路由或发布 |
| Builder 待测 Agent 运行控制 | 校验 Developer 产物；按 Evaluation Run 拉起待测 Intent Agent，完成健康检查并返回稳定网络入口；结束或异常时停止实例 | 本次 Run 的待测 Agent 运行句柄、进程状态、端口和健康状态 | 不跨 Run 复用实例，不管理五个常驻 Agent 的 Session，不执行评测或解释 Bad Case |
| Intent Agent Orchestrator | 管理端到端任务、材料关系、修正轮次和下一步 | Builder 总任务、A2A Task 关联、候选和交付状态 | 不执行样本评测或重新计算结论 |
| Intent Ingestion Agent | 生成并验收标准 Intent 清单 | `requirements/` 下由其写入的清单和报告 | 不执行 Agent 评测 |
| Data Factory Agent | 生成一个或多个测试集 | `testsets/` 下由其写入的数据和质量报告 | 不计算 Intent Agent 指标 |
| Intent Agent Developer | 生成待测 Agent、Manifest、架构描述和配置，并在生成产物中构筑可观测与轨迹能力 | `agents/` 下由其写入的 Agent 产物 | 不执行评测或替 Evaluation 判断问题来源 |
| 待测 Intent Agent | 对单条 Query 和可选 Context 执行意图识别 | 本次调用的内部运行状态 | 不读取其它样本或修改评测规则 |
| WebUI | 创建 Builder Session 和工作区，展示过程并提供文件操作 | 用户可见会话和 `session_id -> workspace_root` 映射 | 不直接调用 Evaluation Agent |

各生产 Agent 对自己写入的内容负责，但不自行管理文件生命周期。Evaluation 可以读取当前 Session
中完成评测所需的文件，不得覆盖 `requirements/`、`testsets/` 或 `agents/` 中的原始内容。

### 3.4 评测流程

```mermaid
flowchart TD
    START["接收 A2A Evaluation Task"] --> CHECK["校验 1 个 Agent、1..N 个测试集和验收规则"]
    CHECK --> SNAPSHOT["固定 Agent、配置和测试集快照"]
    SNAPSHOT --> READY["确认 Orchestrator 转交的本次 Run 网络入口就绪"]
    READY --> RUN["按测试集逐样本调用同一个 Intent Agent"]
    RUN --> METRICS["分别计算各测试集指标"]
    METRICS --> ACCEPT["计算组合验收规则"]
    ACCEPT --> BADCASE{"是否开启 Bad Case 分析"}
    ACCEPT --> COMPARE{"是否请求历史比较"}
    BADCASE -->|"是"| ANALYZE["类别级分析 + 证据充分时的模块级分析"]
    BADCASE -->|"否"| REPORT["生成结果与报告"]
    ANALYZE --> REPORT
    COMPARE -->|"是且测试集完全相同"| HISTORY["生成历史比较章节"]
    COMPARE -->|"否或不可比较"| REPORT
    HISTORY --> REPORT
```

基本规则：

1. 一次评测记录只对应一个待测 Intent Agent；
2. 每个测试集单独执行、单独计算指标，并保留稳定样本关联；
3. 业务错误、技术失败和未执行项分别统计，不共用成功分母；
4. 指标不可计算时必须给出原因，不得用零值或成功状态掩盖；
5. 单样本技术失败是否继续由执行约束决定，已完成结果必须保留；
6. 历史比较所用测试集快照集合不完全相同时必须拒绝比较。

### 3.5 内部组成

| 组成 | 职责 | 边界 |
|---|---|---|
| 输入与快照管理 | 校验工作区材料，固定 Agent、测试集、规则与开关 | 不修改原始输入和产物 |
| 待测 Agent 调用协调 | 使用 Orchestrator 转交的本次 Run 网络入口，确认入口健康后逐样本调用 | 不创建进程、分配端口或管理待测实例生命周期 |
| 待测 Agent 执行 | 逐样本调用 Agent，记录结果、耗时和错误分类 | 不修改或重新组装待测 Agent |
| 指标与验收 | 分测试集计算指标，并执行组合验收规则 | 不决定发布或下一轮修正 |
| Bad Case 分析 | 完成类别级分析，并在证据充分时完成模块级分析 | 不生成优化方案，不把推测写成事实 |
| 结果与历史比较 | 写入结果和报告，检查历史比较条件 | 不建设通用实验管理平台或隐式历史数据库 |

### 3.6 Bad Case 诊断信息

待测 Intent Agent 的内部架构以 Developer 生成产物的实际设计为准，本 L1 不固定其模块划分。
待测 Agent 的整体可观测性与轨迹能力由 Developer 在生成产物中构筑，包括基础执行信息和可选
诊断信息的采集与输出；Evaluation 只消费这些信息，不向待测 Agent 注入或补建观测能力。
仅在请求模块级 Bad Case 归因分析时，Developer 才必须提供架构描述；生成模板需要说明可用的
基础执行信息和可选诊断信息。

| 级别 | 开关 | 信息 |
|---|---|---|
| 基础执行信息 | 始终开启 | 样本与请求的关联、最终响应、耗时、错误分类及脱敏错误摘要 |
| 诊断信息 | 默认关闭 | 待测 Agent 按约定提供的处理阶段、候选排序、分数、阈值判断和外部调用摘要 |

类别级分析可以使用基础执行信息完成。细粒度模块级分析需要字段明确、数量和大小受限的诊断
信息；不得通过持续收集全部 DEBUG 日志或临时侵入修改待测 Agent 源码实现。诊断信息必须脱敏，
并限制事件类型、字段、条数和总量；生产环境默认关闭。

### 3.7 流式、反问、取消与恢复

- Evaluation 通过 A2A 流式返回实际测试集和样本进度、等待输入、完成、失败及取消状态；
- 输入缺失、规则无效或资源不可访问时，通过 Orchestrator 向用户反问，不伪造默认材料；
- Orchestrator 使用 A2A 原生 Task 查询和取消能力，不在业务消息中传递 `query_status`、
  `get_result` 或 `cancel_task` 操作；
- 取消必须停止继续调度样本，并尽力停止活动中的待测 Agent 调用；Orchestrator 同时通知
  Builder 待测 Agent 运行控制停止本次 Run 的实例；已产生文件保留；
- 服务重启后，同一 Agent Session 应从持久化 Checkpointer 恢复；无法恢复时返回明确失败；
- 普通事件和日志只记录必要标识、进度和脱敏错误，不记录完整 Query、Prompt、模型推理、附件
  内容、凭据或服务端绝对路径。

## 4. 模块依赖

| 依赖 | 关系 | 通信或引用方式 |
|---|---|---|
| Builder Agent 行为契约与 Builder Session 契约 | 提供消息、Session、流式、取消和恢复契约 | 架构依赖 |
| Runtime L1 及后续待测 Agent 运行设计 | 约定 Python Runtime 装配，并为每个 Evaluation Run 拉起独立待测 Agent 实例、返回稳定网络入口 | 架构依赖及待补充运行接口 |
| Intent Agent Orchestrator | 发起 Evaluation A2A Task，转交材料和开关，接收进度、结论与分析依据 | A2A |
| Intent Ingestion Agent | 提供标准 Intent 清单 | 当前 Session 工作区相对路径、URL 或 File/Data Part |
| Data Factory Agent | 提供一个或多个测试集 | 当前 Session 工作区相对路径、URL 或 File/Data Part |
| Intent Agent Developer | 提供一个待测 Agent、Manifest、配置和可部署产物；模块级归因时提供架构描述 | 工作区相对路径；待测实例由 Builder 按本次 Evaluation Run 拉起 |
| 待测 Intent Agent | 对每个测试样本执行意图识别 | 稳定网络入口，具体协议由生成模板与 L2 确定 |
| `openJiuwen/agent-core` `v0.1.16` | 提供 Agent Session、事件和 A2A 客户端、服务端及 Task 能力 | Python 包 `openjiuwen==0.1.16` |
| `openJiuwen/agent-runtime` `v0.1.0` | 为 Evaluation Agent 提供 AgentApp、健康检查和取消信号 | Python 包 `openjiuwen-runtime-service==0.1.0` |
| Session Workspace | 保存输入和 Evaluation 写入的结果、报告 | 单机共享本地文件系统 |

Evaluation Agent 不直接调用 Intent Ingestion、Data Factory 或 Intent Agent Developer。它只读取
Orchestrator 转交的材料，并仅通过网络调用本次待测 Intent Agent。

## 5. 对外接口

Evaluation Agent 作为独立 Agent 服务部署，但 `0.1.1` 只接受 Intent Agent Orchestrator 调用，
不提供绕过 Builder WebUI/Orchestrator 的独立业务入口。这是相对 L0 一般独立调用能力的本期
范围裁剪。

| 能力 | 调用方 | L1 语义 |
|---|---|---|
| 非流式 Evaluation 调用 | Orchestrator | 使用一个 Agent Message 提交评测目标和材料；完成后返回自然语言结论及 Result/Report Part |
| 流式 Evaluation 调用 | Orchestrator | 使用同一业务消息持续返回进度、反问、状态和最终 Result/Report，最终语义与非流式一致 |
| A2A Task 查询与取消 | Orchestrator | 复用协议原生 Task 能力，不定义领域 RPC 操作信封 |

公共业务消息以自然语言为主，可以包含工作区相对路径、URL、Text/File/Data Part。AgentCard、
Message/Part 映射、Task 状态、精确端点、字段和序列化方式由 L2 与接口契约确定。

## 6. 下钻文档

- [IntentAgent Builder L0 架构](../L0-architecture.md)
- [Runtime L1 架构](../runtime/L1-architecture.md)
- [Builder Agent 行为契约](../../../../base/docs/architecture/contracts/agent-behavior.md)
- [Builder Session 契约](../../../../base/docs/architecture/contracts/builder-session.md)
- Evaluation Agent 发布边界：以 Builder Release Notes、本文和测试代码共同说明
- Evaluation Agent L2 架构：待 Feature 接受后补充
