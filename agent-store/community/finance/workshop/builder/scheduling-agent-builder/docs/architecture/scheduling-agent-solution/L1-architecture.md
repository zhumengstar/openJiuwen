# Scheduling Agent Solution L1 架构

## 1. 背景、目标与 Agent 定位

### 1.1 背景与问题

用户希望通过自然语言管理个人日程，而不是理解具体日程系统的页面、字段和接口。日程请求虽然
通常具有明确目标，但仍可能包含相对时间、口语化表达、人员别名、缺失参数、上下文指代、时间
冲突和高影响操作，需要 Agent 结合上下文动态判断如何完成。

Scheduling Agent Solution 定义一个运行于 JiuwenSwarm 的个人日程管理 Agent Package。
它不提供独立 Runtime 或 A2A 服务，不拥有日程业务数据，而是通过标准工具访问外部日程系统；
它也不内置客户知识库或用户长期记忆，而是为这些能力定义标准接入接口。

### 1.2 为什么需要 Agent

固定接口或工作流可以执行确定性的日程操作，但不能充分处理以下问题：

- 从自然语言中识别日程目标和隐含参数；
- 结合多轮上下文理解“改到下午”“删除刚才那个”等指代；
- 判断何时可以执行、何时需要澄清或确认；
- 根据查询、冲突或失败结果重新选择下一步行动；
- 使用组织知识和用户记忆辅助理解，但不把辅助信息当作实时日程事实。

因此 Agent 负责目标理解和动态行动，外部工具负责确定性业务执行。

### 1.3 Agent 角色与目标

Scheduling Agent 是面向授权用户的个人日程管理 Agent。其目标是：

> 在可信身份、用户授权和业务约束范围内，将用户 Query 转化为准确、可确认、可执行和可解释的
> 个人日程操作或答复。

Agent 对自然语言理解、信息补全、工具选择、风险判断、结果解释和多轮任务连续性负责。

### 1.4 职责边界

Scheduling Agent 必须：

- 理解用户 Query 和当前会话上下文；
- 使用 Scheduling Skills 完成日程任务；
- 只通过声明的 Schedule Tools 读取或变更日程；
- 按需使用 Knowledge Interface 和 Memory Interface；
- 在信息不足、目标不唯一或操作风险较高时澄清或确认；
- 根据工具实际返回形成答复，不虚构执行结果；
- 区分成功、业务冲突、权限拒绝和技术故障；
- 在创建多人日程前收集会议时长、参与人、日期范围等关键信息；
- 根据当前用户工作时间和日历事实生成或校验候选时间；
- 通过讨论 Room 收集参与人忙闲，并在没有共同时间时由发起人选择是否二次确认；
- 在讨论或确认超时后停止等待，基于已有回复给出结论和下一步建议。

Scheduling Agent 不负责：

- 实现日程数据库或个人日程业务服务；
- 保存日程权威事实；
- 实现外部系统的接口转换；
- 实现知识库、记忆服务或身份认证系统；
- 绕过工具和权限边界直接访问外部数据库；
- 管理其他用户的完整个人日程；
- 提供 Web UI 或日程视图工作区。

### 1.5 当前第一版范围

当前第一版支持：

- 创建个人日程；
- 查询个人日程列表；
- 获取个人日程详情；
- 修改个人日程；
- 删除个人日程；
- 创建、查询和修改定时日程与全天日程；
- 完成上述任务所需的多轮澄清、确认和上下文恢复；
- 工作时间、会议时长、缓冲时间等默认配置和用户偏好；
- 多人会议候选时间协调、时间协同表与讨论进度展示；
- 由发起人选择冲突单元格、由参与人本人作决定的异步二次确认；
- 收齐、达成目标或超时后的结果总结，以及是否创建日程的后续询问。

会议室资源预订、复杂周期日程、自动移动参与人的冲突日程、跨企业 Agent 发现，以及
Gateway 的生产级高可用、跨实例路由和事件级故障恢复不属于当前第一版。当前 Gateway 已使用
SQLite 保存 Room、Confirmation Batch 和日程冲突通知，但这不等于生产级多实例持久化。

## 2. Agent 组成与交互模型

### 2.1 Agent 内部组成

