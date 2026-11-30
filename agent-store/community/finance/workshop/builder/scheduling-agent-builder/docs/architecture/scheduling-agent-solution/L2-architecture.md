# Scheduling Agent Solution L2 详细设计

## 1. 文档目标与范围

本文将《Scheduling Agent Solution L1 架构》细化为基于 JiuwenSwarm 与 openJiuwen Harness/Spec 的实现设计。

Solution 定义日程领域能力，以及作为固定个人 Scheduling Agent 参与临时协作讨论所需的运行适配：

- Scheduling Prompt；
- Scheduling Skills；
- 五类 Schedule Tools；
- Schedule Tool 输入输出契约；
- Identity Context 到 Schedule Tool 的透传规则；
- 客户日程系统接入适配边界。
- `request_team_discussion` Room Tool；
- `direct`、`room_participant`、`room_host` 三种 Agent Profile；
- Scheduling Room Template、Room Object Command 与完成判定；
- UI Resource Descriptor；

第一阶段采用单日历模型：一个有效身份在客户 IT 系统中只对应一个个人工作日历。Solution 不建模 Calendar 实体，也不允许 Agent 选择日历或用户。

Agent 运行、模型调用、工具调度、多轮上下文、Checkpoint、Interrupt/Resume、流式输出、知识检索和长期记忆复用 JiuwenSwarm/openJiuwen。Solution 不重新实现这些框架能力，也不包含 Web UI、日程数据库、个人日程业务服务、Room Runtime 或 Collaboration Gateway。Room Runtime属于Swarm平台能力，Gateway是同级独立部署项目。

### 1.1 当前实现边界

本文同时描述目标架构和当前落地，阅读时以本节为准区分：

- 已实现：`SchedulingAgentProfileExtension`、`direct`/`room_participant`/`room_host` Profile、
  Profile 级 Prompt/Skill/Tool 装配、用户偏好、日程 CRUD、知识检索和会议协调 Skill 脚本；
- 已实现：`scheduling_availability.v1` Goal/Object/Runtime/Outcome、Availability Matrix 的确定性计算、
  Gateway Object API、讨论卡片/协同表，以及独立 Confirmation Batch 和跨用户通知；
- 当前主链：`direct -> RequestTeamDiscussionTool -> GatewayCollaborationProvider`。Provider 仍负责
  创建 Room、邀请成员、处理回复、更新矩阵和形成首轮结论；
- 已预留：`room_host` Profile 和四个受控 Room Tool 可以装配，但 Room 事件恢复 Host Session、
  主持人逐条解析自然语言回复和定向补问尚未替换当前 Provider 主链；
- 当前存储：Gateway 通过 `GatewayStateDatabase` 使用 SQLite 持久化 Room、Confirmation Batch 和
  日程冲突通知；在线连接和 Agent 注册仍保存在单进程内存。PostgreSQL Outbox、持久化事件游标、
  超时 Worker、跨实例连接路由和多实例恢复属于后续。

## 2. 复用原则与技术基线

| 能力 | 使用方式 | Solution 是否自定义 |
| --- | --- | --- |
| Agent | openJiuwen Deep Agent/Harness Spec 构造结果 | 否 |
| Agent 配置 | Scheduling Agent Definition + Profile | 是，属于交付定义 |
| 运行入口 | JiuwenSwarm Agent Runtime | 否 |
| 请求 | Swarm Runtime request/session context | 否 |
| 同步/流式执行 | JiuwenSwarm/openJiuwen Runner | 否 |
| 会话 | `AgentSession` | 否 |
| 多轮上下文 | `ContextEngine` | 否 |
| Checkpoint | openJiuwen Checkpointer | 否 |
| 交互与中断恢复 | AgentSession interaction、Agent interrupt | 否 |
| Skill | `BaseAgent.register_skill(...)` | 使用框架格式编写日程 Skill |
| Tool | `Tool`、`ToolCard`、Pydantic 输入 Schema | 使用框架基类编写日程 Tool |
| Tool 调度与生命周期 | AbilityManager 与 Tool Call callbacks | 否 |
| 流式响应 | openJiuwen `OutputSchema` 和 Runtime SSE | 否 |
| 知识 | openJiuwen Retrieval/Knowledge 能力 | 否，只配置和接入 |
| 长期记忆 | openJiuwen Memory/MemoryProvider 能力 | 否，只配置和接入 |
| 日程接口 | Schedule Tool Contract | 是，属于领域契约 |
| 身份透传 | AgentSession 参数到 Schedule Tool | 是，属于安全接入约定 |
| Room | Swarm `RoomRuntime` / `RoomTemplateRegistry` | 只定义 Scheduling Template |
| 用户交互 | Swarm `InteractionRuntime` | 只发起领域交互请求 |
| UI Resource | Swarm Resource API/Renderer Registry | 只声明类型和实现领域 Renderer |

