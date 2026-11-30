# Agent Collaboration Gateway 设计方案

## 1. 文档目标

本文定义独立 Agent Collaboration Gateway 的职责、接口、连接协议、数据模型、可靠性和部署方案。

Gateway 用于解决以下问题：

1. 如何根据人员身份找到其个人 Agent；
2. 如何连接位于另一台电脑、NAT 或防火墙之后的 Agent；
3. 如何创建临时讨论组并广播消息；
4. 如何保证邀请和消息可确认、可重试、可补拉；
5. 如何在讨论结束后通知Swarm Room Runtime关闭本次Room Profile Session，而不停止个人Agent。

Gateway 是独立基础设施，与 JiuwenSwarm 现有对话 Gateway、Builder 和具体 Agent Solution 解耦。

### 1.1 Swarm-native部署前提

本方案的默认参与者是**每个企业用户在JiuwenSwarm Runtime中的个人Scheduling Agent身份**。Scheduling Expert Harness Package提供领域能力，Swarm Runtime承担Agent实例、Profile Session和连接生命周期：

- `direct` Profile接收所属用户的日程请求，并可调用`request_team_discussion`发起讨论；
- `room_participant` Profile在收到Room邀请或问题时代表当前用户查询本人日程并回复；
- `room_host` Profile由Room Runtime调度，主持讨论和维护Room Object。

因此，所有启用协作能力的Swarm部署都必须通过平台Gateway Connector维持到Collaboration Gateway的出站连接。发起讨论使用Gateway控制面；接收邀请、Room消息、跨用户通知、关闭事件和游标恢复使用平台连接。Scheduling Package本身不维护Participant Client，也不暴露个人电脑入站端口。

“发起方”“主持人”和“参与方”是一次Room中的运行角色，不是不同产品或部署类型。同一个个人Scheduling Agent可以同时拥有direct Session，并在不同Room中承担host或participant角色。

为保持协议字段兼容，本文后续部分沿用的历史名称按以下方式解释：

| 历史名称 | 当前架构含义 |
| --- | --- |
| Collaboration Runtime | JiuwenSwarm Room Runtime |
| Leader Session | `room_host` Profile Session |
| Member Room Session | `room_participant` Profile Session |
| Scheduling Solution Client | Swarm Gateway Connector + Scheduling Package |

这些名称不再表示独立agent-core进程或Swarm到Scheduling的内部A2A链路。

### 1.2 当前实现边界

当前 Gateway 已实现第一版协议闭环：

- Agent Directory、WSS 注册/邀请/消息投递和 Room 生命周期；
- `scheduling_availability.v1` Goal、Availability Matrix Object、Runtime State、Conclusion/Outcome；
- Object 查询与原子更新、共同时间和完成度的确定性派生；
- Secondary Confirmation Recommendation、独立 Confirmation Batch、通知和参与人 Decision；
- `schedule.conflict.detected`日程领域事件接收、持久化通知、WSS投递和用户确认；
- JiuwenSwarm 代理读取 Room/Confirmation 资源所需的 HTTP 接口。

Room、Confirmation Batch和日程冲突通知当前使用SQLite持久化；在线连接和Agent注册仍保存在单进程内存。文中 PostgreSQL、跨实例连接路由、
持久化事件游标、超时 Worker 和多实例恢复均是生产目标，不应理解为已实现。当前首轮主持逻辑
仍由 Scheduling 的 `GatewayCollaborationProvider`驱动，Room Runtime 恢复 `room_host`
Session 是下一步演进。

## 2. 系统定位

```mermaid
flowchart LR
    C["Swarm Room Runtime"] <-->|"HTTP + WebSocket"| G["Agent Collaboration Gateway"]
    A["员工甲所在 Swarm Runtime"] -->|"Gateway Connector"| G
    B["员工乙所在 Swarm Runtime"] -->|"Gateway Connector"| G
    G --> D["Agent Directory"]
    G --> R["Room Service"]
    G --> M["Message Delivery"]
    G --> P["Persistence"]
```

Gateway 负责：