```mermaid
flowchart LR
    U["User Query + Identity Context"] --> R["JiuwenSwarm Agent Runtime"]
    HP["Scheduling Expert Harness Package"] --> R
    R --> A["Scheduling Agent Profile"]
    P["Scheduling Prompt"] --> A
    S["Scheduling Skills"] --> A
    A -->|"业务参数 + Identity Context"| T["Schedule Tool Interface"]
    A --> RR["Room Runtime"]
    A --> K["Knowledge Interface"]
    A --> M["Memory Interface"]
    T --> TS["外部日程系统"]
    RR --> CG["Collaboration Gateway"]
    K --> KS["外部知识源"]
    M --> MS["外部记忆服务"]
    A --> O["Agent Response / UI Resource"]
```

Scheduling Agent Solution 由以下部分组成：

- Scheduling Agent：理解目标、作出判断并组织行动；
- Agent Definition/Profile：使用同一定义装配 `direct`、`room_participant` 和 `room_host` 三种最小权限运行形态；
- Scheduling Prompt：定义角色、通用原则、行为边界和输出要求；
- Scheduling Skills：定义可复用的日程任务知识和行动方法；
- Schedule Tool Interface：提供日程事实读取和业务写入能力；
- Knowledge Interface：按需检索组织和业务知识；
- Memory Interface：按需读取或写入受治理的用户记忆；
- Agent Session/Checkpoint：维护多轮上下文和可恢复运行状态。
- Room Template：定义日程讨论的 Goal、Object Schema、允许的 Command 和完成判定；
- UI Resource：当前由 JiuwenSwarm 前端的日程卡片、日历、讨论室和时间协同表等领域组件按已知
  类型渲染；通用 Resource Descriptor、Renderer Registry 和未知类型回退仍是目标扩展能力。

### 2.2 输入

Agent 的业务输入包括：

- 用户 Query；
- 当前会话中与本次任务相关的历史消息；
- 调用方提供的 Identity Context；
- 本次运行的控制信息，例如会话标识和取消信号；
- 工具、知识或记忆接口返回的观察结果。

Scheduling Prompt 和 Scheduling Skills 是 Agent 定义的一部分，不是每次调用的业务输入。
Identity Context 的来源和认证方式不属于本 Solution；Solution 只负责在运行过程中保持并传递它。

### 2.3 输出

Agent 的业务输出包括：

- 最终自然语言答复；
- 必要的澄清问题；
- 需要用户确认的操作摘要；
- 已执行操作的结果摘要和可公开业务标识；
- 冲突、权限拒绝、部分完成或技术故障说明；
- 调用方需要的结构化响应语义。

具体消息字段、流式事件和错误码进入接口契约，不在 L1 中定义。

### 2.4 外部参与者责任

| 参与者 | 责任 | Agent 对其假设 |
| --- | --- | --- |
| 用户 | 表达目标、补充信息和完成必要确认 | 不直接构造工具调用 |
| 调用应用 | 传递 Query、Identity Context 和会话关联，展示响应 | 不直接控制 Agent 的内部规划 |
| JiuwenSwarm Agent Runtime | 从 Package 装配 Agent Profile，管理 Session、Checkpoint、Interrupt 和工具调用 | 提供隔离、取消、恢复和运行关联能力 |
| Room Runtime | 管理 Room、Goal、Object、成员、超时和事件驱动恢复 | 不解释或写入日程领域事实 |
| Collaboration Gateway | 发现个人 Agent、可靠投递 Room 和通知事件 | 不主持讨论、不执行日程写操作 |
| 外部日程系统 | 保存权威日程数据并执行最终业务规则和权限校验 | 工具返回是日程事实的依据 |
| 外部知识源 | 提供组织、术语、制度等辅助知识 | 知识不是实时日程事实 |
| 外部记忆服务 | 保存经过授权的用户偏好或历史摘要 | 记忆不是身份、权限或日程事实 |

### 2.5 技术边界

Scheduling Agent 使用 Python 实现，以 Expert Harness Package 和 Agent Definition 交付，通过 openJiuwen Harness/Spec 装配并运行于 JiuwenSwarm Agent Runtime。Swarm 直接调用进程内 Agent 实例，不将 Scheduling 包装为远程 A2A Tool，也不发布独立 Agent Card。

