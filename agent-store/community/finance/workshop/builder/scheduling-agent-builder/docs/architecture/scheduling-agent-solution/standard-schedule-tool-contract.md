# Standard Schedule Tool Contract

## 1. 目标与适用边界

本契约定义 Scheduling Agent 的五类 Schedule Tool 与 Schedule Adapter 之间稳定的日程业务语义，使不同客户的日程 IT 系统可以通过适配器接入。

本契约不定义客户 IT 系统的 URL、HTTP Method、数据库结构和内部业务模型，也不定义身份获取与鉴权实现。每次 Adapter 调用必须同时接收业务输入和 [Tool Identity Context](./tool-identity-context-contract.md)，最终鉴权由客户 IT 系统完成。

第一阶段采用“单身份单工作日历、共享日程同步”的模型：每个有效身份只对应一个个人工作日历，
但一个多人日程可以通过同一 `schedule_id` 同步到召集人、创建人和参与人的个人日历。因此：

- 不定义 Calendar 资源；
- Tool 输入不包含 `calendar_id`；
- Tool 输入不包含用于切换当前身份或指定日历所有者的字段；
- `convener_id`、`attendee_ids` 和查询用 `participant_ids` 是日程业务参与人标识，不是身份切换字段；
- Schedule Adapter 根据 `Cookie`、`Authorization` 调用该身份对应的个人工作日历；
- Agent 不能冒充其他用户或直接操作其他用户的个人日历；多人日程同步和授权由客户日程系统负责。

## 2. 通用约定

### 2.1 Tool 名称

| Tool | 类型 | 说明 |
| --- | --- | --- |
| `create_schedule` | 写 | 创建个人或多人共享日程 |
| `query_schedules` | 读 | 查询时间范围内的个人日程列表 |
| `get_schedule` | 读 | 获取指定个人日程详情 |
| `update_schedule` | 写 | 修改指定个人日程 |
| `delete_schedule` | 写 | 删除指定个人日程 |

### 2.2 数据格式

- Tool 输入使用 Pydantic Model，并设置 `extra="forbid"`；
- 定时日程使用包含 UTC offset 的 ISO 8601 日期时间和 IANA timezone；
- 全天日程使用 ISO 8601 日期，结束日期采用排他语义；
- `schedule_id` 是客户 IT 系统返回的不透明共享日程标识，Agent 不解析或生成；
- 客户系统可以为每个参与人的日历条目维护独立 `event_id`，但它属于 Provider 内部同步标识，
  不替代标准 Tool 的 `schedule_id`；
- 空字符串不等同于字段缺失；
- ToolCard 的模型可见输入不得包含 `calendar_id`、当前认证身份、Cookie、Authorization 或允许切换
  日历所有者的字段；业务所需的召集人和参与人工号可以出现在明确命名的业务字段中。

### 2.3 通用日程对象

```json
{
  "schedule_id": "opaque-id",
  "convener_id": "E001",
  "created_by": "E004",
  "attendee_ids": ["E002", "E003", "E004"],
  "participants": [
    {"user_id": "E001", "display_name": "员工甲", "role": "CONVENER"},
    {"user_id": "E002", "display_name": "员工乙", "role": "ATTENDEE"},
    {"user_id": "E003", "display_name": "员工丙", "role": "ATTENDEE"},
    {"user_id": "E004", "display_name": "员工丁", "role": "ATTENDEE"}
  ],
  "title": "项目周会",
  "time": {
    "type": "TIMED",
    "start_at": "2026-08-14T10:00:00+08:00",
    "end_at": "2026-08-14T11:00:00+08:00",
    "timezone": "Asia/Shanghai"
  },
  "status": "CONFIRMED",
  "location": "A301",
  "description": "可选说明",
  "reminders": [],
  "tags": [],
  "version": "opaque-version"
}
```

当前标准返回字段为 `schedule_id`、`convener_id`、`created_by`、`attendee_ids`、`participants`、
`title`、`time` 和 `status`。`participants` 至少包含 `user_id`、`display_name` 和 `role`，用于 UI
展示“工号 + 姓名”；匹配、权限和同步仍以稳定工号为准。位置、说明、提醒、标签和版本等字段由
客户系统能力决定；不支持的可选字段应省略，不使用虚假默认值。

`time` 是以下两种互斥结构之一：

```json
{
  "type": "TIMED",
  "start_at": "2026-08-14T10:00:00+08:00",
  "end_at": "2026-08-14T11:00:00+08:00",
  "timezone": "Asia/Shanghai"
}
```

