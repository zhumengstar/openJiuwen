# Scheduling Agent Builder L0 架构

## 1. 文档目的

本文描述 Scheduling Agent Builder 的系统级架构，重点说明：

- Builder 的目标和输入；
- Builder Task 的入口、恢复与导出边界；
- 内置 Scheduling Agent Solution 与 Builder 的关系；
- Orchestrator 与三个专业 Agent 如何协作；
- Data Factory、Developer、Evaluation 的职责边界；
- Candidate Runtime 与测试身份凭据的可信运行边界；
- Builder 客户化开发态与 Scheduling Agent 运行态的关系。

具体 Python 组件、Tool Schema、Identity Context 和客户接口映射由 Solution L1、L2 和 Contract 文档定义。

## 2. 产品定位

Scheduling Agent Builder 不是从零生成任意 Agent 的通用代码生成器，而是一套面向具体客户场景的日程 Agent 适配与优化系统。

Builder 内置一套可运行的 Scheduling Agent Solution。客户提供个人日程关系知识图、日程 IT 系统和可选业务处理逻辑后，Builder：

1. 生成覆盖不同用户和场景的测试、验证数据；
2. 在内置 Solution 基础上调整 Prompt、Skills、配置和必要代码；
3. 启动接入客户日程系统和关系知识图的候选 Scheduling Agent；
4. 使用测试数据评估候选 Agent，并结合 Trace 分析失败原因；
5. 根据评估证据继续调整，直到达到目标或明确无法继续优化。

个人日程关系知识图如何从历史日程和组织数据中构建，不属于 Builder。Builder 把它当作必需的外部输入和运行时 Knowledge 数据源。

第一阶段不引入 Memory 构建或优化。

## 3. 核心架构关系

```mermaid
flowchart TD
    IN["Customer Builder Input"] --> O["Scheduling Agent Orchestrator"]

    O --> D["Data Factory Agent"]
    O --> DEV["Developer Agent"]
    O --> E["Evaluation Agent"]

    KG["Personal Scheduling Relationship Graph"] --> D
    BR["可选业务处理逻辑"] --> D
    D --> TD["测试集 / 验证集"]

    BASE["Built-in Scheduling Agent Solution"] --> DEV
    KG --> DEV
    BR --> DEV
    ER["Evaluation Result + Trace Analysis"] --> DEV
    DEV --> ADAPTED["Adapted Scheduling Agent Solution"]

    O --> CRM["Candidate Runtime Manager"]
    ADAPTED --> CRM
    CRM --> RUN["Candidate Runtime"]
    KG --> RUN
    IT["Schedule IT System"] --> RUN
    RUN --> URL["Scheduling Agent Service URL"]

    URL --> E
    TD --> E
    IDP["Test Credential Provider"] -->|"identity_ref 按次解析"| E
    E --> ER
```

关系原则：

- Scheduling Agent Solution 是 Builder 内置并持续调整的被构建对象；
- Personal Scheduling Relationship Graph 是客户提供的输入，不是 Builder 产物；
- Orchestrator 负责编排，不替代专业 Agent 完成工作；
- 三个专业 Agent 通过测试数据、Solution 和评估报告协作，不共享隐式内部状态；
- Evaluation 接收候选 Agent 服务 URL，不接收 Deployment 对象；
- Data Factory 和 Agent 消息只传递不透明 `identity_ref`，测试凭据由受信的评测调用适配层按次解析；
- Candidate Runtime Manager 是 Builder 基础设施，不是第四个专业 Agent，也不参与业务判断；
- Builder 启动的是客户化测试所需的候选 Agent，生产部署不属于第一阶段职责。

## 4. Builder 输入

### 4.1 输入清单

| 输入 | 必需性 | 主要消费者 | 作用 |
| --- | --- | --- | --- |
| Personal Scheduling Relationship Graph | 必需 | Data Factory、Developer、Candidate Runtime | 提供人员关系和历史会议模式知识 |
| 符合 Solution 契约的日程 IT 系统 | 必需 | Candidate Runtime、Evaluation | 执行和核验个人日程 CRUD |
| 业务处理逻辑 | 可选 | Data Factory、Developer、Evaluation | 适配客户规则和验收标准 |

