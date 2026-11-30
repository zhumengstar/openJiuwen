# Scheduling 讨论室开发改进方案 v0.1

> 架构基线：Scheduling Agent 已迁移为 JiuwenSwarm 原生 Agent；领域能力通过 Expert Harness Package 交付，旧独立 Solution/A2A 链路已退场。

## 1. 方案目标

在现有 Provider 驱动的多人讨论闭环上，逐步改造成由发起人的 Scheduling Agent 主持、
持续维护时间协同表并推动信息收集完成的讨论室。

第一版实际只使用一个讨论室模板：

```text
scheduling_availability.v1
```

该 Room 收集候选时间下所有参与人的空闲或忙碌结果。没有共同时间时，固定代码计算建议 Slot 和
busy Cell；发起人确认或调整后，系统创建独立的 `confirmation_batch.v1`，而不是第二个讨论 Room。

本方案不把主持人建设成新的产品级 Agent。个人对话、参与讨论和主持讨论使用同一套 Scheduling Agent 定义与身份，通过隔离 Session、角色 Skill 和工具白名单形成不同执行模式。

推荐结果可以默认预选，但系统和主持人不得绕过发起人的提交动作直接发送二次确认。

## 2. 当前实现与目标实现的差距

### 2.1 当前可复用能力

截至当前代码，已具备：

- Collaboration Gateway 的 Agent 注册、目录解析和 WSS 长连接；
- `scheduling_availability.v1` 的 Goal、Matrix Object、Runtime State、Outcome 和确定性派生计算；
- Room 创建、成员邀请、加入、回复、矩阵更新、结论、超时与关闭；
- Swarm-native Package、三种 Profile、Profile 级 Prompt/Skill/Tool 装配；
- `request_team_discussion` 及返回原 Scheduling Session 的首轮闭环；
- 独立 Confirmation Batch、跨用户通知、参与人决策与发起人结果回传；
- Availability Board、讨论室卡片、二次确认卡片、偏好设置和系统通知；
- 多 AgentServer 参与同一 Room 的端到端联调。

### 2.2 当前核心问题

| 位置 | 当前行为 | 需要改进为 |
| --- | --- | --- |
| `gateway_collaboration.py` | Provider创建Room、处理回复、写矩阵并形成首轮结论 | Swarm Room Runtime调度`room_host`逐条处理回复、查漏、定向追问和总结 |
| 参与人回复 | 结构化回复可直接写入矩阵 | 增加主持人解析自然语言回复并保留原文证据 |
| Gateway Room | 已保存 Goal、Object、Runtime、Outcome，并通过 SQLite 持久化 | 增加 PostgreSQL Outbox、持久化事件游标、恢复 Worker 和跨实例路由 |
| Room Session | AgentServer当前创建隔离、只读参与人Agent/Session | 由Swarm Room Runtime统一创建并恢复participant/host Profile Session |
| Host Tool | 四个主持人工具已可装配 | 将Room事件真正路由到Host Session并替换Provider聚合主链 |
| UI | 已默认展示Availability Board和独立Room卡片 | 补齐通用Resource Renderer注册与未知类型回退 |
| 存储 | `GatewayStore` 通过 `GatewayStateDatabase` 将 Room、Confirmation Batch 和通知保存到 SQLite；连接和注册仍在内存 | 保持存储边界，增加生产级 Outbox、事件游标、Worker 和多实例恢复 |

## 3. 第一版总体结构

```text
发起人个人对话 Session
    │
    │ request_team_discussion
    ▼
Swarm Room Runtime 创建 Room
    ├── Goal
    ├── Room Object：Availability Matrix
    ├── Runtime：等待项、截止时间、当前阶段
    ├── Messages：原始请求和回复
    └── Outcome
    │
    ├── Scheduling Agent / room_host Profile Session
    │       ├── 主持人 Skill
    │       ├── Room Object Tools
    │       └── 定向询问 Tools
    │
    └── Scheduling Agent / room_participant Profile Session
            ├── 参与人 Skill
            ├── 只读日程 Tools
            ├── 用户通知 Tool
            └── Room 回复 Tool
```

### 3.1 角色与 Agent 的关系

产品上只有 Personal Scheduling Agent。运行时使用三个 Profile：

| Profile | Session | Skill | 允许工具 |
| --- | --- | --- | --- |
| `direct` | 用户个人对话 Session | 现有 Scheduling Skills | 日程 CRUD、发起讨论 |
| `room_participant` | `room:{agent_id}:{room_id}:participant` | `scheduling_room_participant` | 查询本人日程、通知本人、回复 Room |
| `room_host` | `room:{agent_id}:{room_id}:host` | `scheduling_room_host` | 读取矩阵、记录回复、定向询问、提交总结 |