- Agent 登录认证和可信身份绑定；
- 人员到 Agent 的 Directory；
- Agent WebSocket 长连接和在线状态；
- 协作容量和邀请策略；
- 临时 Room、成员和邀请；
- 群消息、定向消息和历史查询；
- ACK、重试、断线补拉和事件游标；
- 逻辑关闭、归档和审计；

Gateway 不负责：

- 运行 Leader Agent；
- 判断讨论是否达成结论；
- 运行 Agent Solution；
- 调用日程等业务 IT 系统；
- 修改个人 Agent 的 Prompt、Skill、工具或身份；
- 构建 Agent；
- 将讨论结果直接落实到业务系统。

Gateway 也不创建或保存 Agent 模型上下文 Session：

- Host和Participant Room Session由Swarm Room Runtime创建和管理；
- Gateway 只保存 `discussion_id`、`room_id`、`leader_agent_id`、`agent_id` 等关联标识，以及 Room 成员、消息和投递状态；
- `room.closed` 是关闭 Member Room Session 的控制事件，真正的 Session 清理由个人 Agent Runtime 完成。

### 2.1 Swarm Runtime、Scheduling Package与Gateway边界

| 能力 | Swarm Runtime / Scheduling Package | Collaboration Gateway |
| --- | ---: | ---: |
| 注册Agent身份、维持心跳和重连 | Swarm Runtime | 接收并维护租约 |
| 运行领域Agent和日程工具 | Scheduling Package | 否 |
| 创建Host/Participant Room Session | Swarm Room Runtime | 否 |
| 按可信人员身份解析在线 Agent | 发起查询 | 是 |
| 创建 Room、邀请和可靠投递 | 发起或消费 | 是 |
| 判断是否达成讨论结论 | Room Runtime/room_host | 否 |
| 保存 Room、消息、投递和审计 | 否 | 是 |

Gateway 注册目录表达“哪些可信个人 Agent 身份当前可被邀请”，不依赖 JiuwenSwarm 的 `a2a_agents` 配置。

## 3. 总体模块

```text
agent-collaboration-gateway/
├── auth/
├── directory/
├── presence/
├── connection/
├── room/
├── invitation/
├── messaging/
├── delivery/
├── card/
├── persistence/
├── audit/
├── api/
└── worker/
```

| 模块 | 职责 |
| --- | --- |
| `auth` | 校验 Agent 和 Collaboration Runtime 客户端凭证，解析租户与人员身份 |
| `directory` | 管理业务身份到个人 Agent 的可信映射 |
| `presence` | 管理在线状态、心跳和协作容量 |
| `connection` | 管理 Agent 与 Collaboration Runtime 的 WebSocket 连接和实例路由 |
| `room` | 管理 Room 生命周期和成员关系 |
| `invitation` | 创建、接受、拒绝和过期邀请 |
| `messaging` | 保存群消息、定向消息和消息序号 |
| `delivery` | 生成投递事件、重试、ACK、游标和死信 |
| `card` | 管理个人 Agent 能力描述和逻辑 Agent Card |
| `audit` | 记录身份解析、邀请、消息、结论和关闭操作 |
| `worker` | Outbox 发布、投递重试、超时和归档任务 |

## 4. 身份、Agent 与注册模型

### 4.1 核心原则

每个启用协作能力的JiuwenSwarm部署由平台Gateway Connector主动连接公共Gateway。Room Runtime不扫描对方电脑，也不需要知道对方电脑的IP或A2A URL。

```mermaid
sequenceDiagram
    participant A as Swarm Gateway Connector
    participant G as Gateway
    participant D as Directory
    participant C as Swarm Room Runtime

    A->>G: 使用 Agent Credential 建立 WSS
    G->>G: 校验租户和人员身份
    A->>G: agent.hello（scheduling 能力与协作策略）
    G->>D: 绑定可信 subject 与 agent_id
    C->>D: 按员工 ID 查询
    D-->>C: 返回 Agent ID 和可参与状态
```

`tenant_id`、`subject_type` 和 `subject_id` 必须来自认证结果，不信任 Agent 在消息中自报的值。

### 4.2 Agent 标识

建议使用三个不同标识：