为了安全执行创建、修改和删除评测，日程 IT 系统输入还必须包含测试环境或测试租户、测试用户身份、基础测试日程和测试数据清理能力。不得使用真实生产用户日历进行自动写操作评测。

### 4.2 Personal Scheduling Relationship Graph

关系知识图由 Builder 外部预先构建并通过 openJiuwen Knowledge 能力接入。Builder 不接收原始历史日程或组织关系服务来重新构图。

第一阶段要求知识图能够按当前用户检索：

- 人员基本信息、职位和组织关系；
- 上下级关系；
- 客户或外部组织联系人关系；
- 用户与参与人的共同参会频率和最近参会时间；
- 高频协作者标签；
- 高频会议模式；
- 会议模式的常用时间、时长和固定/高频参与人。

知识图中的信息必须区分：

- 来源系统提供的事实，例如组织、职位和上下级关系；
- 根据历史日程产生的推导结果，例如高频协作者和会议模式。

推导结果应携带统计窗口、证据数量、置信度和更新时间。知识图不保存实时日程事实，不提供人员当前忙闲状态，也不能作为权限依据。

Builder 只验证 Knowledge 接口是否可访问、Schema 是否满足 Solution 要求以及必要样例能否检索，不评估或实现知识图的构建算法。

### 4.3 日程 IT 系统

客户日程系统必须直接符合或通过 Adapter 转换为五类标准能力：

- `create_schedule`；
- `query_schedules`；
- `get_schedule`；
- `update_schedule`；
- `delete_schedule`。

第一阶段采用单日历模型：一个有效身份只对应一个个人工作日历，不存在 Calendar 选择。身份通过 `Cookie` 和/或 `Authorization` 透传，认证、授权和数据隔离由客户日程 IT 系统负责。

### 4.4 业务处理逻辑

客户可以按需提供：

- 创建、修改、删除前的确认要求；
- 工作时间、节假日和时区规则；
- 日程标题、时长、地点等业务规范；
- 冲突、拒绝和异常的处理方式；
- 特定岗位、组织或业务场景规则；
- 回复内容和敏感信息限制；
- 客户验收指标。

业务处理逻辑是 Developer 的适配输入，不要求客户将其写成状态机或代码。

### 4.5 Builder Task 入口与持久化

目标阶段通过 CLI 或复用同一 Application API 提供以下任务入口：

| 入口 | 语义 |
| --- | --- |
| `create` | 校验输入引用并创建隔离 Builder Task 与工作区 |
| `run` | 从当前安全边界开始或继续编排 |
| `status` | 返回当前阶段、活动 Agent、候选实例、产物与阻塞原因 |
| `resume` | 进程重启或外部输入修复后，从最近持久化安全边界继续 |
| `cancel` | 停止后续委托并回收本 Task 拥有的候选实例，保留已完成产物 |
| `export` | 导出当前候选或已验收 Solution、配置模板、测试证据和报告 |

目标 Builder Task 记录输入快照引用、当前阶段、Agent Task 关联、候选版本、Evaluation Run、运行实例
句柄和产物 Manifest。阶段字段服务于恢复和观测，不把三个专业 Agent 的动态协作固化为不可扩展
的业务状态机。外部写操作必须记录幂等标识或核验依据，恢复时不得盲目重复。

目标阶段一个 Builder Task 关联一个 Builder Session：Task 是跨进程重启持久化的工作与产物边界，
Session 是 Orchestrator 和三个专业 Agent 的会话关联边界。恢复 Task 时沿用已记录的 Session 标识，
但重新核验候选实例、外部系统和当前凭据；不同 Task 的工作区、Session、端口和日志必须隔离。