实现语言为 Python，使用 openJiuwen Harness/Spec 和 JiuwenSwarm Expert Harness Package API，不依赖 legacy Agent API。依赖版本和所需平台能力由 Package Manifest 固定。

## 3. 总体结构

```mermaid
flowchart LR
    Q["Swarm Request"] --> S["AgentSession"]
    PKG["Scheduling Harness Package"] --> SPEC["Agent Definition + Profile"]
    SPEC --> A["Scheduling Agent Instance"]
    S --> A
    A --> T["Schedule Tools"]
    T --> C["Customer Schedule Adapter"]
    A -. "按配置使用" .-> K["openJiuwen Knowledge"]
    A -. "按配置使用" .-> M["openJiuwen Memory"]
    A --> O["Runner result / Resource Descriptor"]
    S --> CP["ContextEngine / Checkpointer"]
    A --> CT["request_team_discussion"]
    CT --> GP["GatewayCollaborationProvider（当前）"]
    GP --> G["Collaboration Gateway"]
    G --> P["隔离的参与人 Agent/Session"]
    G -. "目标演进" .-> RR["Swarm Room Runtime"]
    RR -.-> H["room_host Profile"]
```

运行主链不增加自定义 Agent Runtime、会话管理器或响应层。Room Object由Room Repository持久化，不写入私人Agent Checkpoint；Agent只通过Room Command更新它。

## 4. 建议代码结构

```text
scheduling-agent-solution/
├── pyproject.toml
├── src/scheduling_agent_solution/
│   ├── manifest.json
│   ├── package.py
│   ├── profiles.py
│   ├── factory.py
│   ├── identity.py
│   ├── preferences.py
│   ├── user_context.py
│   ├── collaboration_gateway_client.py
│   ├── gateway_collaboration.py
│   ├── collaboration_participant.py
│   ├── room_sessions.py
│   ├── room_tools.py
│   ├── skill_scripts.py
│   ├── swarm_extension/
│   │   └── extension.py
│   ├── harness/
│   ├── prompt/
│   │   ├── direct.md
│   │   ├── room_participant.md
│   │   └── room_host.md
│   ├── skills/
│   │   ├── request_team_discussion/SKILL.md
│   │   └── coordinate_group_meeting/SKILL.md
│   └── tools/
│       ├── models.py
│       ├── adapter.py
│       └── schedule_tools.py
└── tests/
    ├── unit/
    └── integration/
```

不设置自定义 `runtime/request.py`、`runtime/response.py`、`session_factory.py`、Knowledge Port、Memory Port 或第二套 Agent Loop。框架接入所需的少量转换放在 Provider 或 Package 配置中，不形成另一套运行抽象。

## 5. Runtime、Session 与身份透传

### 5.1 使用框架请求

JiuwenSwarm调用入口直接接收Runtime提供的消息和受信请求上下文。Solution不再定义`SchedulingRequest`。

Runtime调用适配层负责：

1. 从 Runtime 已校验的受信入口元数据取得本次 Identity Context；不得从 Query、Message Part 或
   模型可见 Data Part 读取凭据；
2. 使用Swarm会话标识建立当前`AgentSession`；
3. 将 Identity Context 放入 Session 参数；
4. 调用Swarm/openJiuwen Runner；
5. 将框架输出、Interrupt和Resource Descriptor转换为Swarm标准事件。