| 标识 | 示例 | 含义 |
| --- | --- | --- |
| `tenant_id` | `company-a` | 组织或租户边界 |
| `subject_id` | `E10001` | 可信业务身份，例如员工 ID |
| `agent_id` | `personal-agent-E10001` | Gateway 内稳定 Agent 标识 |

默认约束：同一租户和业务身份只能绑定一个主个人 Agent。若将来支持多设备，应显式增加 `device_id` 和主从选择策略，而不是复用同一个在线连接。

### 4.3 Agent 注册信息

Agent 建立连接后发送：

```json
{
  "type": "agent.hello",
  "protocol_version": "1.0",
  "agent": {
      "agent_id": "scheduling-agent-E10001",
      "display_name": "员工甲的 Scheduling Agent",
    "capabilities": [
      "team_discussion",
      "schedule_availability"
    ],
    "collaboration": {
      "enabled": true,
      "max_concurrent_rooms": 2,
      "join_policy": "require_approval"
    }
  },
  "resume": {
    "after_cursor": 108
  }
}
```

Gateway 返回可信绑定：

```json
{
  "type": "agent.hello.accepted",
  "connection_id": "conn-001",
  "agent_id": "personal-agent-E10001",
  "authenticated_subject": {
    "tenant_id": "company-a",
    "subject_type": "employee",
    "subject_id": "E10001"
  },
  "heartbeat_interval_seconds": 30,
  "current_cursor": 108
}
```

## 5. Presence 与协作容量

### 5.1 不使用全局 idle/busy

个人 Agent 可以同时处理自己的对话和一个或多个临时讨论组，因此不使用简单的 `idle/busy`。

```json
{
  "agent_id": "personal-agent-E10001",
  "online": true,
  "collaboration": {
    "enabled": true,
    "active_rooms": 1,
    "max_concurrent_rooms": 2,
    "join_policy": "require_approval"
  }
}
```

可邀请条件：

```text
online == true
AND collaboration.enabled == true
AND active_rooms < max_concurrent_rooms
AND 调用方满足租户和授权策略
AND required_capabilities 均满足
```

这只表示 Agent 技术上可参与，不表示所属人员在业务日程上空闲。

### 5.2 Presence 状态

```text
offline
online_available
online_capacity_exceeded
online_collaboration_disabled
```

WebSocket 断开后先进入短暂 `suspected_offline` 宽限期，超过心跳 TTL 后再标记 `offline`，避免短暂网络抖动导致频繁上下线。

## 6. Agent Directory

### 6.1 解析接口

```http
POST /v1/directory/resolve
Authorization: Bearer __YOUR_TOKEN__
```

请求：

```json
{
  "tenant_id": "company-a",
  "subjects": [
    {
      "type": "employee",
      "id": "E10001"
    },
    {
      "type": "employee",
      "id": "E10002"
    }
  ],
  "required_capabilities": ["team_discussion"]
}
```

响应：

```json
{
  "resolved": [
    {
      "subject": {
        "type": "employee",
        "id": "E10001"
      },
      "agent_id": "personal-agent-E10001",
      "presence": "online",
      "collaboration_status": "available",
      "join_policy": "require_approval"
    }
  ],
  "unresolved": [
    {
      "subject": {
        "type": "employee",
        "id": "E10002"
      },
      "reason": "AGENT_OFFLINE"
    }
  ]
}
```

### 6.2 标准未解析原因

```text
AGENT_NOT_REGISTERED
AGENT_OFFLINE
CAPABILITY_NOT_SUPPORTED
COLLABORATION_DISABLED
CAPACITY_EXCEEDED
FORBIDDEN
AMBIGUOUS_BINDING
```

Directory 只返回调用方被授权发现的信息。跨租户默认返回 `FORBIDDEN`，且不披露目标 Agent 是否存在。

## 7. Room 模型与生命周期

### 7.1 Room 模型