当前实现提供 CLI `build`，以及 Web API 的创建、列表、状态、SSE 进度和产物读取。每次构建会将
`inputs.json`、`state.json`、委托请求/结果、Adapted Solution、Extension Bundle 和最终报告写入独立
文件系统 Session。进程重启后可以读取已完成产物，但尚未实现活动 Task 的 `resume`、`cancel`、
候选实例对账和独立 `export` 命令。
## 5. 内置 Scheduling Agent Solution

Built-in Scheduling Agent Solution 是 Builder 的基础能力和 Developer 的修改起点，主要包含：

- Scheduling Prompt；
- Scheduling Skills；
- 五类 Schedule Tools；
- Schedule Adapter 接口；
- openJiuwen Knowledge 接入配置；
- Scheduling Agent Definition 与 `direct`、`room_participant`、`room_host` Profile；
- Room Template 与 UI Resource Descriptor；
- Expert Harness Package 装配、热加载和启动配置；
- 基础测试。

Solution 以 JiuwenSwarm Expert Harness Package 作为主要交付形态，使用 openJiuwen Harness/Spec 装配机制构造并运行在 JiuwenSwarm Agent Runtime 中，复用框架的 Agent、Skill、Tool、Rail、Session、ContextEngine、Checkpoint、Interrupt/Resume、流式输出、Knowledge 和 Trace 能力。Builder 不复制或修改 Swarm Agent Loop。

第一阶段 Solution 的业务范围是：

- 管理当前身份唯一的个人工作日历；
- 创建、查询、获取详情、修改和删除日程；
- 支持定时日程和全天日程；
- 查询使用日程区间与查询区间的重叠语义；
- 不支持周期日程的创建、系列修改和系列删除；
- 不访问其他人的完整日程；
- 不实现日程数据库、鉴权系统、Web UI 或客户业务服务。

多人协调由 Swarm 通用 Room Runtime 承载；Scheduling Package 注册日程领域的 Room Template、Object Schema、完成判定和资源展示声明。Swarm内部调用 Scheduling Agent 不经过 A2A；A2A只作为外部 Agent 平台接入的可选 Adapter。

## 6. Scheduling Agent Orchestrator

### 6.1 职责

Orchestrator 是 Builder 的协作入口，负责：

- 接收并检查 Builder 输入清单；
- 创建和维护本次 Builder Session；
- 向三个专业 Agent 发起任务委托；
- 维护输入和产物地址之间的关联；
- 判断下一步需要造数、开发、启动还是评估；
- 请求 Candidate Runtime Manager 启动、检查、停止或替换候选 Scheduling Agent；
- 将候选 Agent 服务 URL 交给 Evaluation；
- 根据评估结果决定是否继续优化；
- 汇总最终产物、输入问题和未解决风险。

### 6.2 禁止范围

Orchestrator 不负责：

- 构建或修改个人日程关系知识图；
- 自己编写或修改 Scheduling Agent；
- 自己生成测试数据或给测试结果打分；
- 替代 Evaluation 分析 Trace；
- 绕过专业 Agent 直接修改客户输入；
- 把协作过程实现成固定状态机。

知识图缺失、Schema 不符合要求或内容质量不足时，Orchestrator 将其记录为输入问题并要求外部修正，而不是在 Builder 内委托 Agent 重建。

### 6.3 Candidate Runtime Manager 边界

Candidate Runtime Manager 是 Orchestrator 调用的受信基础设施，负责候选实例的端口分配、启动、
健康检查、稳定入口返回、停止和异常清理。Orchestrator 只保存运行句柄和业务关联，不直接操作
子进程；Evaluation 只消费健康入口，不启动或管理实例。详细生命周期见 §12.3。
## 7. Data Factory Agent

### 7.1 输入

- Personal Scheduling Relationship Graph 的可检索内容；
- Standard Schedule Tool Contract；
- 可选业务处理逻辑；
- 测试用户、测试身份和测试环境能力。

### 7.2 输出

Data Factory 生成面向不同用户和场景的数据产物：