同一个 `agent_id` 可以同时拥有 direct Session 和若干 Room Session，但上下文不得共享。

如果 openJiuwen 当前不能安全地在同一个 Agent 实例上按 Session 动态切换 Ability，不应在并发请求中修改共享 `ability_manager`。实现上可以从同一个 Agent Definition 创建三个受限执行实例；它们仍然代表同一个产品 Agent 和可信身份。

## 4. 讨论室模板

第一版模板由代码注册，不建设模板配置 UI：

```yaml
template_id: scheduling_availability.v1
goal_type: collect_availability_and_find_common_time
object_type: availability_matrix.v1
host_skill: scheduling_room_host
participant_skill: scheduling_room_participant
renderer: availability_board.v1
```

模板负责定义：

- Room 创建时如何根据参与人和候选时间初始化 Object；
- 哪些 Role 可以调用哪些 Room Tool；
- 哪些回复可以写入 Object；
- 如何判断共同时间、收集完成和超时；
- 前端使用哪个 Renderer。

以下变化只生成新的Room实例，不新增模板：

- 会议主题、参与人、候选时间和截止时间变化；
- 发起人选择不同的忙碌单元格。

二次确认不创建新的讨论 Room，而使用独立的`confirmation_batch.v1`资源引用已关闭 Room 的 Availability Matrix快照，不给 Cell增加新的业务状态，也不延长讨论 Room生命周期。

## 5. Room 数据契约

Goal、Object、Runtime 和 Outcome 必须分开。它们可以暂时存放在同一个 Room 文档中，但不能混成一个无语义的 `runtime_state`。

### 5.1 Goal

Goal 在 Room 创建时生成，正常运行中只读：

```json
{
  "goal_id": "goal-001",
  "type": "collect_availability_and_find_common_time",
  "meeting": {
    "title": "项目评审会",
    "duration_minutes": 30,
    "timezone": "Asia/Shanghai"
  },
  "required_participant_ids": ["E001", "E002", "E003"],
  "candidate_time_ids": ["time-1", "time-2"],
  "deadline_at": "2026-08-25T18:00:00+08:00"
}
```

Goal 不保存已经收到的回复，也不由主持人 Tool 修改。

### 5.2 Room Object

第一版 `room_object` 只有一种类型：Availability Matrix。

```json
{
  "object_id": "object-001",
  "object_type": "availability_matrix.v1",
  "revision": 1,
  "participants": [
    {
      "participant_id": "E001",
      "agent_id": "scheduling-e001",
      "display_name": "员工甲"
    },
    {
      "participant_id": "E002",
      "agent_id": "scheduling-e002",
      "display_name": "员工乙"
    }
  ],
  "candidate_times": [
    {
      "time_id": "time-1",
      "start_at": "2026-08-25T14:00:00+08:00",
      "end_at": "2026-08-25T14:30:00+08:00",
      "timezone": "Asia/Shanghai"
    }
  ],
  "cells": [
    {
      "participant_id": "E001",
      "time_id": "time-1",
      "value": null,
      "evidence": null,
      "updated_at": null
    },
    {
      "participant_id": "E002",
      "time_id": "time-1",
      "value": null,
      "evidence": null,
      "updated_at": null
    }
  ]
}
```

`value` 第一版允许：

```text
null        尚未取得结果
available   可以参加
busy        当前忙碌或明确不参加
```

`waiting` 不作为 Availability 事实写入 Cell。某个忙碌 Cell 是否正在等待二次确认，由 Runtime 中的 Confirmation Request 表达，前端可以据此在 Cell 上显示“等待回复”。

主持人只允许更新：

```text
cells[].value
cells[].evidence
cells[].updated_at
```

主持人不允许更新：

- Object 类型、参与人和候选时间；
- Goal；
- 讨论截止时间；
- 个人日程；
- Outcome。

### 5.3 Runtime

Runtime 保存讨论过程状态，不保存 Availability 事实：

```json
{
  "phase": "initial_collection",
  "status": "waiting_responses",
  "pending_requests": [
    {
      "request_id": "request-001",
      "kind": "initial_availability",
      "participant_id": "E002",
      "time_ids": ["time-1"],
      "status": "waiting",
      "sent_at": "2026-08-25T10:00:00+08:00",
      "deadline_at": "2026-08-25T18:00:00+08:00"
    }
  ]
}
```