```json
{
  "room_id": "room-collab-001",
  "tenant_id": "company-a",
  "external_ref": {
    "system": "collaboration-runtime",
    "type": "collaboration_request",
    "id": "collab-001"
  },
  "discussion_id": "discussion-001",
  "leader_agent_id": "discussion-leader-001",
  "topic": "会议时间协调",
  "status": "discussing",
  "expires_at": "2026-08-14T17:00:00+08:00",
  "members": [
    {
      "agent_id": "personal-agent-E10001",
      "role": "participant",
      "status": "joined"
    }
  ]
}
```

`external_ref` 用于幂等和跨系统关联，Gateway 不解释其业务含义。

### 7.2 生命周期

```mermaid
stateDiagram-v2
    [*] --> Created
    Created --> Inviting
    Inviting --> Discussing
    Inviting --> Cancelled
    Discussing --> Concluded
    Discussing --> Unresolved
    Discussing --> TimedOut
    Discussing --> Cancelled
    Concluded --> Closed
    Unresolved --> Closed
    TimedOut --> Closed
    Cancelled --> Closed
    Closed --> Archived
```

Room 关闭采用逻辑关闭：

- 禁止新增成员和发送普通消息；
- 向成员投递 `room.closed`；
- 释放成员协作容量；
- 保留消息、结论和审计记录；
- 按保留策略异步归档或清理。

### 7.3 Session 所有权与 Room 关联

Gateway 的 Room 是通信和成员关系对象，不是 Agent 模型上下文 Session。各类 Session 的所有权如下：

| 对象 | 所有者 | Gateway 是否创建 | Gateway 保存内容 |
| --- | --- | ---: | --- |
| Discussion Session | Collaboration Runtime | 否 | `discussion_id` 外部引用 |
| Leader Session | Collaboration Runtime | 否 | `leader_agent_id`，可选 `leader_session_ref` |
| Member Room Session | 个人 Agent Runtime | 否 | `room_id + agent_id` 成员关系，不保存模型上下文 |
| Room | Gateway | 是 | 成员、邀请、消息、序号、投递、结论和状态 |

创建与路由规则：

```text
Collaboration Runtime 先创建 Discussion Session 和 Leader Session
→ 调用 Gateway 创建 Room，传入 discussion_id 和 leader_agent_id
→ Gateway 向个人 Agent 发送 room.invited
→ 个人 Agent 接受邀请
→ 个人 Agent Runtime 以 room_id 新建 Member Room Session
→ Gateway 将该 Room 后续消息路由给该 Agent
→ 个人 Agent 把消息写入对应 Member Room Session 并生成回复
```

邀请事件至少包含：

```json
{
  "type": "room.invited",
  "invitation_id": "invite-001",
  "room_id": "room-collab-001",
  "discussion_id": "discussion-001",
  "leader_agent_id": "discussion-leader-001",
  "topic": "会议时间协调",
  "expires_at": "2026-08-14T17:00:00+08:00"
}
```

个人 Agent 建议使用以下稳定映射：

```text
member_room_session_id = room_id + ":" + agent_id
```

该标识由个人 Agent Runtime 生成和维护，Gateway 不要求读取 Session 内部状态。

Session 隔离要求：

- Room 消息只能进入与当前 `room_id` 对应的 Member Room Session；
- 不得写入个人 Agent 的私人对话 Session；
- 同一 Agent 加入多个 Room 时，每个 Room 创建独立 Session；
- 重复的 `room.invited` 必须复用既有 Member Room Session 或返回既有加入状态；
- `room.closed` 只关闭对应 Member Room Session；
- Gateway 重放消息时仍携带原 `room_id` 和 `sequence`，由个人 Agent 在正确 Session 中去重和排序。

### 7.4 群聊 Query 的边界

Gateway 不接收或执行 Agent Query。初始讨论 Query 的处理顺序是：

```text
CollaborationRequest.question
→ Collaboration Runtime 的 Leader Session 初始 Query
→ Leader 生成一条 discussion.question Room 消息
→ Gateway 广播该消息
→ 个人 Agent 将消息作为 Member Room Session 输入
```

因此，Gateway 只看到 Room 消息，不看到 Solution Prompt、Swarm 用户 Query 或 Leader 的完整模型上下文。

## 8. Room HTTP API

### 8.1 创建和查询

```http
POST /v1/rooms
GET  /v1/rooms/{room_id}
```