```json
{
  "type": "ALL_DAY",
  "start_date": "2026-08-14",
  "end_date": "2026-08-15"
}
```

`TIMED` 的 `end_at` 必须晚于 `start_at`。`ALL_DAY` 的 `end_date` 必须晚于 `start_date`，且不包含在日程内；上述示例表示仅覆盖 8 月 14 日全天。

第一阶段返回的有效日程 `status` 为 `CONFIRMED`。删除后的日程不要求继续返回为可查询对象。

### 2.4 通用结果

```json
{
  "code": "SUCCESS",
  "message": "human-readable summary",
  "data": {},
  "request_id": "downstream-request-id"
}
```

| code | 语义 |
| --- | --- |
| `SUCCESS` | IT 系统已确认操作成功 |
| `NOT_FOUND` | 指定日程不存在或当前身份不可见；是否区分由 IT 系统决定 |
| `CONFLICT` | 时间、版本或客户业务规则冲突 |
| `FORBIDDEN` | IT 系统拒绝当前身份执行该操作 |
| `INVALID_ARGUMENT` | 输入不符合客户业务规则 |
| `UNAVAILABLE` | IT 系统暂时不可用，且未执行写操作 |
| `UNKNOWN_RESULT` | 无法确认写操作是否已经生效 |

`message` 用于给 Agent 解释结果，不得包含凭据、内部堆栈或未授权数据。`request_id` 在下游提供时原样返回。

## 3. Create Schedule

### 3.1 输入

```json
{
  "title": "项目周会",
  "time": {
    "type": "TIMED",
    "start_at": "2026-08-14T10:00:00+08:00",
    "end_at": "2026-08-14T11:00:00+08:00",
    "timezone": "Asia/Shanghai"
  },
  "location": "A301",
  "description": "可选说明",
  "convener_id": "E001",
  "attendee_ids": ["E002", "E003", "E004"],
  "reminders": [],
  "tags": []
}
```

必填：`title`、`time`。`convener_id` 可选，省略时表示当前认证用户是召集人；`attendee_ids`
可为空。创建人始终会获得该日程的个人日历条目；第一版即使创建人是代为安排的秘书，也视为
参与人并同步日程。`time` 必须完整符合 `TIMED` 或 `ALL_DAY` 结构，不能混用日期与日期时间字段。

### 3.2 输出

成功时 `data.schedule` 返回 IT 系统实际创建的完整日程对象。Agent 必须以返回值而不是请求值作为创建结果。

## 4. Query Schedules

### 4.1 输入

```json
{
  "range_start": "2026-08-14T00:00:00+08:00",
  "range_end": "2026-08-15T00:00:00+08:00",
  "timezone": "Asia/Shanghai",
  "keywords": "周会",
  "text_query": "星云客户",
  "participant_ids": ["E002"],
  "match_mode": "ALL",
  "status": "CONFIRMED",
  "page_size": 50,
  "page_token": null
}
```

必填：`range_start`、`range_end`、`timezone`，且 `range_end` 晚于 `range_start`。

`keywords` 保留为标题关键词兼容字段；`text_query` 用于主题、说明和客户侧允许的可搜索文本模糊
匹配。`participant_ids` 只筛选当前身份本来就有权查看的日程，不扩大可见范围；`match_mode=ALL`
表示日程同时包含全部指定参与人，`ANY` 表示包含任一参与人。查询“我和员工丙的日程”时，当前用户
由 Identity Context 隐式限定，业务输入只需要传员工丙的工号，不能把员工丙的全部个人日程作为结果。

查询返回与请求时间范围发生重叠的日程，而不是只返回开始时间落在范围内的日程。对于定时日程，重叠条件为：

```text
schedule.end_at > range_start
AND
schedule.start_at < range_end
```

边界采用半开区间：结束时间等于 `range_start` 或开始时间等于 `range_end` 时不重叠。对于全天日程，Adapter 按 `timezone` 将 `start_date`、`end_date` 解释为本地午夜形成半开区间，再应用相同的重叠规则。

### 4.2 输出

```json
{
  "code": "SUCCESS",
  "message": "",
  "data": {
    "items": [],
    "next_page_token": null
  },
  "request_id": "request-id"
}
```

无匹配日程属于 `SUCCESS`，`items` 返回空数组，不返回 `NOT_FOUND`。

## 5. Get Schedule