身份如何获取和认证不属于 Solution；Solution 只要求进入运行链路时已经存在可用身份。Builder
评测场景中，受信 Evaluation 调用适配层根据 `identity_ref` 按次访问 Test Credential Provider，
Runtime 再把得到的 Secret 转换为请求级 Identity Context；详细边界见
[Tool Identity Context Contract](./tool-identity-context-contract.md) §2。

### 5.2 Identity Context

Identity Context 是入口与客户 Schedule Adapter 共同遵循的接入契约，不要求 Agent 理解其中的身份信息。第一阶段只支持透传 HTTP `Cookie` 和 `Authorization`。

建议最小 Schema：

```python
class IdentityContext(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")

    authorization: SecretStr | None = None
    cookie: SecretStr | None = None
```

`authorization` 和 `cookie` 保存对应 Header 的原始值，至少一个非空。二者均按敏感信息处理，不能进入模型上下文、ToolCard、日志、Trace、Session state 或 Checkpoint。

Identity Context 不得从 Query、模型输出、历史消息或默认值生成。具体约束见 [Tool Identity Context Contract](./tool-identity-context-contract.md)。

`identity_ref` 不是 Identity Context 的字段，也不得传入 Tool。它只存在于 Builder 测试 Case 和
受信调用适配层，完成凭据解析后即不再向 Solution 传播。
### 5.3 Session 参数绑定

openJiuwen 的 `AgentSession.envs` 是 Session 随身携带的参数集合，不是操作系统环境变量。使用固定键承载本次运行身份：

```python
SESSION_IDENTITY_CONTEXT_KEY = "scheduling.identity_context"
```

Runtime为每次运行创建带当前身份参数的`AgentSession`，并使用相同会话标识让框架恢复多轮上下文。下面代码仅表达绑定语义，具体构造由Swarm Runtime负责：

```python
session = create_agent_session(
    session_id=runtime_context.session_id,
    envs={SESSION_IDENTITY_CONTEXT_KEY: identity_context},
    card=agent.card,
)

runtime_context.bind_agent_session(session)
```

不得把身份写入Agent单例配置、模块全局变量、模型输入、Session state或Checkpoint。恢复同一会话时，当前请求身份始终重新绑定。

### 5.4 Tool 调用链

openJiuwen AbilityManager 调用工具时会将当前 Session 作为关键字参数传入 `Tool.invoke(inputs, session=session)`。Schedule Tool 从 Session 参数读取身份：

```mermaid
sequenceDiagram
    participant Runtime
    participant Session as AgentSession
    participant Agent as Scheduling Agent Profile
    participant Tool as Schedule Tool
    participant Adapter as Schedule Adapter

    Runtime->>Session: 绑定当前 Identity Context
    Runtime->>Agent: invoke(..., session)
    Agent->>Tool: invoke(business_inputs, session=session)
    Tool->>Session: get_env("scheduling.identity_context")
    Tool->>Adapter: operation(business_inputs, identity)
    Adapter-->>Tool: authoritative result
    Tool-->>Agent: structured tool result
```

Identity Context 缺失或类型不合法时，Schedule Tool 必须在调用 Adapter 前失败，因为此时无法满足下游调用契约。该检查只是参数完整性检查，不是身份认证或权限判断。

## 6. Agent 装配

### 6.1 使用 Harness/Spec 装配

Solution不定义第二套Runtime配置。Package通过Agent Definition声明基础Prompt、Skills、Tool/Rail Provider和Profile；JiuwenSwarm在构建期将其合入Deep Agent/Harness Spec并注入可信Build Context。

```text
manifest.json + package.py
→ SchedulingAgentProfileExtension
→ select profile
→ merge ToolSpec / RailSpec / Skill visibility
→ inject tenant, user, room and service handles
→ build Scheduling Agent instance
```

Profile参数必须可序列化；日程Client、RoomClient、身份和Session等活句柄只能由Runtime Context注入，不进入Package Schema或模型上下文。

Collaboration Gateway 不放入本目录，单独实现和部署：

```text
agent-collaboration-gateway/
├── pyproject.toml
├── src/agent_collaboration_gateway/
└── tests/
```

LLM、Embedding、Reranker和服务端点使用Swarm部署配置与Secret注入。仓库只提交无凭据的示例配置；模型参数、API Key和服务地址不得硬编码到Factory、Prompt、Skill或测试数据。是否流式执行由Swarm调用入口决定，不增加Scheduling私有的`stream`配置。