- 用于迭代调优的测试集；
- 用于阶段验收的独立验证集；
- 每个 Case 的 Query、会话轮次和身份引用；
- 测试前置数据或准备动作；
- 预期行为和判定规则；
- 是否允许写操作；
- 写操作后的 IT 系统核验方式；
- 测试数据清理要求。

场景至少覆盖 CRUD、定时日程、全天日程、多轮指代、目标歧义、查询区间重叠、关系知识使用、权限拒绝、业务冲突、系统故障和多用户数据隔离。

### 7.3 禁止范围

Data Factory 不负责：

- 构建或修改关系知识图；
- 修改 Scheduling Agent Solution；
- 调用生产用户日历执行写测试；
- 根据当前 Agent 的回答反向修改预期结果；
- 执行最终评估或解释 Agent Trace。

Data Factory 可以使用知识图构造与人员、组织和历史会议模式相关的 Query，但不能把图中的推导结果直接当成当前日程事实。

身份引用必须是 Credential Provider 可识别的不透明 `identity_ref`。Data Factory 不读取、复制或
生成 `Cookie`、`Authorization`，测试集、工作区和 Agent 消息中也不得出现明文凭据。
## 8. Developer Agent

### 8.1 输入

- Built-in 或当前 Adapted Scheduling Agent Solution；
- 客户可选业务处理逻辑；
- Personal Scheduling Relationship Graph 的 Schema、检索能力和必要样例；
- 测试集反馈；
- Evaluation 指标、失败 Case 和 Trace 原因；
- 可选人工反馈。

### 8.2 输出

Developer 输出可启动的 Adapted Scheduling Agent Solution，可能调整：

- Scheduling Prompt；
- Scheduling Skills；
- Knowledge 检索和注入策略；
- Agent 模型及运行配置；
- Schedule Tool 使用规则；
- Solution 范围内必要的装配、适配和领域代码；
- 与改动对应的测试。

Developer 优先调整 Prompt、Skills、检索策略和配置；只有评估证据表明这些修改不足时，才修改 Solution 代码。

### 8.3 禁止范围

Developer 不负责：

- 构建、清洗或修正关系知识图；
- 从零创建另一套 Scheduling Agent 架构；
- 修改 openJiuwen Runtime/Core；
- 修改客户日程 IT 系统及其鉴权规则；
- 修改 Evaluation 的预期结果以让测试通过；
- 获取或生成用户 Cookie、Authorization；
- 把知识图内容硬编码进 Prompt；
- 自己决定 Builder 是否结束。

如果失败原因是知识图缺失、错误或过期，Developer 应报告输入问题，不应通过 Prompt 或代码猜测并固化错误知识。

## 9. Evaluation Agent

### 9.1 输入

- 候选 Scheduling Agent 服务 URL；
- Data Factory 生成的测试集或验证集；
- 测试身份引用；
- 客户验收指标；
- Agent Trace、Tool Trace 和下游核验结果。

Evaluation 的受信调用适配层根据每个 Case 的 `identity_ref` 向 Test Credential Provider 请求本次
调用所需凭据，并通过 Runtime 的受信注入通道创建请求级 Identity Context。Evaluation Agent 的
模型、测试集和普通 A2A 消息均不可见明文凭据。
### 9.2 输出

Evaluation 输出：

- 总体和分场景指标；
- 每个 Case 的通过、失败和不可判定结果；
- Agent 最终回答与 IT 系统实际状态的一致性；
- Tool 选择、参数和调用次数分析；
- Knowledge 检索和使用分析；
- Identity Context 是否正确透传；
- 失败原因分类；
- 面向 Developer 的修改建议或面向输入方的知识图问题说明。

失败原因至少区分：

- Query 理解或 Prompt 问题；
- Skill 选择或执行问题；
- Tool 参数或调用策略问题；
- Knowledge 输入质量、检索或使用问题；
- 客户业务规则缺失或冲突；
- 多轮上下文问题；
- Adapter 或日程 IT 系统问题；
- 身份缺失或 IT 系统拒绝；
- 测试数据或预期结果问题。