### 5.4 Outcome

Room 结束时写入：

```json
{
  "status": "achieved",
  "common_time_ids": ["time-1"],
  "responded_participant_ids": ["E001", "E002"],
  "missing_participant_ids": [],
  "summary": "所有必要参与人均可在 8 月 25 日 14:00 参加。",
  "evidence_message_ids": ["msg-101", "msg-102"],
  "completed_at": "2026-08-25T10:05:00+08:00"
}
```

允许的结束状态至少包括：

```text
achieved
resolved_no_common_time
partial_timeout
cancelled
failed
```

## 6. 主持人工具

第一版不向主持人暴露通用 `patch_room_object`。使用领域工具约束可修改范围。

### 6.1 `read_availability_matrix`

用途：读取 Room Object 和服务端计算的缺失项、共同时间。

输入：

```json
{
  "room_id": "room-001"
}
```

输出：

```json
{
  "object": {
    "object_id": "object-001",
    "revision": 5,
    "participants": [],
    "candidate_times": [],
    "cells": []
  },
  "derived": {
    "filled_cells": 5,
    "total_cells": 6,
    "missing_cells": [
      {"participant_id": "E003", "time_id": "time-2"}
    ],
    "common_time_ids": []
  }
}
```

### 6.2 `record_participant_availability`

用途：主持人根据一条参与人回复填写一个或多个 Cell。

输入：

```json
{
  "room_id": "room-001",
  "object_id": "object-001",
  "base_revision": 5,
  "participant_id": "E002",
  "source_message_id": "msg-102",
  "answers": [
    {"time_id": "time-1", "value": "available"},
    {"time_id": "time-2", "value": "busy"}
  ]
}
```

服务端必须校验：

- 调用者是 Room Host；
- Object 属于当前 Room；
- 参与人和候选时间存在；
- `source_message_id` 的发送者与 `participant_id` 匹配；
- Cell 值在允许枚举中；
- `base_revision` 是当前版本；
- 同一来源消息没有被重复处理。

返回更新后的 Revision、修改 Cell 和 Derived Summary。

### 6.3 `ask_room_participant`

用途：主持人对缺失或含糊结果进行定向追问。

输入：

```json
{
  "room_id": "room-001",
  "participant_agent_id": "scheduling-e003",
  "question": "请确认 8 月 25 日 15:00—15:30 是否空闲。",
  "requested_time_ids": ["time-2"],
  "reason": "missing_answer"
}
```

该工具调用现有 Room Message API，但必须设置结构化 Audience 和 Request ID，不能只在文本里拼接 `@Agent`。

### 6.4 `submit_room_summary`

用途：主持人根据当前 Object 生成业务总结并提交。Gateway 在写入 Outcome 前重新计算 Derived Result，不能直接信任模型声称的共同时间。

## 7. 参与人回复协议

Query 应包含明确的候选时间和推荐回复结构，但不把严格 JSON 作为互操作前提。

优先路径：

```text
参与 Agent 返回结构化 availability answers
→ Gateway/Host 校验
→ 主持人填写 Object
```

兼容路径：

```text
参与 Agent 返回自然语言
→ 主持人解释
→ 能确定则填写 Object
→ 不能确定则定向追问
```

参与 Agent 不直接写 Room Object。它只提交 Message，主持人是第一版唯一的 Object 维护者。

二次确认中：

- 用户点击“参加”：参与Agent回复`available`，主持人将原Cell更新为`available`；
- 用户点击“不参加”：参与Agent提交Decision，主持人保持原Cell为`busy`并完成Confirmation Request；
- 用户未回复：不修改 Cell，Confirmation Request 保持 `waiting`；
- 用户点击“参加”后是否调整私人冲突日程，是参与人个人 Session 的后续任务，不阻塞 Room 回复。

## 8. 消息驱动的主持流程

```text
1. Room 创建
2. 初始化 Goal、Availability Matrix 和 Runtime
3. 创建 Host Room Session
4. 主持人向全部参与 Agent 发送首轮 Query
5. 参与 Agent 查询本人日程并回复 Message
6. Gateway 将 Message 投递给 Host Room Session
7. 主持人解释回复
8. 主持人调用 record_participant_availability
9. Gateway 原子更新 Object 并发布 room.object.updated
10. 服务端计算 missing_cells 和 common_time_ids
11. 存在缺失或歧义时，主持人定向追问
12. 收集完成时，主持人提交总结
13. 到达截止时间时，Runtime 停止等待并触发主持人基于当前 Object 总结
14. 写入 Outcome，Room 进入只读并关闭
```