### 6.2 Factory 职责

Factory 只负责：

1. 读取Scheduling Agent Definition并选择Profile；
2. 生成或补全ToolSpec、RailSpec和Skill可见性；
3. 注册五类Schedule Tools、Knowledge能力和`request_team_discussion`；
4. 声明Scheduling Room Template和UI Resource类型；
5. 绑定Schedule Adapter等Provider配置；
6. 返回可由JiuwenSwarm构建的Spec。

Agent实例可以复用；包含Identity Context的AgentSession按请求创建。Factory不得创建全局用户身份、共享Room可变状态或独立Runner。

### 6.3 三种协作 Profile

`direct`处理用户主对话和日程写操作；`room_host`在Room事件触发时主持讨论并通过受控Command维护Object；`room_participant`代表当前用户查询本人忙闲并回复主持人。三者由同一Agent Definition装配，但Session和ToolSet隔离：

```text
direct_session_id = user_session_id
room_host_session_id = room_id + ":host:" + host_agent_id
room_participant_session_id = room_id + ":participant:" + agent_id
```

Room Session不复用私人Scheduling Session，不读取其模型历史，也不能把Room消息写回私人Checkpoint。`room_participant`默认只开放日程查询/详情和Room回复能力；会议创建、修改和删除仍由`direct`在得到结论后重新查询权威事实并执行。

发起讨论时，`direct`调用`request_team_discussion`。当前实现由
`GatewayCollaborationProvider`根据`scheduling_availability.v1`初始化Goal和Object，邀请成员、
处理回复、更新矩阵并提交首轮总结；AgentServer 通过Gateway WSS接收邀请，为每个Room创建隔离、
只读的参与人Agent/Session。目标实现再由Room Runtime消费事件并恢复`room_host` Session，
逐条处理回复、定向补问和提交总结；该切换尚未完成。

主持人可以理解成员自然语言回复，也可以使用专用解析模块；写入必须转换为`record_participant_response`等语义化Room Command。Runtime校验participant、slot、expected_version和idempotency_key，拒绝未知ID和无权限更新。共同时间和完成度始终由确定性代码从Object计算。

会议选时请求的规范字段是`candidate_slots`，每项包含`id/start_at/end_at/timezone`。正式Outcome中的`selected_candidate`返回完整候选对象，供`direct`安全创建日程。

用户日程凭证不得通过Room消息、Gateway Directory或Resource Descriptor传播。各Profile只能从自己的可信Runtime Context取得当前用户身份。
## 7. Prompt 与 Scheduling Skills

### 7.1 Scheduling Prompt

系统 Prompt 只包含跨任务稳定规则：

- Agent 的个人日程管理职责和边界；
- 信息优先级：当前身份上下文、IT 系统返回的权限与日程事实、当前用户明确表达、Knowledge、Memory；
- 不得虚构工具执行结果；
- 权限拒绝后停止，不得更换身份或参数绕过；
- 信息不足、目标不唯一和高影响操作时进行澄清或确认；
- 正确表达部分成功、状态未知和系统故障。

具体任务方法放入 Skill。客户知识和长期记忆不静态写入 Prompt。

### 7.2 Skill 格式

每个技能目录包含框架可加载的 `SKILL.md`。YAML front matter 至少提供框架要求的 `description`，技能名称由目录名确定：

```markdown
---
description: 修改已存在的个人日程；当目标不唯一时先查询并澄清。
---
```

正文描述适用条件、必要输入、澄清条件、确认原则、可用工具、结果判断和禁止行为。它指导 Agent 动态决策，不定义固定状态机。

### 7.3 Skill 清单

| Skill 目录 | 职责 | 可使用的 Schedule Tool |
| --- | --- | --- |
| create_schedule | 解析并创建个人或多人共享日程 | Query、Create |
| query_schedules | 按时间、主题和参与人查询当前用户可见日程 | Query |
| get_schedule | 唯一定位并读取日程详情 | Query、Get |
| update_schedule | 唯一定位并形成最小变更 | Query、Get、Update |
| delete_schedule | 唯一定位并确认删除影响 | Query、Get、Delete |
| explain_result | 解释成功、冲突、拒绝和未知结果 | 必要时使用 Query 核验 |