### 9.3 禁止范围

Evaluation 不负责：

- 构建或修改关系知识图；
- 直接修改 Scheduling Agent Solution；
- 修改测试预期来消除失败；
- 用自然语言回答代替 IT 系统状态核验；
- 将权限拒绝统一判定为 Agent 理解失败；
- 在评估期间更换或补造测试身份；
- 决定如何实现修复。

## 10. Agent 协作与产物传递

### 10.1 Builder Session

一次客户化构建使用一个 Builder Session。该 Session 聚合输入、Agent 委托和产物引用，但不要求使用 Git、分支、版本回退或固定工作流状态机。

```text
builder-session/
├── inputs/
│   ├── relationship-graph-ref
│   ├── schedule-system-descriptor
│   └── business-rules
├── data/
│   ├── tuning-cases
│   └── validation-cases
├── solution/
│   └── adapted-scheduling-agent
├── runtime/
│   └── candidate-service-descriptor
├── runs/
│   └── <evaluation-run-id>/
├── evaluation/
    ├── metrics
    ├── failed-cases
    └── trace-analysis
├── reports/
│   └── delivery-report
└── manifest.json
```

上图表示第一阶段建议的逻辑产物关系。实现可以调整物理文件夹，但必须保留 Task、输入快照、
候选版本、Evaluation Run、运行句柄和报告之间的 Manifest 关联。关系知识图位于 `inputs`，不位于
Builder 产物目录。原始输入只读，候选 Solution 的每轮修改形成新版本，不覆盖来源模板。

### 10.2 Agent 间通信

Builder 内的多 Agent 协作使用 A2A 兼容消息。消息表达任务目标、输入引用、约束和产物引用；知识图、测试集、代码和 Trace 等大对象通过文件地址、对象存储地址或服务地址传递，不嵌入消息正文。

专业 Agent 的产物返回给 Orchestrator，由 Orchestrator 决定下一次委托。专业 Agent 不直接控制其他 Agent 的生命周期。

Agent 消息可以传递 `identity_ref`，不得传递 `Cookie`、`Authorization` 或 Credential Provider 的
访问凭据。`identity_ref` 只在当前 Builder Task 和测试租户授权范围内有效。
## 11. 客户化开发闭环

```mermaid
flowchart TD
    A["接收并验证 Builder 输入"] --> B["Data Factory 生成测试与验证数据"]
    B --> C["Developer 适配内置 Solution"]
    C --> D["Orchestrator 启动候选 Agent"]
    D --> E["Evaluation 执行测试并分析 Trace"]
    E --> F{"是否满足目标"}
    F -- "否，可由 Solution 改进" --> C
    F -- "测试覆盖不足" --> B
    F -- "知识图或外部系统输入问题" --> G["报告输入问题，等待外部修正"]
    F -- "是" --> H["输出适配结果和评估报告"]
```

闭环不是固定状态机。Orchestrator 根据 Evaluation 原因决定重新委托 Developer 或 Data Factory；如果原因属于知识图、日程 IT 系统或测试身份等外部输入，则报告问题，而不是让 Builder 越界修复。

## 12. 开发态与运行态

### 12.1 Builder 客户化开发态

开发态包含 Orchestrator、Data Factory、Developer、Evaluation、内置 Solution、外部知识图、测试数据和候选 Runtime。

该阶段允许：

- 多轮调整 Solution；
- 重新生成或补充测试集；
- 重启候选 Agent；
- 读取测试 Trace；
- 在受控测试环境调用客户日程 IT 系统。

该阶段不构建或修改 Personal Scheduling Relationship Graph。

### 12.2 Scheduling Agent 运行态

运行态只需要：

- Adapted Scheduling Agent Expert Harness Package；
- JiuwenSwarm Agent Runtime 与 openJiuwen Core；
- Swarm 通用 Room、Interaction、Notification 和 Resource Renderer 能力；
- 客户提供的 Personal Scheduling Relationship Graph；
- 客户日程 IT 系统及 Schedule Adapter；
- 模型和运行配置。