### 5.1 输入

```json
{"schedule_id": "opaque-id"}
```

### 5.2 输出

成功时 `data.schedule` 返回日程详情。不存在或当前身份不可见时，遵循 IT 系统映射返回 `NOT_FOUND` 或 `FORBIDDEN`，Adapter 不自行推断。

## 6. Update Schedule

### 6.1 输入

```json
{
  "schedule_id": "opaque-id",
  "changes": {
    "time": {
      "type": "ALL_DAY",
      "start_date": "2026-08-15",
      "end_date": "2026-08-16"
    }
  },
  "expected_version": "opaque-version"
}
```

`changes` 至少包含一个允许修改的字段，只表达本次变更，不发送未修改字段。修改时间时必须传递完整的 `time` 结构，因此允许在 `TIMED` 与 `ALL_DAY` 之间转换。禁止通过 `changes` 修改 `schedule_id`、当前认证身份或状态。第一版参与人集合不通过 Update Tool 修改；客户系统按 `created_by`、`convener_id` 和自身规则判断修改权限，并负责将共享日程变更同步到各参与人条目。若客户系统支持并发版本控制，Adapter 必须映射 `expected_version`；版本不匹配返回 `CONFLICT`。

### 6.2 输出

成功时 `data.schedule` 返回修改后实际生效的完整日程对象和新版本。

## 7. Delete Schedule

### 7.1 输入

```json
{
  "schedule_id": "opaque-id",
  "expected_version": "opaque-version"
}
```

`schedule_id` 必填，`expected_version` 可选。第一版 Delete 表示取消当前身份有权管理的共享日程，
客户系统负责同步删除或失效各参与人的日历条目；无权管理时返回 `FORBIDDEN`。客户 IT 系统可以
采用软删除或物理删除，但 Adapter 对 Agent 暴露统一的删除语义。

### 7.2 输出

成功时至少返回：

```json
{
  "code": "SUCCESS",
  "message": "Schedule deleted",
  "data": {
    "schedule_id": "opaque-id",
    "deleted": true
  },
  "request_id": "request-id"
}
```

删除成功后不得要求客户 IT 系统继续返回完整日程对象。会议取消通知等语义不属于 `delete_schedule`。

## 8. 幂等、重试与并发

- `query_schedules`、`get_schedule` 的 ToolCard 声明 `idempotent=True`；
- `create_schedule`、`update_schedule`、`delete_schedule` 默认声明 `idempotent=False`；
- 写操作的幂等标识由 Tool 执行层或 Adapter 管理，不作为模型输入；
- 只有 Adapter 能保证重试复用同一幂等标识、且客户 IT 系统提供相应保证时，写 Tool 才能声明 `idempotent=True`；
- 写 Tool 默认 `parallel_safe=False`；
- 写操作超时且无法判断结果时返回 `UNKNOWN_RESULT`，不得自动重复写入；
- Update 和 Delete 应在客户系统支持时使用版本条件避免覆盖并发变更。

## 9. Adapter 映射要求

Adapter 必须：

1. 将 Tool 领域输入转换为客户 IT 系统接口参数；
2. 同时透传 Tool Identity Context；
3. 将客户返回映射到统一结果码和数据结构；
4. 保留下游 `request_id`、版本和分页信息；
5. 不虚构客户系统未返回的成功、权限或业务数据；
6. 无法确认写操作结果时返回 `UNKNOWN_RESULT`。

客户特有字段可以保留在 `data.extensions` 中，但不得改变通用字段语义。

## 10. Contract Test 最小集合

- 五类操作的成功路径；
- 输入缺失、额外字段和非法时间范围；
- 定时日程、全天日程以及二者互转；
- 查询区间完全包含、部分重叠、首尾边界相等和全天日程重叠；
- 空查询结果；
- 多人日程创建后，召集人、创建人和参与人的日历条目均完成同步；
- 同一共享 `schedule_id` 与各用户独立 `event_id` 的映射不会互相覆盖；
- 主题模糊查询、参与人筛选以及 `ALL`/`ANY` 匹配；
- `participants` 返回稳定工号、姓名快照和角色；
- NOT_FOUND、CONFLICT、FORBIDDEN 和 INVALID_ARGUMENT 映射；
- UNAVAILABLE 与 UNKNOWN_RESULT 的区分；
- 版本冲突；
- 写操作幂等声明与客户接口能力一致；
- 身份上下文被传入每次 Adapter 调用。