## 8. Schedule Tools

### 8.1 为什么需要日程 Tool 实现

Schedule Tools 是 Solution 必须自定义的领域能力，但其注册、Schema 校验、调度、并行控制和生命周期事件均使用框架 Tool 机制。

五类日程工具共享相同的调用边界，因此定义一个轻量的 `ScheduleTool` 基类，统一完成框架输入校验、从 Session 参数取得调用上下文、调用 Schedule Adapter 和返回领域结果。身份透传只是该公共调用流程中的一项约束；基类不认证身份、不判断权限，也不替代框架 Tool 机制。

```python
class ScheduleTool(Tool):
    async def invoke(self, inputs, **kwargs):
        session = kwargs.get("session")
        identity = (
            session.get_env(SESSION_IDENTITY_CONTEXT_KEY)
            if session is not None else None
        )
        if not isinstance(identity, IdentityContext):
            return {
                "code": "IDENTITY_CONTEXT_MISSING",
                "message": "Identity context is required",
            }

        business_input = self.input_model.model_validate(inputs)
        return await self.execute(business_input, identity)

    async def stream(self, inputs, **kwargs):
        # 第一阶段日程工具不提供流式执行；实现该方法以满足 Tool 契约。
        raise NotImplementedError("Schedule tools do not support streaming")
```

具体实现也可以抛出项目统一的框架异常；不能引用框架中不存在的 `ToolResult.error()`。

### 8.2 ToolCard

每个工具使用框架 `ToolCard` 注册：

- `input_params` 使用 Pydantic 模型；
- 查询工具标记为 `parallel_safe=True`；
- 会修改外部日程的工具标记为 `parallel_safe=False`；
- 是否声明 `idempotent=True` 必须与客户日程接口的真实语义一致；
- ToolCard 输入中不包含 `calendar_id` 或任何身份字段。

### 8.3 Schedule Adapter

Schedule Adapter 是客户日程系统的薄适配边界：

```python
class ScheduleSystemAdapter(Protocol):
    async def create(self, command, identity: IdentityContext): ...
    async def query(self, query, identity: IdentityContext): ...
    async def get(self, query, identity: IdentityContext): ...
    async def update(self, command, identity: IdentityContext): ...
    async def delete(self, command, identity: IdentityContext): ...
```

它负责把领域参数和 Identity Context 转换为客户接口所需的 HTTP header、RPC metadata 或 SDK 参数。Adapter 和 Schedule Tool 都不认证身份、不计算权限、不维护授权规则；背后的 IT 系统负责身份认证结果的信任校验、操作授权和数据隔离。Adapter 不实现日程数据库或业务服务，也不缓存“最近一次身份”。

第一阶段 HTTP Adapter 按以下方式透传：

```python
response = await http_client.request(
    method=method,
    url=url,
    headers=identity.to_http_headers(),
    json=business_payload,
)
```

`to_http_headers()` 只能生成 `Authorization` 和 `Cookie`，不得把入口收到的其他 Header 转发给日程 IT 系统。同名业务 Header 不得覆盖身份 Header。Adapter 仅在发出请求时读取明文值，并禁止记录完整 Header。

### 8.4 模型可见业务输入

| Tool | 必填字段 | 可选字段 |
| --- | --- | --- |
| Create Schedule | title、time | location、description、reminders、tags、convener_id、attendee_ids |
| Query Schedules | range_start、range_end、timezone | text_query、participant_ids、match_mode、keywords、status、page_token、page_size |
| Get Schedule | schedule_id | 无 |
| Update Schedule | schedule_id、changes | expected_version |
| Delete Schedule | schedule_id | expected_version |

约束：

