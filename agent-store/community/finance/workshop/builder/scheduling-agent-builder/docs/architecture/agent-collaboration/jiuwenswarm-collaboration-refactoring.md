# JiuwenSwarm 原生 Scheduling Agent 与协作能力改造方案

## 1. 文档目标

本文定义 Scheduling Agent 从独立 agent-core 服务迁移为 JiuwenSwarm 原生 Agent 后的目标架构、扩展边界和实施顺序。

核心决策：

- Scheduling Agent 使用 openJiuwen Harness/Spec 装配机制构造，并运行在 JiuwenSwarm Agent Runtime 中；
- Scheduling 领域能力通过 Expert Harness Package 交付，不写入 Swarm 通用内核；
- 用户直聊、讨论室参与者和讨论室主持人是同一 Scheduling Agent Definition 的不同 Profile；
- Swarm 与本地 Scheduling Agent 的主链路不再使用 A2A；
- Scheduling Agent 不再提供独立 A2A 服务；JiuwenSwarm 自身的通用 A2A 能力不属于该领域包；
- Room Runtime、跨用户通知、通用 Human-in-the-loop 和 UI Resource Renderer 属于 Swarm 平台能力；
- 日程适配、日程规则、Room Template 和日程 UI 资源属于 Scheduling 扩展。

### 1.1 当前落地状态

当前代码已经完成 Swarm-native Package 和 Profile 装配，直聊主链不再把 Scheduling Agent 配置为
内部 A2A Tool。多人协调已经具备可运行闭环，但与本文件的最终目标仍有一项关键差异：

- 当前由 `GatewayCollaborationProvider`创建 `scheduling_availability.v1` Room、邀请参与人、
  处理结构化回复、更新矩阵并形成首轮结论；
- AgentServer 已通过 Gateway WSS 接收邀请，并为每个 Room 使用隔离、只读的参与人 Agent/Session；
- `room_host` Profile、主持人 Skill 和四个受控 Room Tool 已可装配；
- Room 事件驱动恢复 Host Session、主持人自然语言解析与定向补问尚未替换 Provider 主链；
- 二次确认已作为独立 Confirmation Batch 实现，不是第二个 Room。

## 2. 总体架构

```mermaid
flowchart LR
    U["企业用户"] --> UI["JiuwenSwarm 对话与资源 UI"]
    UI --> RT["JiuwenSwarm Agent Runtime"]
    RT --> SA["Scheduling Agent Instance"]
    HP["Scheduling Expert Harness Package"] --> SA
    HP --> DP["direct / room_participant / room_host Profiles"]
    SA --> ST["Schedule Tools"]
    ST --> AD["Customer Schedule Adapter"]
    AD --> CS["客户日程系统"]
    SA --> RR["Room Runtime"]
    RR --> GW["Collaboration Gateway"]
    GW --> OS["Room Object Store"]
    GW --> NT["Notification Router"]
    UI --> UR["UI Resource Renderer Registry"]
    UR --> CAL["Schedule / Calendar Renderer"]
    UR --> MAT["Availability Matrix Renderer"]
    UR --> ROOM["Room Workspace Renderer"]
```

内部主链路为 Runtime 内调用和 Room Event，不再把 Scheduling Agent 包装成 Swarm 的远程 A2A Tool。这样可以直接复用 Swarm 的 Session、流式事件、Interrupt/Resume、Skill、Rail、权限和可观测能力。

## 3. 构造模型

### 3.1 Agent Definition

Scheduling Agent 不是新的 Runtime，而是一份可装配定义：

```text
SchedulingAgentDefinition
├── base prompt
├── scheduling skills
├── tool provider specs
├── rail provider specs
├── runtime profile
├── adapter bindings
└── UI resource declarations
```

Builder 构建、评测和发布的是该定义及其客户适配，不复制或修改 Swarm Agent Loop。

### 3.2 运行 Profile

| Profile | 使用场景 | 主要工具 | 权限边界 |
| --- | --- | --- | --- |
| `direct` | 用户在主对话中管理日程 | 日程增删改查、发起讨论、结果展示 | 可按用户授权执行写操作 |
| `room_participant` | 代表当前用户回复其他 Agent 的询问 | 查询本人忙闲、回复 Room、请求本人决策 | 默认无日程写权限 |
| `room_host` | 主持讨论并维护 Room Object | 读取 Object、定向询问、记录回复、提交总结 | 只能通过 Room Command 更新 Object |