共同时间和 Cell 完成度必须由确定性代码计算。主持人负责理解消息、选择追问对象和生成自然语言总结，不负责凭感觉判断矩阵是否满足条件。

## 9. Gateway 改造

### 9.1 Model

在 `agent_collaboration_gateway/models.py` 增加：

- `RoomTemplateId`；
- `RoomGoal`；
- `AvailabilityMatrix`、`AvailabilityCell`；
- `RoomRuntime`、`PendingRequest`；
- `RoomOutcome`；
- `RecordAvailabilityRequest`；
- `SecondaryConfirmationRequest`。

`RoomCreateRequest` 增加 `template_id`、Goal 参数和 Candidate Times。创建 Room 时由 Gateway 初始化 Object，不允许发起 Agent上传任意 Object JSON。

### 9.2 Store/Repository

在 `GatewayStore` 增加原子方法：

```text
get_room_object
record_availability
create_pending_request
resolve_pending_request
conclude_from_object
timeout_room
```

当前已通过 `GatewayStateDatabase` 增加 SQLite 单实例持久化，保存 Room、Confirmation Batch 和
Action Notification 的 JSON 状态；内存中的 `GatewayStore` 仍负责原子业务操作，写操作后同步保存。
生产阶段再抽出可替换 `GatewayRepository`，并将下列逻辑结构映射到 PostgreSQL 和 Outbox：

```text
rooms
  id
  tenant_id
  template_id
  goal_json
  object_json
  runtime_json
  outcome_json
  object_revision
  status
  created_at
  closed_at

room_messages
room_events
```

参与人和时间维度保存在 `object_json`，不为每个参与人或时间建立动态数据库列。

### 9.3 API

新增：

```text
GET  /v1/rooms/{room_id}/object
POST /v1/rooms/{room_id}/object/availability
POST /v1/rooms/{room_id}/questions
POST /v1/rooms/{room_id}/secondary-confirmations
POST /v1/rooms/{room_id}/summary
```

保留现有 Room Message API作为原始交流记录。

### 9.4 事件

新增 WSS/前端事件：

```text
room.object.created
room.object.updated
room.request.created
room.request.resolved
room.action.required
room.summary.created
room.timed_out
```

参与 Agent 回复必须投递给 Room Leader。当前 Gateway 只将 Room 广播发送给 joined members，Host 主要依赖轮询；需要补充 Leader 收件逻辑，并避免把 Leader 自己发送的消息再次触发 Host。

## 10. Scheduling Expert Harness Package 改造

### 10.1 Agent Definition与Profile装配

将`factory.create_agent(..., read_only=False)`的旧布尔分支迁移为Package中的显式Profile：

```python
build_agent_spec(settings, profile="direct")
build_agent_spec(settings, profile="room_participant")
build_agent_spec(settings, profile="room_host")
```

工具白名单：

```text
direct:
  query/get/create/update/delete schedule
  request_team_discussion
  request_input/request_selection/request_decision
  present_resource/report_progress

room_participant:
  query/get schedule
  notify_user
  reply_to_room
  request_input/request_decision
  present_resource/report_progress

room_host:
  read_availability_matrix
  record_participant_availability
  ask_room_participant
  submit_room_summary
  request_selection/present_resource/report_progress
```

### 10.2 Room Session

Room Session由Swarm Room Runtime创建；Package只声明Profile、Skill、ToolSet和状态隔离要求：

```text
room_id
session_id
role: host | participant
last_event_sequence
seen_event_ids
lock
```

同一 Agent 在同一 Room 中只允许一个 Host Session；Participant Session 不读取 Host Session 的上下文。

### 10.3 Skill

新增：

```text
skills/scheduling_room_host/SKILL.md
skills/scheduling_room_participant/SKILL.md
```

主持人 Skill 只规定：

- 收到参与人回复后先识别对应 Participant 和 Candidate Time；
- 明确结果调用记录工具；
- 不完整或含糊结果使用定向询问工具；
- 以 Room Object 为事实源，不从聊天记录重新猜整张表；
- 不替发起人选择二次确认 Cell；
- 超时后基于现有 Object 总结并明确未回复者。

### 10.4 Collaboration Provider迁移

迁移期重构`GatewayCollaborationProvider`：

- 保留目录解析、Room 创建、等待最终 Outcome、将结果返回原 Tool Session；
- 删除 `_collect_opinions` 和 `_synthesize_conclusion` 的主业务职责；
- Room创建后委托Swarm Room Runtime启动或恢复Host Session；
- 由Room Runtime、Host Session和Gateway Object推动讨论；
- Provider 只等待 Room 进入终态，不再自行读取所有意见后求交集。