- `time` 是 `TIMED` 或 `ALL_DAY` 两种互斥结构；
- `TIMED` 使用带 UTC offset 的 ISO 8601 `start_at`、`end_at` 和 IANA timezone，且 `end_at` 晚于 `start_at`；
- `ALL_DAY` 使用 ISO 8601 `start_date`、`end_date`，结束日期不包含在日程内，且 `end_date` 晚于 `start_date`；
- Query 返回与 `[range_start, range_end)` 发生区间重叠的日程：定时日程满足 `end_at > range_start && start_at < range_end`；全天日程按查询 `timezone` 转换为本地午夜区间后使用相同规则；
- `changes` 只包含实际修改字段；
- Pydantic Schema 拒绝额外字段，尤其是 authorization、cookie、user_id、owner_id 等身份字段；
- Update、Delete 在客户接口支持时使用 `expected_version` 防止覆盖并发变更；
- 幂等标识由 Tool 执行层或 Schedule Adapter 生成和管理，不作为模型需要生成的业务参数。

### 8.5 日程结果语义

日程结果码属于 Schedule Tool Contract，而不是替代框架异常体系：

| code | 语义 | Agent 行为 |
| --- | --- | --- |
| SUCCESS | 操作成功且已确认生效 | 根据实际数据说明结果 |
| NOT_FOUND | 目标不存在 | 重新定位或请用户澄清 |
| CONFLICT | 时间、版本或业务规则冲突 | 解释冲突并给出允许的下一步 |
| FORBIDDEN | 背后的 IT 系统拒绝当前操作 | Agent 停止，不尝试绕过 |
| INVALID_ARGUMENT | 业务参数无效 | 安全修正或澄清 |
| UNAVAILABLE | 外部服务暂不可用 | 说明故障，按策略处理只读重试 |
| UNKNOWN_RESULT | 无法确定写操作是否生效 | 先查询核验，禁止盲目重复写入 |

返回至少包含 `code`、`message`、`data` 和可用的下游 `request_id`。框架运行异常仍通过 openJiuwen 异常和 Tool 生命周期事件处理。

## 9. Knowledge 与 Memory

### 9.1 复用框架能力

Solution 不定义 `KnowledgePort` 或 `MemoryPort`。知识能力使用 openJiuwen Retrieval/Knowledge 组件，长期记忆使用 openJiuwen Memory、LongTermMemory 或 MemoryProvider 扩展点。

客户已有知识库或记忆服务时，针对框架扩展点提供接入实现；Scheduling Agent 只配置可用资源及其作用域，不再包装一层同义 Protocol。独立 Scheduling Knowledge Service 通过 `SchedulingKnowledgeBase` 适配 openJiuwen `KnowledgeBase.retrieve` 契约；适配器只转换可信上下文、服务请求和 `RetrievalResult`，检索算法仍由知识服务负责。

当前Profile装配若不会自动按需调用外部KnowledgeBase，则注册一个`retrieve_scheduling_context` Tool调用上述适配器。模型只看到一个领域知识能力，不看到实体解析、BM25、向量、关系查询或后端HTTP接口。

请求、响应、混合检索、消歧和降级语义见 [Knowledge Interface Contract](./knowledge-interface-contract.md)。

### 9.2 日程领域使用边界

- Knowledge 用于组织人员、术语、地点、工作时间和业务规范的辅助理解；
- Memory 用于获授权的长期偏好和可复用背景；
- Schedule Tool 结果是实时日程事实的唯一来源；
- Knowledge 和 Memory 不提供身份凭据或权限结论；
- Memory 不保存实时日程副本；
- 未配置某项能力时，不向 Agent 注册或声明该能力，无需 disabled adapter。

身份与作用域的映射在框架 Knowledge/Memory 接入配置中完成，不把检索结果当作身份来源。

## 10. 多轮会话、确认与 Checkpoint

### 10.1 框架托管

多轮会话直接使用 ContextEngine、AgentSession 和 Checkpointer。框架负责保存和恢复消息上下文、Tool Call、Tool Result 与 Agent 中断信息。Solution 不复制消息、不建设会话数据库，也不定义多轮状态机。

### 10.2 确认

当前会话需要当前用户确认时，使用Swarm Interaction Runtime与openJiuwen Interrupt/Resume暂停及恢复同一工具调用。恢复后：

1. 确认用户明确同意待确认操作；
2. 必要时重新查询易变目标或版本；
3. 使用本轮 Session 参数中的 Identity Context；
4. 仅依据 Schedule Tool 的实际返回报告结果。