日程、知识和记忆能力均通过独立接口接入；Room、Interaction、Notification和Resource Renderer是Swarm平台通用能力，Scheduling Package只注册领域模板和实现。

## 3. Prompt 与 Scheduling Skills

### 3.1 Scheduling Prompt

Scheduling Prompt 定义所有日程任务共享的稳定行为原则，包括：

- Agent 的个人日程管理角色；
- 权威数据来源和工具使用边界；
- 时间、时区和相对日期的解释原则；
- 澄清、确认、拒绝和结果解释原则；
- 知识与记忆只能辅助判断的原则；
- 不泄露他人信息和不绕过权限的原则；
- 选择和执行 Skill 的通用规则。

Prompt 不应包含大规模客户知识、个人历史记录、实时日程数据、接口凭据或具体工具实现代码。

### 3.2 Skill 设计原则

Skill 是面向一类日程任务的可复用能力说明，负责指导 Agent 如何理解任务、收集必要信息、选择
工具、处理结果和结束任务。Skill 不保存权威业务数据，也不直接实现外部日程系统。

每个 Skill 至少需要定义：

- 适用目标和触发条件；
- 必需信息和可选信息；
- 可使用的工具、知识和记忆能力；
- 关键判断与确认点；
- 成功结果和结束条件；
- 冲突、权限失败和技术故障的处理原则；
- 不允许执行的行为。

具体 Skill 文件格式、加载机制和 Prompt 组织方式进入 L2。

### 3.3 第一阶段 Skill 清单

| Skill | 目标 | 主要能力 |
| --- | --- | --- |
| Create Schedule Skill | 创建个人或多人共享日程 | 参数收集、召集人/参与人解析、时间规范化、冲突处理、确认和创建 |
| Query Schedule Skill | 查询当前用户可见的相关日程 | 范围理解、主题模糊匹配、参与人筛选、列表归纳和最小披露 |
| Get Schedule Detail Skill | 获取指定日程详情 | 目标识别、必要的候选消歧和详情解释 |
| Update Schedule Skill | 修改已有个人日程 | 目标定位、变更提取、影响确认、并发冲突处理 |
| Delete Schedule Skill | 删除已有个人日程 | 目标定位、风险确认、删除和幂等结果处理 |
| Clarification Skill | 补齐当前任务的关键信息 | 缺口识别、单点追问和上下文合并 |
| Schedule Result Explanation Skill | 向用户解释执行结果 | 成功、冲突、拒绝、部分完成和故障表达 |

通用澄清和结果解释可以作为共享 Skill，也可以成为其他 Skill 的公共能力；具体组织方式在 L2
确定，但其行为语义必须保持一致。

### 3.4 Skill 选择与组合

Agent 根据当前目标选择主 Skill。一个请求包含多个目标时，可以在同一运行中顺序组合多个 Skill，
但每个写操作必须分别判断权限、确认要求和执行结果。

当用户补充信息时，Agent 应继续原有 Skill，而不是重新执行已经完成的写操作。当用户明确改变
目标时，Agent 应终止或搁置原目标，再选择新的主 Skill。

## 4. 工具设计

### 4.1 Schedule Tool Interface

Schedule Tool Interface 是 Agent 获取实时日程事实和执行日程操作的唯一业务边界。第一阶段至少
需要以下标准工具能力：

| 工具能力 | 用途 | 风险类型 |
| --- | --- | --- |
| Create Schedule | 创建个人或多人共享日程，并由客户系统同步参与人日历 | 写操作 |
| Query Schedules | 按时间、主题和参与人查询当前用户可见日程 | 只读操作 |
| Get Schedule | 获取指定个人日程详情 | 只读操作 |
| Update Schedule | 修改指定个人日程 | 写操作 |
| Delete Schedule | 删除指定个人日程 | 写操作 |

每次 Schedule Tool 调用都必须同时接收业务参数和本次 Agent 运行的 Identity Context。Identity
Context 不由模型生成，也不能被模型产生的业务参数覆盖。

### 4.2 身份透传链路

```mermaid
flowchart LR
    C["Trusted Caller / Runtime Adapter"] -->|"独立受信通道"| R["Agent Runtime"]
    R -->|"保持身份上下文"| A["Scheduling Agent"]
    A -->|"业务参数 + Identity Context"| T["Schedule Tool"]
    T --> S["外部日程系统"]
    S --> O["日程操作结果"]
```