## 11. JiuwenSwarm 前端改造

### 11.1 页面层级与入口

时间协同表和聊天过程不直接塞进 Scheduling Agent 的普通回答气泡。页面分为两层：

```text
JiuwenSwarm 主对话区
└── Discussion Room Card
        └── 点击“查看协调进度”
                └── 独立 Discussion Room Workspace
```

主对话区中的 Discussion Room Card 只展示：

- 会议主题；
- 当前阶段；
- 已回复人数/总人数；
- 是否已经找到共同时间；
- 截止时间；
- “查看协调进度”入口。

点击卡片后，在 JiuwenSwarm 中打开一个独立 Room Tab/Workspace。桌面端由该 Workspace 占据主内容画布，不使用狭窄右侧 Drawer 承载完整协同表；用户可以在 Room Tab 和原 Scheduling Agent 对话 Tab 之间切换。关闭 Room Tab 不会关闭后台讨论。

### 11.2 Room Workspace 布局

Room Workspace 固定采用以下布局：

```text
┌──────────────────────────────────────────────────────────────┐
│ Room Header：主题 / 阶段 / 截止时间 / 返回原对话            │
├──────────────────────────────────────────────────────────────┤
│ Current Summary：已回复、未回复、当前结论、发起人待处理动作  │
├──────────────────────────────────────────────────────────────┤
│                                                              │
│ Availability Board（默认展开，占据主要画布）                 │
│                                                              │
├──────────────────────────────────────────────────────────────┤
│ Action Area：选择忙碌 Cell、发起二次确认、结束本轮           │
├──────────────────────────────────────────────────────────────┤
│ 协作记录（默认折叠，可展开为消息时间线）                      │
└──────────────────────────────────────────────────────────────┘
```

时间协同表是 Room 的主视图和事实视图；聊天过程只用于追溯“主持人问了什么、哪个 Agent 如何回复、为什么更新了某个 Cell”，不与协同表争夺默认视觉空间。

协作记录展开后按时间显示：

- 主持人的群体询问和定向询问；
- 参与 Agent 的业务回复；
- 用户本人作出的“参加/不参加”决定；
- Object 更新摘要及其来源 Message；
- 超时和最终总结。

不展示模型隐藏推理、完整个人日程、凭据和底层无关 Tool Chunk。

### 11.3 Room 默认信息优先级

点击讨论卡片后，默认展示：

1. 会议主题、阶段和截止时间；
2. Availability Board；
3. 已回复、未回复和当前共同时间摘要；
4. 发起人可执行动作；
5. 折叠的消息记录。

### 11.4 Availability Board

```text
行：Candidate Time
列：Participant
Cell：null / available / busy
```

当 Runtime 存在针对某个 busy Cell 的等待请求时，UI显示“等待回复”，但不覆盖 Object 中原始 `busy` 事实。

### 11.5 发起人二次确认

没有共同时间时：

1. Gateway 使用固定代码计算 Secondary Confirmation Recommendation；
2. Availability Board 高亮建议的 Candidate Time，并默认选中对应 busy Cell；
3. 发起人检查预选结果，可以取消、增加或直接接受；
4. 发起人点击“向这些参与人确认”后，前端提交 `secondary-confirmations`；
5. Gateway 创建 Pending Request并通知对应参与 Agent；
6. 用户回复后 Object 更新，Board实时刷新；
7. 收齐或超时后主持人形成新总结。

推荐结果由确定性代码产生，Agent负责解释推荐依据，不能替用户提交选择。

建议算法第一版固定为：

```text
1. 排除已经完成且确定不可行的Candidate Time；
2. 统计每个Candidate Time尚未取得结果的人数；
3. 统计每个Candidate Time的required busy人数；
4. 优先选择unknown最少、busy最少的Candidate Time；
5. 分数相同时按 Candidate Time 原始顺序排序；
6. 默认最多预选前三个 Candidate Time；
7. 对入选时间默认选择其中全部 required busy Cell作为确认对象。
```

算法输出 `recommendation_id`、推荐 Time、预选 Cell和可解释分数。发起人提交时携带 `recommendation_id` 与 Object Revision，服务端重新校验，防止基于过期表格发送确认。

### 11.6 前端数据来源

页面首次打开读取 Object Snapshot，后续订阅 `room.object.updated`。收到事件后按 Revision更新；Revision不连续时重新拉取 Snapshot，不能仅依赖聊天消息在浏览器中重建表格。