第一阶段不定义Solution自有同步`PendingAction`，也不调用`session.update_state(...)`保存日程业务状态。跨用户二次确认由Room Runtime创建可持久化Pending Request，经Notification Router投递；它不长期暂停发起人的主对话Task。

参与人选择“可以参加”后只更新对应Cell为`available`，此时不查询、不建议也不调整其冲突日程。选择“不参加”或超时均不改变原`busy`状态。

只有发起方最终选用该时间并成功创建或更新日程后，Schedule IT System才在同一事务中检测各日历条目的真实重叠并写入Outbox。后台投递器将`schedule.conflict.detected`发送到Agent Collaboration Gateway；Gateway持久化通知并通过个人Agent的WSS连接投递。Agent Runtime只确认收到事件，不调用模型。前端向受影响用户展示一次系统通知和“处理冲突/不处理”，用户点击“处理冲突”后才用以“请处理已创建日程的冲突：”开头的可读请求启动新的个人Agent会话。该选择只授权分析和建议，任何原日程变更仍需单独确认。

### 10.3 Checkpoint 边界

Solution 不干预框架 Checkpoint 的内部 Schema。必须保证 Identity Context、认证凭据和权限结论不被作为下一轮当前身份恢复；每轮身份均由入口重新绑定到 Session 参数。

Checkpoint 不是 Memory，也不是外部日程系统的副本。

## 11. 输出与运行异常

Agent不定义`SchedulingResponse`。自然语言输出、流式进度、Interaction和Resource Descriptor均使用Swarm/openJiuwen标准输出语义。日程结果卡片、日历、Room和时间协同表通过Resource引用返回，由前端Renderer Registry决定展示。

日程业务成功、冲突、拒绝和未知状态由 Schedule Tool 结果提供给 Agent，最终以自然语言解释。框架运行错误、取消、最大循环次数和中断继续使用 openJiuwen 原生结果或异常语义。

如果未来 Web 或其他产品接口需要稳定的结构化业务响应，应在产品 API 契约中定义转换，而不是改变 Scheduling Agent 的框架输出。

## 12. 安全、并发与可观测性

### 12.1 安全规则

- Identity Context 缺失时不得调用 Schedule Adapter；
- 模型输入和 ToolCard 业务 Schema 不能创建或覆盖身份；
- Schedule Tool 和 Adapter 只透传身份，不执行认证和授权；
- 背后的 IT 系统负责认证、授权和数据隔离；
- 只透传配置允许的身份 Header，禁止全量转发入口 Header；
- 身份 Header 不得进入日志、Trace、模型上下文和 Checkpoint；
- IT 系统返回 FORBIDDEN 后，Agent 停止相关动作，不更换身份或参数绕过；
- 写操作结果未知时先核验，不盲目重复调用；

### 12.2 并发隔离

- Agent 可以复用，包含身份参数的 AgentSession 按请求创建；
- Identity Context 在当前 Session 内只读；
- 禁止使用全局变量、Agent config、线程局部变量或共享可变对象保存身份；
- 并行 Tool Call 读取同一请求身份；不同请求之间不能串用身份；
- 修改类 Schedule Tool 通过 `ToolCard.parallel_safe=False` 禁止同轮并行执行。

### 12.3 可观测性

优先使用 openJiuwen Tool Call callbacks、Session tracer 和 Runtime 日志。日程适配层补充下游 request_id、结果码和耗时。日志不记录完整 Identity Context、凭据、内部 Prompt 或隐藏推理。

Scheduling Agent面向Evaluation的OpenTelemetry、Langfuse、结构化日志、数据存储、生命周期、并发隔离门禁和测试方案见[Scheduling Agent Evaluation 可观测性 L2 详细设计](./observability-L2-design.md)。迁移后Trace以Swarm invocation为入口，并继续覆盖Schedule Tool、Room Command、Gateway和客户日程Adapter；不得为Scheduling另建一套不相连的进程级Trace。

## 13. 测试设计

### 13.1 单元测试