三个 Profile 共享领域模型、Adapter 和基础 Skill；装配时切换 Prompt 片段、ToolSet 和 Rail，不维护三套 Agent 代码。

## 4. SDK、Package 与源码边界

### 4.1 Expert Harness Package 承载

以下能力通过 SDK/Spec 和 Harness Package 实现：

- Scheduling Prompt 与 Skills；
- Schedule Tools 和客户 Schedule Adapter；
- `direct`、`room_participant`、`room_host` Profile；
- Scheduling Tool/Rail Provider；
- Room Template、Goal Schema、Object Schema 和完成判定配置；
- 日程权限规则和最小披露规则；
- Resource Descriptor，例如 `schedule`、`calendar`、`availability_matrix`；

Package 使用 JiuwenSwarm 现有 `load_harness_config()` 热加载链路注入 Tools、Skills 和 Rails。Scheduling 不应长期硬编码到 `jiuwenswarm/agents/swarm/providers` 内；若需内置发行，也应保持相同 Package 接口。

### 4.2 Swarm 通用源码改造

第一版需要在 Swarm 补充以下通用能力：

1. `RoomRuntime`：Room 生命周期、成员、主持人、Goal、Object、超时和事件驱动恢复；
2. `RoomTemplateRegistry`：由扩展注册 Room 类型，不在 Runtime 写死日程矩阵；
3. `InteractionRuntime`：统一的 input、selection、decision、notification 与 resume 语义；
4. `NotificationRouter`：按可信 `tenant_id + user_id` 投递跨用户通知并支持离线、超时和幂等；
5. `ResourceRendererRegistry`：前端根据 `resource_type` 选择已注册 Renderer；
6. 可信运行上下文注入：Session、Room、用户身份和服务 Client 只能由 Runtime 注入 Provider；
7. Package 扩展点：允许外部 Package 注册 Profile、Room Template 和 Resource Descriptor。

这些改造必须保持领域无关。Swarm源码中可以出现 `RoomObject`、`RoomTemplate` 和 `ResourceRenderer`，不应出现 `MeetingAvailabilityTable` 或具体客户日历字段。

### 4.3 不改造的部分

- 不重写 openJiuwen Agent Loop；
- 不复制 Session、Checkpoint、Interrupt 或 Tool 生命周期；
- 不把 Collaboration Gateway 合并进 Agent；
- 不让模型生成前端组件代码；
- 不要求普通本地 Agent 通过 A2A 相互调用；
- 不让 Room Object 成为自然语言聊天记录的投影缓存。

## 5. Room Runtime

### 5.1 通用对象

```text
Room
├── room_id / template_id / tenant_id
├── initiator / host_agent / members
├── goal_ref
├── object_ref
├── status / deadline / version
└── outcome_ref
```

Goal 是创建 Room 时固定的目标定义；Runtime State 只保存执行状态，不保存 Goal 本体。Room Object 是可变协作成果，由 Template 定义 Schema 和允许的 Command。

### 5.2 更新边界

Agent 不直接修改数据库 JSON，也不提交完整 Object 替换。主持人调用 Template 暴露的语义化工具：

```text
read_room_object
record_participant_response
ask_room_participant
submit_room_summary
```

Tool 将调用转换为带预期版本的 Room Command；Room Runtime 校验角色、Schema、状态迁移和幂等键后原子更新 Object，并重新运行确定性派生计算。

参与者 Agent 只能发送回复或请求自己的用户决策，不能调用 Object 更新命令。主持人负责理解自然语言回复并填写 Object；模板允许增加专用解析器，但最终写入仍经过相同 Command 校验。

### 5.3 日程协调模板

Scheduling Package 第一版注册一个 Room Template，并定义一个独立的确认批次资源：

| Template | Goal | Object | 完成条件 |
| --- | --- | --- | --- |
| `scheduling_availability.v1` | 收集候选 Slot 下所有参与人的忙闲信息 | Slot × Participant 矩阵 | 全部已答，或超时后对现有回复总结 |
| `confirmation_batch.v1`（非 Room） | 询问发起人选定的忙碌单元格是否仍可参加 | 已关闭矩阵快照及 Confirmation Request | 被选对象已答，或请求超时 |

矩阵状态保持单一含义：`available`、`busy`、空置。首次收集完成后 Room 保存结论并关闭，矩阵转为只读。二次确认由独立 Confirmation Batch引用该矩阵快照；参与人点击“可以参加”只覆盖本批次的有效可参加状态，不回写原始 Cell；点击“不参加”或超时也不改变原始事实。