### 11.7 通用 Interaction 与 Resource 分类

这里的六类是Runtime交互语义，不要求全部暴露成可由模型任意调用的Agent Tool。`request_*`使用Interrupt/Resume，`notify_user`使用异步通知，`present_resource`返回资源引用，`report_progress`使用标准流事件。

#### A. `request_input`：补充信息

用于收集文本、数字、日期、时间、时长以及少量表单字段。

```json
{
  "request_id": "ui-001",
  "title": "补充会议信息",
  "input_schema": {
    "type": "object",
    "properties": {
      "duration_minutes": {"type": "integer", "title": "会议时长"}
    },
    "required": ["duration_minutes"]
  },
  "presentation": "compact_form"
}
```

#### B. `request_selection`：从候选集合中选择

用于单选、多选、候选卡片选择以及对现有资源进行局部选择。选项数量大或已有专业视图时，不复制全部数据，而是引用 Resource。

```json
{
  "request_id": "ui-002",
  "title": "选择需要二次确认的时间",
  "selection_mode": "multiple",
  "resource_ref": {
    "type": "availability.matrix",
    "room_id": "room-001",
    "object_id": "object-001",
    "revision": 8
  },
  "recommendation_ref": "recommendation-001",
  "selectable": "busy_cells",
  "presentation": "resource_selection",
  "submit_label": "向这些参与人确认"
}
```

固定代码负责生成 Recommendation和预选项；主持人只能引用 `recommendation_ref` 发起选择，不能自行伪造推荐 Cell。前端使用 Availability Board Renderer进入选择模式。

#### C. `request_decision`：作出明确决定

用于参加/不参加、接受/拒绝、批准/取消等少量互斥决策。与普通 Selection区分，是因为 Decision通常会恢复一个等待中的任务或授权后续动作。

```json
{
  "request_id": "ui-003",
  "decision_type": "attendance_confirmation",
  "title": "项目评审会邀请",
  "description": "8 月 25 日 15:00—15:30 是否可以参加？",
  "choices": [
    {"id": "attend", "label": "参加", "intent": "positive"},
    {"id": "decline", "label": "不参加", "intent": "negative"}
  ],
  "subject_ref": {
    "room_id": "room-001",
    "request_id": "confirmation-001"
  }
}
```

日程创建、修改、删除的最终授权也使用该大类，但 `decision_type` 为 `action_approval`，并且必须引用服务端已经生成的 Action Proposal。

#### D. `present_resource`：展示已有结构化资源

用于要求前端打开、置顶或以内联方式展示一个已经存在的资源。Agent只传 Resource Reference和允许的 View Hint，不重新生成业务数据。

```json
{
  "request_id": "ui-004",
  "resource_ref": {
    "type": "schedule.collection",
    "id": "schedule-result-001",
    "version": 1
  },
  "presentation": "inline",
  "view_hint": "week"
}
```

资源类型与Renderer映射：

| Resource Type | 可用 Renderer |
| --- | --- |
| `schedule.collection` | list/day/week |
| `schedule.item` | detail_card |
| `availability.matrix` | board |
| `room.outcome` | result_card |
| `action.proposal` | change_preview |

Availability Board作为Room默认主视图时由页面自动加载；只有需要在对话中内联、打开或重新聚焦它时才调用 `present_resource`。

#### E. `notify_user`：异步通知

用于Agent不在当前活跃对话中、但需要提醒所属用户处理某件事的场景。通知只负责投递和入口，不复制完整交互定义。

```json
{
  "notification_id": "notification-001",
  "title": "有一个会议时间需要确认",
  "summary": "项目评审会 · 8月25日 15:00",
  "priority": "normal",
  "interaction_ref": "ui-003"
}
```

点击通知后打开对应的 `request_decision`。二次确认弹窗属于该组合：`notify_user + request_decision`。

#### F. `report_progress`：报告阶段进度

用于展示可折叠的计划、阶段、等待对象和完成摘要，不承载隐藏思维链。

```json
{
  "progress_id": "progress-001",
  "phase": "participant_responses",
  "status": "waiting",
  "title": "正在等待参与人回复",
  "summary": "已回复 2/4 人",
  "resource_ref": {
    "type": "availability.matrix",
    "id": "object-001"
  }
}
```

确定性 Runtime事件可以直接生成 Progress；需要业务语义说明时主持人也可以调用该 Tool。前端将同一 `progress_id` 的更新合并展示。

#### 分类边界