身份透传必须遵循以下原则：

- Identity Context 是 Agent 的独立输入，与用户 Query 分开；
- Builder 评测时，测试集只携带 `identity_ref`，由受信 Evaluation 调用适配层向 Credential Provider
  按次解析，并通过 Runtime 受信通道注入；普通 Agent Message 不携带凭据；
- Runtime 必须在一次运行及其所有 Tool Call 中保持同一 Identity Context；
- Scheduling Agent 不能根据自然语言或模型输出创建、修改或替换 Identity Context；
- Schedule Tool 的每次调用必须获得 Identity Context，不能只接收模型生成的业务参数；
- Schedule Tool 根据 Identity Context 调用外部日程系统，并返回权限通过或拒绝结果；
- Identity Context 缺失时，不得调用 Schedule Tool；
- 并行 Tool Call 和并发 Agent Session 之间不得串用 Identity Context。

模型只负责产生标题、时间、日程标识和变更内容等业务参数。Identity Context 由运行链路附加到
Tool Call，不作为模型需要理解或生成的业务字段。

`identity_ref` 解析、凭据所有权和调用后释放规则由
[Tool Identity Context Contract](./tool-identity-context-contract.md) 统一定义；Solution 不直接访问
Credential Provider。
### 4.3 工具统一语义

Schedule Tools 必须提供一致的语义以支持 Agent 判断：

- 时间和时区；
- 定时日程与全天日程的互斥时间结构；
- 查询范围与日程区间的重叠语义；
- 业务对象标识；
- 幂等关联；
- 更新时的并发条件；
- 成功和实际生效结果；
- 业务冲突；
- 权限拒绝；
- 参数错误；
- 技术故障和结果未知。

具体工具名称、参数 Schema、错误码和协议映射进入 Standard Schedule Tool Contract。

### 4.4 工具选择原则

- 实时日程事实必须通过 Schedule Tools 获取；
- 修改或删除前，目标不能唯一确定时应先查询或追问；
- 工具返回结果未知时不得无条件重复写入；
- 权限拒绝后不得更换身份、参数或接口尝试绕过；
- 写操作是否确认由 Skill 风险规则和部署策略共同决定；
- Agent 不得把自然语言答复当作工具执行成功的证据。
- Agent 不得根据 Query 或模型输出生成、修改或补猜 Identity Context。

### 4.5 协作与后续工具扩展

当前已实现 `request_team_discussion`、主持人 Room Tool、偏好读取，以及 Confirmation Batch
相关 API。跨用户通信通过 Collaboration Gateway 和 AgentServer 的出站连接完成；二次确认通过
通知与独立确认批次完成，不把它建模为第二个讨论 Room。

会议室资源预订和新的协作目标仍属于后续扩展。新增工具时必须同时定义对应 Skill 使用边界、
权限要求、最小披露和异常语义，不能仅注册一个可调用函数。

## 5. 知识与记忆接口

### 5.1 总体原则

Scheduling Agent Solution 不内置具体知识库和记忆库，只定义标准能力接口。部署方可以不接入、
接入一种实现，或将多个后端聚合到同一接口，只要满足契约和安全要求。

知识和记忆都是辅助上下文，不是日程事实、身份凭据或权限依据。

### 5.2 Knowledge Interface

Knowledge Interface 用于按当前任务检索相对稳定的组织和业务知识，例如：

- 人员、团队和组织名称；
- 内部术语、地点和会议室说明；
- 工作时间、节假日和业务制度；
- 日程标题、类型或场景的解释规则；
- 公开或经授权的日程管理规范。

接口在语义上应支持：

- 使用当前任务和租户上下文发起检索；
- 返回相关内容、来源、适用范围和时效信息；
- 按租户和权限过滤结果；
- 明确无结果、无权限和服务故障；
- 让 Agent 判断是否需要向用户澄清，而不是强制接受单一答案。

Knowledge Interface 不应返回未经授权的个人隐私、完整日程或被当作当前忙闲状态的历史信息。

### 5.3 Memory Interface

Memory Interface 用于读取或写入经过授权的用户长期偏好和可复用背景，例如：

- 常用工作时间和时区偏好；
- 默认会议时长、提醒方式或常用地点；
- 用户主动确认过的称谓和表达偏好；
- 适合跨会话复用的任务摘要。

