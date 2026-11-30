# JiuwenSwarm 讨论室与 Scheduling 资源 UI 设计

## 1. 文档目标

本文定义 Scheduling Agent 迁移为 Swarm 原生 Agent 后的讨论室入口、时间协同表、二次确认和通用资源渲染机制。

UI仍以单一对话区为主。工具执行过程保持可见但只展示安全的阶段、动作和摘要；最终业务结果尽可能以已注册 UI Resource 展示。讨论室的主要信息不是多人自然语言消息流，而是 Room Object 的结构化视图。

## 2. 设计原则

1. 时间协同表是讨论室工作区的主视图；
2. 横轴为参与人，纵轴为候选时间 Slot；
3. Cell 只表达 `available`、`busy` 或空置；
4. 二次确认状态独立显示，不污染 Cell 的忙闲语义；
5. 发起人选择需要二次确认的忙碌 Cell，Agent只给建议；
6. 参与人本人决定是否参加；
7. 用户选择优先，冲突日程协调发生在参会决定之后；
8. Agent 返回 Resource Descriptor，前端决定组件和布局；
9. 不展示模型原始思维链；
10. 超时后基于已有回复总结，不无限等待。

## 3. 页面信息架构

```text
JiuwenSwarm 主界面
├── 对话区
│   ├── 用户消息
│   ├── Agent 执行步骤摘要
│   ├── 交互组件
│   └── 结果资源卡片
├── 讨论室工作区
│   ├── Room 标题 / 状态 / 截止时间
│   ├── 时间协同表（默认主视图）
│   ├── 推荐共同时间
│   └── 只读讨论活动（次级视图）
└── 通知层
    ├── 参与确认
    ├── 超时/失败通知
    └── 冲突日程后续处理
```

创建讨论室后，对话区展示 Room 资源卡片。点击卡片打开讨论室工作区；工作区默认显示时间协同表，而不是聊天记录。

## 4. UI Resource 模型

### 4.1 Resource Descriptor

Agent和Room Runtime只返回稳定描述：

```json
{
  "resource_type": "availability_matrix",
  "resource_id": "room-object-123",
  "version": 7,
  "view_hint": "summary",
  "actions": ["open", "select_busy_cells"]
}
```

字段含义：

| 字段 | 说明 |
| --- | --- |
| `resource_type` | 选择 Renderer 的稳定类型，不是组件类名 |
| `resource_id` | 服务端资源标识 |
| `version` | 用于刷新、并发更新和缓存失效 |
| `view_hint` | `compact`、`summary`、`detail` 等弱提示 |
| `actions` | 当前用户经过授权的操作能力 |

Descriptor 不包含 JSX、CSS、任意表单 Schema 或模型生成的布局代码。

### 4.2 Renderer Registry

```typescript
registerResourceRenderer("schedule", ScheduleCard)
registerResourceRenderer("calendar", CalendarView)
registerResourceRenderer("room", RoomWorkspace)
registerResourceRenderer("availability_matrix", AvailabilityMatrix)
registerResourceRenderer("decision_request", DecisionRequestCard)
```

前端根据 `resource_type` 和当前安装模块选择 Renderer；未注册类型统一降级为通用 JSON/摘要资源卡片，不让模型临时发明组件。

### 4.3 数据读取

Renderer通过 JiuwenSwarm Web Backend 按 `resource_id` 获取资源：

```text
Browser
→ Swarm Resource API
→ identity / membership authorization
→ Room Runtime or domain resource provider
→ redacted resource projection
```

浏览器不直接访问 Collaboration Gateway、客户日程系统或持有服务凭证。

## 5. 时间协同表

### 5.1 布局

| 时间 Slot | 员工甲 | 员工乙 | 员工丙 |
| --- | --- | --- | --- |
| 9:00–10:00 | 空闲 | 忙碌 | — |
| 10:00–11:00 | 忙碌 | 空闲 | 空闲 |

- 横轴参与人较多时水平滚动并冻结时间列；
- 纵轴按时间排序；
- 空置表示尚未获得有效回复；
- 点击 Cell 可以查看依据摘要、更新时间和对应活动，但消息流不是主信息面。

### 5.2 对话区二次确认选择

确定性代码先计算可选范围和推荐 Cell，例如：

- 只允许选择当前为 `busy` 的 Cell；
- 排除已完成或已超时的请求；
- 按最少冲突人数、参与人优先级等明确规则产生推荐；
- Agent可以解释推荐原因，但不能替用户自动选中。

首次收集完成后 Room立即保存结论并关闭。发起人的原对话结果卡片进入选择模式：

1. 推荐 Cell 使用视觉提示但默认不提交；
2. 发起人勾选一个或多个 Cell；
3. 明确显示将询问哪些参与人、哪些 Slot；
4. 发起人点击“发送确认”；
5. Runtime创建独立 Confirmation Batch并投递通知；讨论室保持关闭和只读。