| 用户意图 | 使用的大类 |
| --- | --- |
| “会议多长时间？” | `request_input` |
| “从这些时间中选择几个” | `request_selection` |
| “参加还是不参加？” | `request_decision` |
| “把查询结果显示成周视图” | `present_resource` |
| “提醒不在当前页面的参与人” | `notify_user` |
| “展示正在等待谁回复” | `report_progress` |

这些交互共享统一外层字段：`request_id`、`schema_version`、`subject_ref`和`expires_at`。同步`request_*`的恢复关联由Runtime内部维护，不要求Agent或浏览器传入`resume_session_id`。业务数据必须先由领域Tool或Runtime生成，交互层只引用或收集，不允许模型输出HTML、React组件或任意AG-UI组件树。

AG-UI负责传输Tool Call、Tool Result、Room State和用户响应。JiuwenSwarm使用：

```text
tool_name + schema_version + presentation/resource_type
→ registered renderer
```

未知类型回退为通用表单、选项列表、结构化详情或文本进度，不阻断Agent运行。

## 12. 开发阶段

### 当前阶段状态

| 阶段 | 状态 | 说明 |
| --- | --- | --- |
| 契约与确定性计算 | 已完成 | 使用 `scheduling_availability.v1`，矩阵 Revision、幂等和共同时间由代码计算 |
| Gateway Object API | 已完成（SQLite 单实例版） | Object、更新、总结、二次确认推荐、Confirmation Batch 和冲突通知持久化已实现 |
| 主持人 Agent 闭环 | 部分完成 | Profile、Skill 和四个 Tool 已有；Provider 仍是首轮主链 |
| 二次确认与 HITL | 已完成第一版 | 发起人选择、参与人决策、通知和结果回传已实现 |
| JiuwenSwarm UI | 已完成领域版 | Board、Room、确认、偏好与系统通知已实现；通用 Renderer Registry 仍待完善 |
| 持久化与恢复 | 部分完成 | Room、Confirmation Batch 和冲突通知已使用 SQLite；尚无 PostgreSQL Outbox、持久化事件游标、恢复 Worker 和多实例路由 |

### 阶段一：冻结契约和确定性计算

- 定义`scheduling_availability.v1`模板和`confirmation_batch.v1`非Room资源；
- 定义 Goal、Object、Runtime、Outcome Pydantic 模型；
- 实现 Matrix 初始化、Cell 更新、缺失项和共同时间计算；
- 完成模型、并发 Revision 和幂等单元测试。

交付标准：不接模型，仅用 API即可创建矩阵、逐格更新并得到正确共同时间。

### 阶段二：Gateway Object API和事件

- 扩展 RoomCreateRequest；
- 增加 Object读写和定向问题 API；
- 增加 Leader事件投递；
- 增加 Object Revision和更新事件；
- 保留现有消息接口和兼容读取。

交付标准：测试客户端可以创建 Room、模拟参与回复、更新矩阵并订阅更新。

### 阶段三：主持人 Agent闭环

- 增加 `room_host` Profile、Session和 Skill；
- 实现四个主持人工具；
- 将参与回复路由给 Host Session；
- 支持结构化回复和自然语言解释；
- 删除 Provider中的直接意见求交集职责。

交付标准：主持人能处理多人异步回复、定向追问缺失时间并根据 Object生成总结。

### 阶段四：二次确认和 Human-in-the-loop

- 实现确定性的 Secondary Confirmation Recommendation计算；
- 主持人使用 `request_selection` 引用 Recommendation，并在 Board中展示预选结果；
- 增加发起人选 Cell API；
- 增加参与人通知和按钮回传协议；
- 使用 `notify_user + request_decision` 完成参与人的参加确认；
- 点击“参加”更新为 `available`；
- 点击“不参加”保持 `busy`，只将Pending Request标记为已完成；
- 点击“参加”后单独触发私人冲突处理，不阻塞 Room。

交付标准：二次确认完全由发起人和参与人本人决定，Agent不替人作决定。

### 阶段五：JiuwenSwarm Availability Board

- 实现 Board Renderer；
- 接入 Snapshot和Patch事件；
- 实现建议 Candidate Time高亮、busy Cell预选、调整和二次确认提交；
- 接入Interaction与Resource Renderer及通用回退展示；
- 实现超时、部分结果和折叠消息视图。

交付标准：用户无需阅读群聊即可判断收集进度和共同时间。

### 阶段六：持久化和发布加固

