# 特性 11：业务阶段 CheckPoint

## 特性概述

业务阶段 CheckPoint 用于把长业务流程划分为稳定阶段，并在阶段开始、完成、跳过、失败或等待用户时上报结构化 `business.checkpoint` 事件。它解决的是流程可观察性，不等同于 Runtime 的持久化恢复点。

## 生命周期

| phase 后缀 | 含义 |
| --- | --- |
| `.started` | 阶段开始，目标和输入已经明确 |
| `.completed` | 阶段完成，已有工具结果或业务证据 |
| `.skipped` | 按明确业务分支跳过 |
| `.failed` | 因数据缺失、工具错误或规则阻断失败 |
| `.waiting_user` | 当前阶段需要人工确认后才能继续 |

## 配置方式

知识包需要包含：

```text
assets/business-checkpoint-template.md
operations/<main-operation>.md
```

模板定义通用字段、生命周期、摘要和交互规则；Operation 定义具体 `stage`、标题、顺序和各阶段上报时机。执行前应由 Agent 通过 `ontology_context(resource="asset", key="business-checkpoint-template.md")` 加载规则。

## 启用与触发

1. 知识包启用且激活版本中模板存在、非空、可读取。
2. Workspace owner 或管理员在知识包工作台开启 CheckPoint。
3. 当前 Run 显式选择该知识包。
4. 主 Agent 按 Operation 规则调用 `report_business_checkpoint`。
5. 后端验证能力仍开启和参数合法，然后发布事件。

开关只让工具可见，不会自动生成阶段事件；真正触发来自 Agent 的工具调用。

## 前置条件

- 知识包已启用，并存在可用的激活版本。
- 激活版本包含非空、可读取的 `assets/business-checkpoint-template.md`。
- 主流程 Operation 已定义稳定阶段、生命周期、顺序和上报规则。
- Workspace owner 或平台管理员已开启该知识包的 CheckPoint 能力。
- 当前会话显式选择该知识包，且由主 Agent 执行业务流程。
- 需要暂停等待时，当前调用入口支持 `request_user_interaction` 和后续 Run 恢复。

## 等待用户

`.waiting_user` 只上报状态，不会暂停。正确链路是：

```text
report_business_checkpoint(<stage>.waiting_user)
  → request_user_interaction(...)
  → 当前 Run 结束为 awaiting_input
  → 用户回答创建新 Run
  → report_business_checkpoint(<stage>.completed)
  → 下一阶段
```

## 参数要求

- 必填：`stage`、`stage_title`、`phase`、`phase_title`、`summary`。
- 可选：`render_intent`、`entity_refs`、`data`。
- `stage` 使用小写 snake_case。
- `phase` 必须是 `<stage>.<supported lifecycle>`。
- `data` 最大 32 KB，不能替代正常业务事实输出。

## 边界与注意事项

- 工具只允许主 Agent 调用。
- 未显式选择知识包时，即使系统能推断唯一知识包，也不开放上报。
- 导入知识包后开关会重置为关闭。
- 当前前端在缺少模板时禁用“开启 CheckPoint”按钮；通用模板也可直接从静态资源 `/business-checkpoint-template.md` 下载后加入包中。

## 主要代码依据

- `consumer/backend/agent/tools/report_business_checkpoint.py`
- `consumer/backend/ontology/capabilities.py`
- `consumer/backend/agent/tools/registry.py`
- `consumer/backend/agent/tools/ontology_context.py`
- `consumer/backend/api/routes/ontologies.py`
- `consumer/frontend/public/business-checkpoint-template.md`
- `consumer/frontend/src/features/knowledge/KnowledgeWorkbench.jsx`