运行态不包含 Orchestrator、Data Factory、Developer 或 Evaluation。三个专业 Agent 只服务于 Builder 的客户化构建过程，不参与最终用户的每次日程对话。

### 12.3 Candidate Runtime 生命周期

- 一个 Evaluation Run 对应一个候选实例；第一阶段不跨 Run 复用实例；
- Manager 从当前候选版本的受控工作目录启动进程，分配临时端口或配置端口段，并记录
  `task_id`、`run_id`、候选 hash、PID/进程句柄、端口、启动时间和日志引用；
- 只有健康检查通过后才向 Orchestrator 返回稳定服务入口；启动失败不得返回半可用 URL；
- 候选版本变化、Run 完成、取消、失败或 Builder Task 删除时停止实例；先优雅停止，超时后只对
  该 Task 已登记且所有权可验证的进程执行强制清理；
- Builder 进程异常退出时通过操作系统子进程约束避免孤儿进程；重启后根据持久化句柄进行对账，
  只清理能够证明属于当前 Builder 的遗留实例；
- 候选实例使用独立运行目录、Checkpoint、日志和端口；并发 Task 之间不得共享可变状态；
- Manager 不负责生产部署、通用服务发现或长期实例托管。

Test Credential Provider 位于候选实例之外。Evaluation 调用适配层按 Case 获取凭据，在内存中构造
请求级 Identity Context，并在调用结束后释放引用；凭据不写入运行目录、Checkpoint、Trace 或
Manifest。测试环境所有者负责凭据的预置、轮换和撤销，Builder 只释放当前调用持有的临时对象，
不自行创建或延长凭据生命周期。
## 13. Builder 输出

Builder 第一阶段输出：

- Adapted Scheduling Agent Package，包含 Agent Definition、Profiles、Tools、Skills、Rails、Room Templates、Adapters 和 UI Resource 声明；
- 测试集和独立验证集；
- 可在候选 JiuwenSwarm Runtime 中安装和启动的配置；
- 候选 Agent 服务 URL；
- Evaluation 指标、失败 Case 和 Trace 原因报告；
- 客户日程系统 Adapter 及 Contract Test 结果；
- 知识图或其他输入存在的问题；
- 尚未满足的业务规则、风险和限制。

`export` 以 Manifest 固定导出版本，至少包含 Scheduling Expert Harness Package、`.env.example`、部署说明、Feature/
验收基线、自动化测试入口、Evaluation 结果和已知限制。候选服务 URL、运行句柄、真实凭据、
Checkpoint 和本地绝对路径不得进入交付包。
Personal Scheduling Relationship Graph 是 Builder 输入，不是 Builder 输出。Builder 输出也不包含客户生产日程数据库，不代表已经完成生产发布。

## 14. 第一阶段范围与非目标

### 14.1 目标范围

- Orchestrator 与 Data Factory、Developer、Evaluation 三个专业 Agent；
- 内置Scheduling Agent Expert Harness Package与三个Profile；
- JiuwenSwarm候选Runtime中的Package安装、启动和评测；
- 外部 Personal Scheduling Relationship Graph 的接入和使用；
- 单个人工作日历 CRUD；
- 基于Room Template的多人忙闲收集、时间协同表和二次确认闭环；
- 通用Room、Interaction、Notification和Resource Renderer扩展点的最小实现；
- 定时日程和全天日程；
- `Cookie`、`Authorization` 身份透传；
- 测试数据生成、候选 Agent 启动和基于 Trace 的评估闭环。

### 14.2 当前已实现切片

当前代码尚未完成上述全部目标范围。已实现切片是：