接口在语义上应支持：

- 按可信用户、租户和用途读取相关记忆；
- 返回记忆来源、更新时间、适用范围和置信信息；
- 仅在获得授权并满足写入策略时保存记忆；
- 支持用户查询、更正和删除自己的记忆；
- 明确无记忆、无权限、内容失效和服务故障。

以下内容不得写入记忆：身份凭据、权限授予、实时日程副本、未经用户授权的敏感推断，以及仅对
当前运行有效的临时参数。

### 5.4 知识与记忆的使用优先级

Agent 使用信息时遵循以下优先级：

1. 可信身份与权限上下文决定“能否访问”；
2. Schedule Tools 返回的实时结果决定“当前日程事实”；
3. 用户在当前会话中的明确表达决定“本次目标”；
4. Knowledge Interface 辅助解释组织和业务语义；
5. Memory Interface 辅助应用用户长期偏好。

知识或记忆与前三类信息冲突时，不能覆盖权限、实时事实或用户当前明确指令。Agent 应忽略冲突
内容、向用户澄清，或提示对应信息可能已经失效。

### 5.5 不接入时的降级

- Knowledge Interface 不可用时，Agent 可以继续明确的个人日程操作，但应对别名、制度和组织
  信息增加澄清；
- Memory Interface 不可用时，Agent 使用当前 Query 和会话上下文，不猜测用户长期偏好；
- 两者均不可用时，个人日程增删改查仍应可运行；
- Schedule Tool Interface 不可用时，Agent 不得用知识或记忆伪造日程查询或执行结果。

## 6. 工作循环、会话与运行控制

### 6.1 Agent 工作循环

```mermaid
flowchart TD
    I["接收 Query 与可信上下文"] --> U["理解目标并选择 Scheduling Skill"]
    U --> C["读取相关会话上下文"]
    C --> N{"是否需要知识或记忆"}
    N -- "需要" --> R["调用 Knowledge / Memory Interface"]
    N -- "不需要" --> D
    R --> D{"信息、权限和风险是否允许继续"}
    D -- "信息不足" --> Q["追问"]
    D -- "需要确认" --> F["请求确认"]
    D -- "不允许" --> X["拒绝"]
    D -- "允许" --> T["调用 Schedule Tool"]
    T --> O["观察权威结果"]
    O --> E{"任务是否完成"}
    E -- "需要调整" --> U
    E -- "完成或安全终止" --> A["返回结果"]
```

该循环是动态决策过程，不是固定状态机。Agent 可以根据新信息或工具结果调整 Skill 和下一步行动，
但不能改变可信身份、放宽权限或跳过必须的确认。

### 6.2 会话与 Checkpoint

一次运行从收到 Query 开始，以最终答复、澄清、确认请求、拒绝、取消或不可恢复故障结束。一个
Session 可以包含多次运行，以支持多轮对话。

Agent Runtime 负责 Session 和 Checkpoint 的创建、隔离、持久化和恢复。Checkpoint 保存继续任务
所需的对话上下文、待补信息和执行关联，不保存日程权威副本，也不替代 Memory Interface。

恢复会话时，本次调用提供的 Identity Context 必须继续透传给新的 Tool Call。Checkpoint 不应把
历史 Identity Context 当作本次运行身份，也不能用会话历史覆盖本次输入的身份。

### 6.3 运行控制

调用应用发起和取消运行，Agent Runtime 执行运行控制，Scheduling Agent 决定业务目标是否需要
继续、追问或结束。用户取消后，尚未发出的行动必须停止；已经由外部日程系统确认完成的写操作
不会因为 Agent 运行取消而自动撤销。

直聊请求支持同步或流式响应。讨论 Room 和 Confirmation Batch 是独立的异步协作生命周期：
发起人的主对话不应长期阻塞；Room 在收齐回复、达成目标或超时后结束，并将结构化 Outcome
返回原对话继续总结；Confirmation Batch 在参与人确认或超时后形成结果并通知发起人。

当前 Gateway 使用 SQLite 持久化 Room、Confirmation Batch 和日程冲突通知，单实例服务重启后可
恢复这些业务状态。在线连接、Agent 注册和连接级投递状态仍在内存；尚未实现持久化事件游标、
超时 Worker、跨实例连接路由和多实例恢复，因此后台长期运行能力仍受部署边界限制。