## 6. Human-in-the-loop

### 6.1 同用户同步交互

主对话中需要当前用户补充、选择或决策时，Agent 使用 Swarm原生 Interrupt/Resume：

```text
Agent invokes interaction
→ Runtime emits input-required event
→ frontend renders registered interaction view
→ user submits structured value
→ Runtime validates and resumes the same Agent task
```

交互返回值是被暂停工具调用的结果，不伪装成一条新的自然语言用户消息。

### 6.2 跨用户异步决策

二次确认既不长期暂停发起人的主对话 Task，也不延长讨论 Room 生命周期。发起人对话卡片创建 Confirmation Batch，经 Notification Router投递给参与人：

```text
initiator creates confirmation batch from a closed Room snapshot
→ participant receives decision notification
→ participant chooses attend / decline
→ Notification Router records decision
→ batch recomputes effective common slots without mutating the Room matrix
→ initiator conversation card and global notification receive the result
```

参与人的选择优先：“能参加”即视为该 Slot 可参加。是否需要调整其原冲突日程是后续独立任务，不得反向改变已经提交的参会决定。

## 7. UI Resource

Agent 返回稳定的资源引用，不返回 JSX、组件名或任意布局：

```json
{
  "resource_type": "availability_matrix",
  "resource_id": "room-object-123",
  "view_hint": "summary"
}
```

前端 `ResourceRendererRegistry` 根据 `resource_type` 加载已安装 Renderer。第一版内置或随 Scheduling UI 模块交付：

- `schedule`：日程结果卡片；
- `calendar`：详细日历视图；
- `room`：讨论室工作区；
- `availability_matrix`：时间协同表；
- `decision_request`：二次确认通知卡片。

资源数据由后端按当前用户权限读取，浏览器不得直接持有 Gateway 或日程系统凭证。

## 8. Builder 输出

Builder 的目标交付物调整为：

```text
scheduling-agent-solution/src/scheduling_agent_solution/
├── manifest.json
├── package.py
├── profiles.py
├── swarm_extension/
│   └── extension.py
├── harness/
├── prompt/
│   ├── direct.md
│   ├── room_participant.md
│   └── room_host.md
├── skills/
│   ├── request_team_discussion/
│   └── coordinate_group_meeting/
├── tools/
├── room_tools.py
├── preferences.py
└── skill_scripts.py
```

`manifest.json` 描述 Package；`SchedulingAgentProfileExtension`负责把 Profile 和能力注册到
JiuwenSwarm。Builder 在候选 Swarm Runtime 中加载 Package、执行评测并导出，不复制 Agent Loop。

## 9. 迁移收尾

### 阶段一：Package 化

1. 抽取 Scheduling Prompt、Skills、Tools 和 Adapter；
2. 定义 Agent Definition 与三个 Profile；
3. 在 Swarm 单 Agent 模式装配 `direct` Profile；
4. 删除旧 agent-core 服务、Scheduling A2A 入口和对应回归链路。

### 阶段二：通用平台扩展点

1. 实现 Room Template/Runtime；
2. 将结构化 ask-user 提升为通用 Interaction Runtime；
3. 实现 Notification Router；
4. 实现 Resource Renderer Registry。

### 阶段三：迁移讨论室

1. 注册两个 Scheduling Room Template；
2. 启用 `room_host` 和 `room_participant` Profile；
3. 迁移时间协同表和二次确认；
4. 将旧 Collaboration Runtime 降级为兼容层或移除重复逻辑。

### 阶段四：切换主链路

1. Builder 评测目标切换为 Swarm-native Package；
2. 用户入口停止通过 A2A 调用本地 Scheduling；
3. 完成数据、Trace 和会话验证后下线旧独立进程。

## 11. 验收标准

- Scheduling Agent 能作为 Swarm 原生 Agent 完成个人日程增删改查；
- 三个 Profile 由同一 Agent Definition 装配并具有不同最小权限；
- Scheduling Agent 不启动独立 Runtime/A2A 服务；
- Room Goal、Object、Runtime State 和 Outcome 职责清晰；
- 主持人可定向询问并通过受控 Command 更新 Room Object；
- 二次确认由发起人选择 Cell、参与人本人决策；
- 超时后基于现有回复形成结论，不无限等待；
- UI 根据 Resource Descriptor 渲染，不依赖模型生成组件；
- Scheduling Package 可被 Builder 安装、评测、导出和重新加载；
- Swarm 内核不包含日程专属 Goal、Object Schema 或客户系统实现。