创建请求：

```json
{
  "external_ref": {
    "system": "collaboration-runtime",
    "type": "collaboration_request",
    "id": "collab-001"
  },
  "discussion_id": "discussion-001",
  "leader_agent_id": "discussion-leader-001",
  "topic": "会议时间协调",
  "member_agent_ids": [
    "personal-agent-E10001",
    "personal-agent-E10002"
  ],
  "expires_at": "2026-08-14T17:00:00+08:00"
}
```

同一 `tenant_id + external_ref` 只能对应一个有效 Room。

### 8.2 邀请

```http
POST /v1/rooms/{room_id}/invitations
GET  /v1/rooms/{room_id}/invitations
POST /v1/rooms/{room_id}/invitations/{invitation_id}/cancel
```

Agent 通过 WebSocket 接受或拒绝：

```json
{
  "type": "room.invitation.accept",
  "invitation_id": "invite-001",
  "room_id": "room-collab-001"
}
```

```json
{
  "type": "room.invitation.reject",
  "invitation_id": "invite-001",
  "room_id": "room-collab-001",
  "reason": "user_rejected"
}
```

### 8.3 消息、结论与关闭

```http
POST /v1/rooms/{room_id}/messages
GET  /v1/rooms/{room_id}/messages
POST /v1/rooms/{room_id}/conclusion
POST /v1/rooms/{room_id}/close
```

所有写接口必须支持：

```http
Idempotency-Key: <unique-key>
```

## 9. 消息模型

### 9.1 消息信封

```json
{
  "message_id": "msg-100",
  "room_id": "room-collab-001",
  "sequence": 12,
  "sender_agent_id": "discussion-leader-001",
  "audience": {
    "type": "room"
  },
  "content": {
    "type": "discussion.question",
    "text": "请从两个候选方案中选择。",
    "data": {
      "options": []
    }
  },
  "reply_to": null,
  "created_at": "2026-08-14T10:00:00+08:00"
}
```

### 9.2 Audience

全 Room 广播：

```json
{"type": "room"}
```

定向发送：

```json
{
  "type": "agents",
  "agent_ids": ["personal-agent-E10001"]
}
```

`reply_to` 只表达上下文关系，不改变可见范围。

### 9.3 通用消息类型

```text
text
discussion.question
discussion.opinion
discussion.proposal
discussion.objection
discussion.clarification
discussion.summary
discussion.conclusion
system.notice
```

Gateway 不解释 `content.data` 中的业务字段，只做大小限制、Schema 基础校验和安全过滤。

## 10. 广播与投递模型

### 10.1 一条正文，多条投递

Leader 只发送一次。Gateway 保存一条 `room_message`，然后按发送时的有效成员快照创建投递记录：

```text
room_message msg-100
├── delivery: personal-agent-E10001
├── delivery: personal-agent-E10002
└── delivery: personal-agent-E10003
```

不为每个 Agent 复制消息正文。

### 10.2 发送流程

```mermaid
sequenceDiagram
    participant C as Collaboration Runtime
    participant G as Gateway API
    participant DB as PostgreSQL
    participant W as Delivery Worker
    participant A as 个人 Agent

    C->>G: POST Room Message
    G->>DB: 同一事务写消息、成员快照、Outbox
    G-->>C: message_id + sequence
    W->>DB: 领取 Outbox
    W->>DB: 创建或更新 Delivery
    W-->>A: room.message.created
    A->>G: event.ack
    G->>DB: 更新 Delivery 和 Cursor
```

消息成功写入数据库后即可响应发送者，不同步等待所有 Agent。

### 10.3 成员快照语义

广播接收者以消息成功写入时的有效 Room 成员为准：

- 消息产生后退群的成员仍应收到退群前消息；
- 消息产生后新加入的成员是否能读取历史，由 Room 的 `history_visibility` 策略决定；
- 默认建议新成员可读取 Room 全部非定向历史消息。

## 11. WebSocket 协议

### 11.1 Agent 到 Gateway

连接地址：

```http
GET wss://agent-gateway.example.com/v1/agent-connect
Authorization: Bearer __YOUR_TOKEN__
```