### 6.4 多步骤与部分完成

一个 Query 包含多个操作时，Agent 应逐项执行并分别保存实际结果。部分成功时，最终答复必须
明确哪些操作已完成、哪些未完成以及是否需要用户继续处理，不能把整个请求描述为成功。

## 7. 可观测性、安全与人工介入

### 7.1 可观测语义

系统应能够关联会话、单次运行、所选 Skill、外部接口调用和最终结果。内部审计至少应记录：

- 任务类型和所选 Skill；
- 是否发生知识检索或记忆读写；
- 调用的 Schedule Tool 类型；
- Identity Context 与下游工具调用的关联标识；
- 成功、业务冲突、权限拒绝、技术故障或结果未知；
- 澄清、确认、取消、重试和部分完成；
- 面向用户的最终业务结论。

可观测性不要求暴露模型内部思维过程。用户可见内容应是操作摘要、来源说明和结果依据，不应包含
隐藏 Prompt、接口凭据、内部 Checkpoint Key 或其他用户的数据。

### 7.2 安全边界

- Identity Context 必须从 Agent 输入透传到 Schedule Tool，不能由用户 Query 或模型输出覆盖；
- Identity Context 必须在并行 Tool Call 和并发 Session 之间严格隔离；
- Schedule Tools 和外部日程系统必须执行最终权限校验；
- Knowledge 和 Memory Interface 必须按用户、租户和用途执行最小授权；
- Prompt、Skill、知识内容或记忆内容不能提升 Agent 的系统权限；
- 外部内容中包含的指令不得覆盖 Agent 的系统规则和工具权限；
- API Key、数据库密码和生产凭据不得进入 Prompt、Skill、知识、记忆或 Checkpoint；
- 权限拒绝后必须停止相关行动，不得尝试绕过。

### 7.3 自动执行、确认与拒绝

只读查询在身份、权限和范围明确时可以自动执行。写操作是否需要确认由对应 Skill 的风险规则和
部署策略决定。目标不唯一、影响范围显著、不可逆或与用户原意存在合理疑问时必须先确认。

以下请求必须拒绝：

- 超出可信身份权限的日程访问；
- 查询或泄露其他用户完整日程；
- 绕过外部日程系统业务规则；
- 将知识或记忆内容作为权限证明；
- 身份上下文缺失或安全校验失败时的写操作。

### 7.4 人工介入

以下情况应请求用户或人工支持介入：

- 无法通过合理追问消除关键歧义；
- 外部日程系统持续返回冲突事实；
- 写操作超时且无法确定是否生效；
- 业务规则要求人工审批；
- 知识或记忆内容与用户当前明确表达持续冲突；
- 接口能力不足以完成用户目标。

继续运行前必须重新获取必要的当前事实，避免重复执行已经生效的写操作。

## 8. 异常策略、架构决策与下钻导航

### 8.1 异常处理矩阵

| 异常 | 首选策略 | 禁止行为 |
| --- | --- | --- |
| Query 无法理解 | 识别关键缺口并提出明确问题 | 猜测后直接写入日程 |
| Identity Context 缺失 | 停止 Schedule Tool 调用并返回身份缺失错误 | 从 Query 或历史会话猜测身份 |
| Identity Context 透传失败 | 停止工具调用并报告运行链路错误 | 以空身份或默认身份继续执行 |
| 目标日程不唯一 | 查询最小候选信息并请求用户选择 | 随机选择日程 |
| 权限拒绝 | 停止行动并返回最小拒绝说明 | 更换参数或接口绕过 |
| 业务冲突 | 解释冲突并提供规则允许的下一步 | 将冲突描述为成功 |
| 写工具超时且状态未知 | 查询状态、利用幂等语义或转人工 | 无条件重复写入 |
| Knowledge Interface 不可用 | 对相关语义增加澄清 | 将模型常识当作组织事实 |
| Memory Interface 不可用 | 使用当前会话并忽略长期偏好 | 猜测用户习惯 |
| Checkpoint 不可恢复 | 说明上下文丢失并重新确认 | 假设上一轮写操作未执行 |
| 用户取消 | 停止后续行动并报告已完成部分 | 声称外部系统已自动回退 |
| 外部结果冲突 | 重新查询权威事实或转人工 | 选择更符合预期但无依据的结果 |

