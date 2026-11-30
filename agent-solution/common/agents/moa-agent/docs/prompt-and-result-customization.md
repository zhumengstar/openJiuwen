# 提示词、脚本结果与确认展示定制

## 1. 关键提示词外置

默认提示词位于 `src/main/resources/prompts/`，可直接作为定制文件的起点；不配置时保持原默认规则。
在宿主应用的外部 application.yml 中按需覆盖，路径支持 `file:` 与 `classpath:`：

```yaml
moa:
  prompts:
    orchestration: file:./config/prompts/orchestration.md
    native-skill: file:./config/prompts/native-skill.md
    task-cardinality: classpath:prompts/task-cardinality.md
    intent-arbitration: classpath:prompts/intent-arbitration.md
    condition-evaluation: classpath:prompts/condition-evaluation.md
    service-lead-out: classpath:prompts/service-lead-out.md
```

| 配置键 | 用途 |
| --- | --- |
| orchestration | 当前智能体任务拆解、计划确认、阶段执行约束 |
| native-skill | 本地 Skill 工具循环与交互规则 |
| task-cardinality | 单任务/多任务识别 |
| intent-arbitration | 候选意图仲裁 |
| condition-evaluation | 前序实际结果的只读条件判断 |
| service-lead-out | 主业务结束后的只读服务建议 |

这是完整替换，不是追加提示词。文件使用 UTF-8；相对路径以进程工作目录为基准，Windows 也可使用
`file:///D:/config/prompts/native-skill.md`。只列出要覆盖的键即可。
提示词在对应组件装配时读取，修改后重启应用；不提供热更新，已创建会话不动态替换规则。
已配置的资源缺失、内容为空或 URI 协议不支持时，对应组件装配失败，不静默退回默认；未知配置键直接拒绝。

Skill 操作契约与入口 SKILL.md 仍由框架动态追加，不能通过修改提示词增加部署工具权限。
工具白名单、确认状态、结果校验等继续由 Java 执行层强制执行。
调整时需保留对应模型输出格式要求，例如任务数分类枚举、仲裁 JSON、条件判断 JSON。
业务 Skill 的具体操作说明仍放在各自 SKILL.md；本配置不取代业务资产，也不外置所有报错和按钮文案。

## 2. result-script 的 model_data 可省略

最简结果可以是：

```json
{
  "success": true,
  "data": {
    "option_id": "ROOM0002",
    "option_name": "会议室A-0002",
    "duration": "100.00"
  }
}
```

- 完整 `data` 仍按 result / output-schema 校验并保存在后台。
- 提供 `model_data` 时使用它；省略时按公开 operation 的 summary / summary-schema 从 `data` 递归提取字段。
- 必须把允许模型读取的字段声明在摘要契约中；未声明时默认摘要为空，不把全部后台数据暴露给模型。
- 摘要必填字段缺失、类型错误或超过 8192 字符仍失败；完整结果 65536 字符限制不变。
- 显式空对象不是“省略”；显式 null 或其他非对象仍报错，不使用回退掩盖脚本错误。
- 组合操作按最后一步 `data` 和公开入口的摘要契约投影，不暴露内部步骤。
- 摘要字段重命名或需额外脱敏时，继续显式构造 `model_data`。

例如完整结果还有内部工作区信息，而摘要只声明方案名称，那么模型仅看到方案名称。
`model_data` 是脚本返回字段，不是传给脚本的新增入参；脚本输入结构未改变。
本调整也不取消 SCRIPT 类型操作对 result-script 执行实现的要求。

## 3. 确认参数更直观

原来的 `参数：{"option_id":...}` 由后端 `SkillActionRail.confirm()` 构造，不是前端或模型自动生成。
现在通过 `SkillConfirmation` 按字段展示，标签依次使用输入契约的 title、description、字段名。
在 `contract-file.input.properties` 或 inline `input-schema.properties` 中配置：

```yaml
option_id: {type: string, title: 方案编号}
option_name: {type: string, title: 方案名称}
duration: {type: string, title: 预订时长（分钟）}
```

字段 `title` 是仅供运行时确认展示的元数据，模型契约投影会递归移除它，包括嵌套对象和数组元素。
新增展示标签请使用 `title`；已有 `description` 仍作为业务语义进入模型契约，并作为缺少 title 时的展示回退。
字段名、类型、必填项、枚举和数值边界仍提供给模型。operation 的 title 仍表示业务操作名称，不受此过滤影响。

operation 的 title 配置为“预订场地方案”时，展示效果为：

```text
确认执行：预订场地方案
- 方案编号：ROOM0002
- 方案名称：会议室A-0002
- 预订时长（分钟）：100.00
请回复“确认”或“拒绝”。
```

框架不猜测字段含义或单位；时长单位应由契约标签明确表达，参数值保持原样。
字段中的换行等控制字符以转义形式显示，避免伪造确认行；对象和数组值继续以 JSON 展示。
只是展示层变化，不改变确认选项、确认入参、参数绑定、结果版本校验或“参数变化后重新确认”的要求。

事件链路：

1. `SkillActionRail.confirm/question` 生成 AskUserRequest，设置 message、questions、确认/拒绝选项。
2. `SkillInteractionRail.onToolException` 转换为 `interrupt_start`，携带 content、questions、interrupt_id。
3. `SkillEvents` 发射事件，`MoaCustomRestAdapter` 封装/透传现有字段，前端负责渲染。

前端无需新增协议字段；现有渲染器若折叠换行，需要按多行纯文本展示 content/question。
若期望卡片、表格等组件，需另行约定结构化展示字段，不应从自然语言内容反向解析业务参数。

确认文案与执行回执是不同来源：执行完成后的友好回执可由 result-script 返回 `message`，
`SkillActionRail.saveSuccessfulResult()` 将其发为 `final_answer_chunk`；它不会自动由 model_data 生成。
message 需由资产维护者脱敏，框架不会按摘要契约过滤其自由文本。