消息类型：

```text
agent.hello
agent.hello.accepted
agent.heartbeat
agent.presence.update

room.invited
room.invitation.accept
room.invitation.reject
room.joined
room.message.send
room.message.created
room.closed

event.ack
events.resume
error
```

### 11.2 Gateway到Swarm Room Runtime

Swarm Gateway Connector使用服务连接订阅当前部署创建或被授权管理的Room事件：

```http
GET wss://agent-gateway.example.com/v1/collaboration-connect
Authorization: Bearer __YOUR_TOKEN__
```

Room Runtime只能消费当前部署创建或被授权管理的Room。事件直接驱动Host/Participant Session并更新Resource投影，不再经独立Scheduling Solution的A2A状态转发。

### 11.3 事件信封

```json
{
  "event_id": "evt-101",
  "cursor": 109,
  "type": "room.message.created",
  "occurred_at": "2026-08-14T10:00:01+08:00",
  "tenant_id": "company-a",
  "room_id": "room-collab-001",
  "payload": {
    "message_id": "msg-100",
    "sequence": 12
  }
}
```

`event_id` 用于去重，`cursor` 用于连接级断线续传，Room 的 `sequence` 用于 Room 内消息排序。三者不能混用。

### 11.4 ACK 与恢复

```json
{
  "type": "event.ack",
  "event_id": "evt-101"
}
```

重连时：

```json
{
  "type": "events.resume",
  "after_cursor": 108
}
```

Gateway 从 109 开始重放该 Agent 有权接收且尚未过保留期的事件。

## 12. 可靠性语义

### 12.1 交付保证

第一阶段采用“至少投递一次”：

- 事件可能重复；
- Agent 必须按 `event_id` 去重；
- Room 消息按 `sequence` 排序；
- ACK 前事件保持可重试；
- WebSocket 写成功不等于 Agent 已消费；
- 离线 Agent 的事件保存在数据库；
- 超过最大重试次数进入死信状态。

### 12.2 Outbox

HTTP 写操作在同一数据库事务中保存：

```text
业务对象
+ outbox_event
+ idempotency_record
```

后台 Worker 领取 Outbox，生成投递事件并发送。这样避免业务数据已提交但事件丢失。

### 12.3 幂等

以下操作必须支持幂等：

- Agent 注册更新；
- 创建 Room；
- 创建邀请；
- 发送消息；
- 发布结论；
- 关闭 Room；
- ACK；
- 断线恢复请求。

`Idempotency-Key` 的作用域至少包含 `tenant_id + caller_id + operation`。

### 12.4 超时

需要独立管理：

```text
connection heartbeat timeout
invitation timeout
discussion expires_at
delivery retry timeout
room retention timeout
```

Gateway 负责根据 `expires_at` 将 Room 标记为 `timed_out` 并通知 Collaboration Runtime，但不生成讨论结论。

## 13. 结论与关闭

只有 Room Leader 或被授权的 Collaboration Runtime 可以发布正式结论：

```json
{
  "status": "resolved",
  "summary": "所有参与者接受方案二",
  "result": {
    "selected_option_id": "option-2"
  },
  "evidence_message_ids": ["msg-110", "msg-114"]
}
```

Gateway 只负责：

- 校验调用者权限；
- 保存结论；
- 生成 `room.conclusion.published`；
- 防止结论被未授权成员覆盖；
- 支持幂等读取。

Gateway 不判断结论是否符合业务规则，也不调用业务 IT 系统。

关闭 Room 后向所有成员发送：

```json
{
  "type": "room.closed",
  "room_id": "room-collab-001",
  "reason": "concluded"
}
```

个人 Agent 收到后只关闭该 `room_id` 对应的 Member Room Session，不停止 Agent 进程，也不清理私人会话或其他 Room Session。Gateway 自身不持有 Agent 模型上下文，只记录关闭状态和投递结果。

## 14. 数据模型

建议核心表：

```text
tenant
agent_identity
agent_registration
agent_capability
agent_connection
agent_presence

room
room_member
room_invitation
room_message
room_conclusion
room_session_ref

agent_event
message_delivery
agent_event_cursor
outbox_event
dead_letter_event

idempotency_record
audit_event
```