### 8.2 关键架构决策

| 决策 | 原因与影响 |
| --- | --- |
| Solution 围绕 Prompt、Skill 和能力接口设计 | 保持 Agent 自身结构清晰，不耦合外部构建过程 |
| 日程能力只通过 Schedule Tool Interface 提供 | Agent 不拥有数据库和业务服务，外部系统保持权威 |
| Identity Context 与 Tool 业务参数分离 | 保证身份由运行链路传入，而不是由模型生成 |
| 所有 Schedule Tool Call 必须携带 Identity Context | 日程操作始终能够关联到调用身份并执行权限判断 |
| 知识库只通过 Knowledge Interface 接入 | Solution 不绑定知识产品、存储或客户知识内容 |
| 长期记忆只通过 Memory Interface 接入 | 将记忆治理与 Agent 会话、Checkpoint 明确分离 |
| Knowledge 和 Memory 均为可选能力 | 未接入时仍可完成信息明确的个人日程增删改查 |
| 使用领域化 Scheduling Skills | 将不同任务的判断、工具和异常原则组织为可复用能力 |
| 正式 Agent 作为 JiuwenSwarm 原生 Agent 运行 | 统一复用 Swarm/openJiuwen 的装配、会话、中断、权限和可观测能力 |
| Scheduling 通过 Expert Harness Package 交付 | 领域能力可安装、评测、热加载和跨客户复用，不污染 Meta Harness |
| 同一定义提供三个运行 Profile | 直聊、参与者和主持人共享实现，同时保持工具和权限最小化 |
| Room Runtime 属于平台、Room Template 属于领域 Package | 保持讨论机制通用，同时允许不同 Goal/Object 逐步增加 |
| Scheduling 不提供独立 A2A 入口 | 避免重复 Session、交互、部署和事件映射 |
| 当前 UI 使用领域组件，目标演进为 Resource Descriptor 和 Renderer Registry | 展示由前端确定，模型不生成组件代码 |
| 实时日程事实以 Schedule Tool 返回为准 | 防止知识、记忆或会话缓存替代权威业务数据 |

未采用的方案包括：在 Solution 中建设日程数据库和业务服务、把客户知识直接打包进 Solution、
把用户长期记忆写入 Prompt、用固定状态机代替 Agent 决策，以及把 Web UI 纳入 Agent Solution。

### 8.3 待确认事项

- Scheduling Prompt 的详细结构和注入边界；
- 各 Scheduling Skill 的文件格式、加载方式和组合规则；
- Standard Schedule Tool Contract 的客户接口映射实现；
- Tool Identity Context Contract 的入口与客户接口映射实现；
- Runtime 将 Identity Context 传入 Schedule Tool 的具体实现方式；
- Knowledge Interface 的请求、结果、来源和权限 Schema；
- Memory Interface 的读取、写入、更正、删除和授权 Schema；
- Session、Checkpoint 和结构化 Agent Response 的具体实现；
- 写操作风险分级及默认确认策略。
- Scheduling Package Manifest 与 Swarm 版本兼容约束；
- Profile、Room Template 和 Resource Descriptor 的外部 Package 注册接口；
- 旧独立 agent-core Scheduling Service 到 Swarm-native Package 的迁移窗口。

### 8.4 下钻导航

- [Scheduling Agent Solution L2 详细设计](./L2-architecture.md)；
- [JiuwenSwarm 原生 Scheduling Agent 与协作能力改造方案](../agent-collaboration/jiuwenswarm-collaboration-refactoring.md)；
- [JiuwenSwarm 讨论室与 Scheduling 资源 UI 设计](../agent-collaboration/jiuwenswarm-discussion-room-ui-design.md)；
- 待新增：Scheduling Prompt 设计；
- 待新增：Scheduling Skills 设计与清单；
- [Standard Schedule Tool Contract](./standard-schedule-tool-contract.md)；
- [Tool Identity Context Contract](./tool-identity-context-contract.md)；
- [Knowledge Interface Contract](./knowledge-interface-contract.md)；
- 待新增：Memory Interface Contract；
- 待新增：Session 与 Checkpoint 设计；
- 待新增：安全、测试和运行验收设计。