- 已完成 SQLite 单实例状态持久化；
- 抽取生产级 Repository，并实现 PostgreSQL Outbox 与持久化事件游标；
- 增加 Room恢复、超时 Worker和只读归档；
- 增加审计、指标、日志脱敏；
- 完成断线恢复、重复消息、并发更新和跨租户测试。

## 13. 测试改造

现有 `test_layer_4_multi_agent_room_selects_common_time_and_returns_to_initiator` 应拆成以下验收场景：

1. 创建 Room 后生成正确的 `participants × candidate_times` 空矩阵；
2. 三个参与 Agent回复后，主持人逐条更新对应 Cell；
3. 回复只覆盖消息明确涉及的 Candidate Time；
4. 结构化回复走快速路径；
5. 自然语言回复由主持人解释后正确填表；
6. 含糊回复不填表，并定向追问对应 Agent；
7. 所有人都对某个时间返回`available`时得到共同时间；
8. 所有初次回复收齐但没有共同时间时返回无共同时间总结；
9. 固定算法正确生成建议 Candidate Time和预选 busy Cell；
10. 发起人可以接受、取消或调整预选结果，提交前不发送二次确认；
11. 参与人点击“参加”后Cell更新为`available`；
12. 点击“不参加”后Cell保持`busy`，Pending Request完成；
13. 超时后停止等待，保留已有 Cell并总结未回复者；
14. 重复 Message不造成重复更新；
15. 过期 Revision更新被拒绝并要求主持人重新读取；
16. Participant Agent不能调用 Object更新接口；
17. Host Agent不能修改参与人的个人日程；
18. Room关闭后 Object只读；
19. 原个人 Scheduling Session收到最终结构化 Outcome并继续原任务。

## 14. 代码改动清单

| 模块 | 主要改动 |
| --- | --- |
| `agent-collaboration-gateway/models.py` | 增加模板、Goal、Matrix、Runtime、Outcome和更新请求模型 |
| `agent-collaboration-gateway/store.py` | 增加 Object初始化、读取、原子更新、Derived计算、超时和终态方法 |
| `agent-collaboration-gateway/app.py` | 增加 Object、问题、二次确认和总结接口及事件投递 |
| `collaboration_gateway_client.py` | 增加新的类型化客户端方法，支持 Audience、reply_to和request_id |
| Scheduling Package `profiles/` | 定义direct、room_participant和room_host Profile及最小工具白名单 |
| Scheduling Package `providers/` | 注册Schedule、Room和Resource Provider Spec |
| Swarm `RoomRuntime` | 创建/恢复Host与Participant Session并处理Room事件 |
| Swarm `InteractionRuntime` | 实现input、selection和decision的Interrupt/Resume语义 |
| Swarm `NotificationRouter` | 实现跨用户异步通知、超时和幂等 |
| `skills/` | 增加主持人和参与人 Room Skill |
| `gateway_collaboration.py` | 迁移期只负责兼容旧链路；切换后由Room Runtime的Gateway Client取代 |
| `tests/e2e/test_scheduling_acceptance.py` | 用 Object更新、主持追问、HITL和超时场景替换一次性求交集测试 |
| JiuwenSwarm前端 | 增加Availability Board、Room Workspace、Resource Renderer Registry和二次确认交互 |

## 15. 第一版明确不做

- 不建设通用讨论室模板编辑器；
- 不支持任意自然语言 Goal 自动生成 Object Schema；
- 不支持 Excel作为运行态数据源；
- 不允许参与 Agent直接写 Room Object；
- 不让主持人绕过确定性推荐和发起人确认，自主发送二次确认；
- 不在 Room中修改参与人的私人冲突日程；
- 不为投票、审批、调研等其他 Object提前抽象通用 DSL；
- 不依赖聊天消息在前端临时推导完整协同表。

## 16. 完成定义

当以下链路在真实多进程 E2E 中通过时，本次改进完成：

```text
用户通过自己的 Scheduling Agent发起多人约会
→ 创建 scheduling_availability.v1 Room
→ 发起人的同一 Scheduling Agent以 Host Session主持
→ 参与人的 Scheduling Agent查询各自日历并回复
→ 主持人逐条填写 Room Object
→ JiuwenSwarm实时显示 Availability Board
→ 主持人对缺失信息定向追问
→ 找到共同时间，或收齐后明确无共同时间
→ 没有共同时间时由固定算法给出预选结果，发起人确认或调整二次确认 Cell
→ 参与人本人作出参加或不参加决定
→ Object更新并形成新结论
→ 超时则停止等待并基于现有结果总结
→ Outcome返回原 Scheduling Session
→ 最终日程写操作仍遵循个人 Agent现有确认策略
```