关键约束：

- `agent_identity(tenant_id, subject_type, subject_id)` 唯一；
- `room(tenant_id, external_ref_system, external_ref_type, external_ref_id)` 唯一；
- `room_member(room_id, agent_id)` 唯一；
- `room_session_ref(room_id, agent_id)` 唯一，仅保存个人 Agent 回报的不可解释 Session 引用和状态；
- `room_message(room_id, sequence)` 唯一；
- `message_delivery(message_id, recipient_agent_id)` 唯一；
- `agent_event(event_id)` 唯一；
- `idempotency_record(scope, idempotency_key)` 唯一。

## 16. 权限与安全

### 16.1 认证

- Agent 使用独立设备或 Agent Credential；
- Collaboration Runtime 使用服务凭证；
- 所有生产连接使用 TLS/WSS；
- 凭证绑定租户、主体、Agent 或服务身份；
- 支持凭证轮换、吊销和过期。

### 16.2 授权

- Agent 只能更新自己的注册、Presence 和策略；
- 只有 Room 成员能读取 Room 消息；
- 只有 Leader 或被授权的 Collaboration Runtime 能发布正式结论和关闭 Room；
- Collaboration Runtime 只能操作自己创建或被授权管理的 Room；
- 跨租户默认禁止 Directory 解析和邀请；
- 邀请遵守个人 Agent 的 `join_policy`；
- Agent 离开 Room 后不能读取后续消息。

### 16.3 数据安全

- 不在 Room 传播用户 Cookie、Authorization 和 IT 系统凭据；
- 不记录明文 Token；
- 消息正文按租户策略加密存储或缩短保留期；
- Directory 响应采用最小披露；
- Gateway 不把个人 Agent 本机地址暴露给调用方；
- 对消息大小、附件类型、速率和总量设置限制；
- 对所有管理操作记录审计事件。

## 17. 可观测性

所有链路至少关联：

```text
tenant_id
request_id
external_ref
room_id
message_id
event_id
agent_id
connection_id
```

指标建议：

- 在线 Agent 数和连接数；
- Directory 解析成功率；
- 邀请接受、拒绝、过期率；
- Room 创建和关闭数量；
- 广播投递延迟；
- ACK 延迟与重试次数；
- 离线积压事件数；
- 死信事件数；
- WebSocket 重连率；
- 每租户 Room、消息和带宽用量。

日志不记录完整凭据、隐藏推理或非必要敏感消息正文。

## 18. 部署方案

### 18.0 仓库与进程边界

Gateway 在 Builder 工作区中作为独立 Python 项目实现，不放入 `scheduling-agent-solution` 包：

```text
scheduling-agent-builder/
├── scheduling-agent-solution/
└── agent-collaboration-gateway/
    ├── pyproject.toml
    ├── src/agent_collaboration_gateway/
    │   ├── app.py
    │   ├── auth.py
    │   ├── models.py
    │   ├── store.py
    │   ├── persistence.py
    │   └── connections.py
    └── tests/
```

当前代码以单进程内存连接表和 SQLite `GatewayStateDatabase` 完成协议闭环；Room、Confirmation Batch
和冲突通知可以跨单实例重启恢复，Agent 注册与在线连接不能。生产部署再将状态存储演进为
PostgreSQL Repository/Outbox，并增加持久化事件游标、Worker 和跨实例连接路由。

### 18.1 MVP

```text
一个 Gateway 服务实例
+ PostgreSQL
+ 数据库 Outbox
+ 内置 Delivery Worker
```

特点：

- WebSocket、HTTP API 和 Worker 同进程；
- PostgreSQL 保存权威状态；
- 在线连接保存在实例内存；
- 适合功能闭环和小规模联调。

### 18.2 生产高可用

```mermaid
flowchart LR
    C["Agents / Collaboration Runtime"] --> LB["API Gateway / Load Balancer"]
    LB --> G1["Gateway Instance 1"]
    LB --> G2["Gateway Instance 2"]
    G1 --> PG["PostgreSQL"]
    G2 --> PG
    G1 --> RD["Redis Connection Routing"]
    G2 --> RD
    G1 --> MQ["NATS / Kafka / RabbitMQ"]
    G2 --> MQ
```