- 五个 Schedule Tools 均从 Session 参数读取 Identity Context；
- 身份缺失或类型错误时不调用 Schedule Adapter；
- Tool 输入 Schema 拒绝身份和所有者字段；
- HTTP Adapter 只转发 `Authorization` 和 `Cookie`，且业务参数不能覆盖它们；
- 日志、Trace 和 Checkpoint 中不出现身份 Header 明文；
- 测试 Case 只含 `identity_ref`；受信适配层解析后，Query、Room Message、Resource Descriptor 和工作区仍不出现凭据；
- CRUD 输入校验与日程结果码映射正确；
- 写工具的 `parallel_safe`、`idempotent` 声明符合实际接口语义；
- Knowledge/Memory 未配置时不会注册虚假能力。

### 13.2 集成测试

- 相同 conversation_id 可以通过框架恢复多轮上下文；
- 恢复会话时使用本轮新绑定的 Identity Context；
- 两个身份并发调用同一 Agent 实例时完全隔离；
- 权限拒绝后不发生绕过调用；
- UNKNOWN_RESULT 后先核验而非重复写入；
- 流式输出遵循 Runtime `OutputSchema`/SSE 链路。
- 三个Profile只获得声明的最小ToolSet；
- Room回复或超时事件能够恢复对应Host Session且不污染私人Session；
- 同步Interaction恢复原工具调用，跨用户通知不暂停发起人Task；
- Resource Descriptor能被Renderer Registry解析，未知类型安全降级。

### 13.3 Adapter Contract 测试

每个客户 Schedule Adapter 必须验证：

1. Identity Context 被完整转换并透传；
2. 五类日程操作符合统一业务语义；
3. 正确区分权限拒绝、业务冲突、技术故障和结果未知；
4. 不使用默认身份兜底；
5. 只有 `Authorization`、`Cookie` 可以作为身份 Header 透传，且同名覆盖规则生效；
6. 幂等和版本能力与 Adapter 声明一致。

## 14. L1 决策追踪

| L1 决策 | L2 落点 |
| --- | --- |
| Solution 由 Prompt、Skills 和能力接口组成 | 第 3、7、8、9 章 |
| 不包含 Web、数据库和日程业务服务 | 第 1、4、8.3 章 |
| Schedule Tool 是日程事实和变更的唯一入口 | 第 8 章 |
| Identity Context 从入口透传到每次工具调用 | 第 5、8、12 章 |
| 模型不能生成或覆盖身份 | 第 5.2、8.4、12.1 章 |
| Knowledge 与 Memory 使用标准能力且可选 | 第 9 章 |
| Session 支持多轮，Checkpoint 不替代 Memory | 第 10 章 |
| 作为 JiuwenSwarm 原生 Agent 运行 | 第 2、3、5、6、10、11 章 |
| 使用 Expert Harness Package 交付 | 第 2、4、6、15 章 |
| Room Runtime 属于平台、Template 属于 Scheduling | 第 3、6、10 章 |
| 内部主链路不使用 A2A | 第 2、3、6 章 |
| 使用 Agent 动态决策而非固定状态机 | 第 7、10 章 |

## 15. 实现产物与外部契约

直接实现为代码或配置的 Solution 产物：

- Package Manifest与Agent Definition；
- `direct`、`room_participant`、`room_host` Profiles；
- Scheduling Prompt；
- Scheduling Skills；
- 五类 Schedule Tools；
- Schedule Adapter；
- Scheduling Room Templates与UI Resource声明；
- 单元测试、集成测试和 Adapter Contract Tests。

需要由 Solution 与客户 IT 系统接入方共同遵循的跨系统契约：

- [Standard Schedule Tool Contract](./standard-schedule-tool-contract.md)：定义五类日程操作的输入、输出和异常语义；
- [Tool Identity Context Contract](./tool-identity-context-contract.md)：定义 `Cookie`、`Authorization` 从 Session 到下游 HTTP Header 的透传规则。

Prompt、Skills和测试直接作为实现产物维护，不再为其增加同义下钻文档。Knowledge、Memory、Session、Checkpoint、Runtime Request和Runtime Response直接遵循JiuwenSwarm/openJiuwen框架契约。Room与UI扩展边界见[JiuwenSwarm原生Scheduling Agent与协作能力改造方案](../agent-collaboration/jiuwenswarm-collaboration-refactoring.md)和[讨论室与Scheduling资源UI设计](../agent-collaboration/jiuwenswarm-discussion-room-ui-design.md)。