## 6. 参与人通知与决策

参与人收到 `decision_request`：

```json
{
  "request_id": "req-123",
  "title": "员工甲想安排项目评审会",
  "slot": {
    "start_at": "2026-08-24T10:00:00+08:00",
    "end_at": "2026-08-24T11:00:00+08:00"
  },
  "options": ["attend", "decline"],
  "expires_at": "2026-08-21T18:00:00+08:00"
}
```

- 点击“可以参加”：Runtime记录决定，并在确认批次中将该选择视为可参加；原矩阵 Cell仍为 `busy`；
- 点击“不参加”：请求完成，原矩阵 Cell保持 `busy`；
- 未点击：请求保持 Pending，截止后转为 Timeout，原矩阵仍保持不变；
- 决定提交后，发起人的对话结果卡片自动更新，同时通过全局通知提示结果；
- JiuwenSwarm桌面端通过`pywebview`桥接到平台原生通知；点击通知恢复并显示桌面窗口；
- 普通浏览器获得系统通知权限后，即使用户不在 Swarm当前页面，也会收到操作系统通知；
- 原生通知和Web Notification均不可用时，降级为页面内全局通知；
- “可以参加”之后，参与人 Agent可以另行提示是否处理冲突日程，这是新的交互任务。

## 7. 通用 Interaction UI

UI交互分为六类语义，而不是每个业务场景新增一个 Tool：

| 类型 | 用途 | 运行语义 |
| --- | --- | --- |
| `request_input` | 用户填写缺失字段或自由文本 | 同步 Interrupt/Resume |
| `request_selection` | 从候选集合、日期或时间中选择 | 同步 Interrupt/Resume |
| `request_decision` | 同意、拒绝或有限决策 | 同步 Interrupt/Resume |
| `notify_user` | 跨会话或跨用户通知 | 异步投递，不暂停原 Task |
| `present_resource` | 展示已有业务资源 | 返回 Resource Descriptor |
| `report_progress` | 展示安全执行阶段和动作摘要 | 流式事件 |

`request_*` 的提交结果直接恢复被中断的工具调用，不作为新的聊天消息重新让模型猜测上下文。`notify_user` 创建可持久化的异步请求；它和同步中断不是同一种生命周期。

## 8. 讨论室活动视图

活动视图用于解释矩阵变化和故障定位，默认折叠。展示：

- 主持人向哪个 Agent 询问了什么；
- 参与人 Agent 是否回复；
- 哪个 Cell 在何时被更新；
- 哪些请求超时；
- Room何时完成并产生 Outcome。

不展示：

- 模型私有思维链；
- 完整个人日程详情；
- 其他用户无权限查看的定向消息；
- Gateway投递、凭证和租户内部字段。

## 9. 超时与最终总结

Room达到全部完成、明确提前结束或 Deadline 后，Host必须生成总结：

- 找到共同时间：列出共同 Slot和推荐项；
- 没有共同时间：列出已确认事实，并提供由发起人选择忙碌 Cell 的入口；
- 部分回复超时：说明已回复人数、未回复人员和基于现有数据能够得出的结论；
- 二次确认结束：基于只读矩阵快照和参与人决定计算本批次的有效共同时间，不更新原矩阵。

首次总结与矩阵使用同一 Room Object版本。二次确认总结明确标注 Confirmation Batch及其来源版本，避免把新的参会承诺伪装成首次空闲事实。

## 10. 后端和前端改造边界

### 10.1 Swarm平台层

- Interaction Runtime与标准事件；
- Notification Center和跨用户投递入口；
- Resource API与Renderer Registry；
- Room Workspace容器、权限和实时刷新；
- 通用降级、错误和加载态。

### 10.2 Scheduling扩展层

- Availability Matrix Renderer；
- Schedule Card和Calendar View；
- Scheduling Room Template的资源投影；
- 二次确认文案、Cell推荐说明和日程特有操作；
- Scheduling资源的权限最小化规则。

## 11. 验收标准

1. 用户从对话卡片可以打开讨论室；
2. 讨论室默认显示Slot × Participant时间协同表；
3. 矩阵Cell只有忙碌、空闲和空置三种业务含义；
4. 发起人亲自选择二次确认Cell；
5. 参与人本人通过通知作出决定；
6. 参与结果更新独立确认批次而非原矩阵，冲突处理随后独立触发；
7. 所有回复完成或超时后都给发起人明确总结；
8. 刷新页面后可按Resource ID恢复最新状态；
9. 新资源类型可以通过注册Renderer扩展，不修改Agent协议；
10. 浏览器和展示事件不泄露凭证、完整日程或原始思维链。