生产拆分建议：

- PostgreSQL：Room、消息、投递和审计的权威数据；
- Redis：在线状态、连接所在实例和短期租约；
- 消息中间件：跨实例事件和异步投递；
- API Gateway：TLS、认证、限流和路由；
- Worker：独立扩缩容处理投递、重试、超时和归档。

MVP 不要求一开始引入消息中间件，先用 PostgreSQL Outbox 打通闭环。

## 19. 故障处理

| 故障 | Gateway 行为 |
| --- | --- |
| Agent 短暂断线 | 保留成员身份，持久化事件，等待重连补拉 |
| Agent 长时间离线 | 更新 Presence，通知 Collaboration Runtime，Room 是否继续由 Leader 决定 |
| Collaboration Runtime 断线 | 保留 Room，缓存事件；重连后按游标恢复 |
| Gateway 实例重启 | 从 PostgreSQL 恢复 Room 和投递；Agent/Collaboration Runtime 重连 |
| 重复发送消息 | 按 Idempotency-Key 返回原结果 |
| 重复 ACK | 幂等成功 |
| 投递持续失败 | 进入死信并产生告警，不删除原消息 |
| Room 超时 | 标记 timed_out，通知 Collaboration Runtime，不自行生成业务结论 |
| 关闭请求重复 | 返回既有关闭结果，不重复释放容量 |

## 20. 分阶段实施

### 第一阶段：Room 最小闭环

1. Agent Credential 认证；
2. Agent WebSocket 连接和心跳；
3. 可信人员身份绑定；
4. Directory 解析；
5. Room 创建和邀请；
6. Agent 接受邀请后创建 Member Room Session，并回报 `room.joined`；
7. 群消息、定向消息和历史查询；
8. ACK、游标和断线补拉；
9. 结论保存和 Room 关闭；
10. `room.closed` 驱动对应 Member Room Session 关闭；
11. PostgreSQL Outbox 和投递 Worker；
12. 审计和基础指标。

第一阶段还必须完成 Scheduling Solution 一侧的配套接入：

1. 每个启用协作的 Solution 启动时建立 Agent WSS 长连接并注册；
2. 收到邀请后创建隔离 Member Room Session；
3. Room Session 只使用本机可信身份和只读日程能力；
4. `request_team_discussion` 使用真实 Gateway Provider，不再依赖 Fake Provider；
5. Solution 停止时正常注销，异常断线由 Gateway 心跳租约回收。

### 第二阶段：高可靠和协议扩展

- 多实例连接路由；
- Redis Presence；
- 外部消息中间件；
- 多设备个人 Agent；
- 附件和大消息；
- 更细的邀请授权策略。

### 第三阶段：生产治理

- 多租户配额；
- 数据保留和归档策略；
- 合规审计和数据加密；
- 灰度发布与协议版本协商；
- 跨区域部署和容灾。

## 21. 验收标准

- 每个启用协作的Swarm部署可从另一台电脑主动连接Gateway，无需开放入站端口；
- Gateway 能把可信员工身份唯一解析为个人 Agent；
- Room Runtime不需要知道个人电脑的真实IP或A2A URL；
- Leader 发送一次消息即可广播给 Room 当前成员；
- 消息至少投递一次，支持 ACK、重试、去重和断线补拉；
- 邀请遵守 Agent 的协作容量和加入策略；
- Gateway创建Room，但不创建Host或Participant Agent Session；
- Swarm Room Runtime接受邀请后，为每个`room_id`创建隔离的Profile Session；
- Room 消息不能进入个人 Agent 的私人对话 Session；
- Room 关闭后禁止继续发言并释放协作容量；
- Room关闭只要求Swarm Runtime结束对应Room Profile Session，不停止个人Agent或其他Session；
- Gateway 不判断业务结论，也不访问日程等业务 IT 系统；
- 跨租户默认无法发现或邀请个人 Agent。