- Orchestrator 进行输入校验、文件系统 Builder Session 管理、Developer 委托和结构化结果汇总；
- Developer 在受控 Editable Scope 内生成版本化 Adapted Scheduling Package；
- 校验并打包可由 JiuwenSwarm 加载的 Scheduling Extension Bundle；
- Scheduling Package 提供 `direct`、`room_participant`、`room_host` 三个 Profile；
- 日程 CRUD、知识检索、用户偏好、多人忙闲协调、时间协同表和异步二次确认；
- Gateway 使用 SQLite 保存 Room、Confirmation Batch 和日程冲突通知，在线连接和 Agent 注册仍在内存。

当前尚未实现 Data Factory Agent、Evaluation Agent、Candidate Runtime Launcher，以及由 Room Runtime
恢复 `room_host` Session 的主持人闭环。构建结果进入 `READY_FOR_EVALUATION` 表示产物已打包并等待
外部评测，不表示候选 Runtime 已经启动或评测通过。

### 14.3 第一阶段不包含

- Knowledge Agent；
- 历史日程和组织数据到关系知识图的构建流程；
- Memory Agent 和个人长期记忆构建；
- 大而全的企业知识图谱；
- 周期日程创建、系列修改和系列删除；
- 查看其他用户完整日程；
- 会议室预订和会议通知；
- 通用讨论室模板编辑器和任意Goal/Object Schema生成；
- 客户日程数据库或业务服务建设；
- 客户身份认证和权限系统建设；
- Git 版本管理、自动回退和生产发布。

## 15. 质量与安全原则

- 知识图、测试数据和运行时日程事实必须区分；
- 当前日程事实只以客户日程 IT 系统返回为准；
- Builder 不把知识图中的历史模式描述为实时事实或确定的用户指令；
- 知识图输入质量问题必须独立报告，不能通过 Solution 猜测修补；
- Data Factory 的写测试只能在受控测试环境执行；
- Developer 不得修改测试预期或客户 IT 系统来制造通过；
- Evaluation 必须核验 Tool Trace 和 IT 系统实际结果；
- `Cookie`、`Authorization` 不进入模型、日志、Trace、Checkpoint、Knowledge 或测试快照；
- Schedule Tool 和 Adapter 只透传身份，最终鉴权由客户 IT 系统负责；
- 不同测试用户、Agent Session 和 Tool Call 之间不得串用身份或数据。
- `identity_ref` 只能由受信调用适配层解析；Credential Provider 返回的凭据只存在于单次调用内存；
- Candidate Runtime 的进程、端口、Checkpoint 和日志必须按 Builder Task 与 Evaluation Run 隔离；
- 取消、失败和进程重启后必须回收可验证归属的候选实例，并保留已完成的可审计产物。

## 16. 下钻文档

- [通用 Agent L1 架构设计模板](../../../base/docs/architecture/agent-l1-template.md)
- [Scheduling Agent Solution L1](./scheduling-agent-solution/L1-architecture.md)
- [Scheduling Agent Solution L2](./scheduling-agent-solution/L2-architecture.md)
- [Scheduling Agent Developer L1](./scheduling-agent-developer/L1-architecture.md)
- [Standard Schedule Tool Contract](./scheduling-agent-solution/standard-schedule-tool-contract.md)
- [Tool Identity Context Contract](./scheduling-agent-solution/tool-identity-context-contract.md)
- [JiuwenSwarm原生Scheduling Agent与协作能力改造方案](./agent-collaboration/jiuwenswarm-collaboration-refactoring.md)
- [Agent Collaboration Gateway设计](./agent-collaboration/agent-collaboration-gateway-design.md)
- [讨论室与Scheduling资源UI设计](./agent-collaboration/jiuwenswarm-discussion-room-ui-design.md)
- [Scheduling讨论室开发改进方案](./agent-collaboration/scheduling-discussion-room-development-improvement-plan-v0.1.md)

后续需要分别补充 Data Factory Agent、Evaluation Agent 和 Orchestrator 的 L1 设计。Personal Scheduling Relationship Graph 应由 Builder 外部单独定义输入契约，不在本 Builder 内设计构建 Agent。
