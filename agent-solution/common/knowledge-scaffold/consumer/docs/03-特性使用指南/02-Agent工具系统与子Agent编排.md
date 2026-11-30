# 特性 02：Agent 工具系统与子 Agent 编排

## 特性概述

平台通过统一工具注册表向主 Agent 暴露经过筛选的能力，并由统一执行器处理参数解析、权限、并发、超时、事件和结果回写。复杂任务可以由主 Agent 拆分成多个子任务并行执行，再由主 Agent汇总。

## 核心工具

| 工具 | 作用 |
| --- | --- |
| `ontology_context` | 按知识包版本读取对象、操作、规则、指标、脚本说明及受控资产 |
| `ontology_evidence_search` | 先检索知识证据，再按命中资源读取正文 |
| `business_data_search` | 通过当前知识包的数据源查询业务数据 |
| `execute_script` | 执行知识包声明的脚本或确定性处理逻辑 |
| `request_user_interaction` | 请求输入、单选或审批，并结束当前 Run 等待回答 |
| `report_business_checkpoint` | 上报业务阶段状态事件 |
| `memory` | 显式读取或沉淀长期记忆 |
| `web_search` | 在配置允许时访问联网搜索 Provider |
| `spawn_sub_agent` | 批量派发子 Agent 并汇总结果 |
| Solver ToolCard | 按当前知识包 Operation 动态生成求解工具 |

## 工具可见性控制

工具并非对所有请求固定开放。注册表会结合以下信息动态筛选：

- 调用者是主 Agent 还是子 Agent；
- 当前 Workspace 是否配置了相关能力；
- 是否显式选择了知识包及其版本；
- 证据、记忆、联网搜索、Checkpoint、Solver 等能力是否启用；
- 当前运行是否允许用户交互和子 Agent 编排。

执行阶段仍会再次验证上下文，防止模型使用缓存中的旧工具绕过已关闭的能力。

## 子 Agent 编排

- 主 Agent 可将互相独立的任务批量 fan-out。
- 子 Agent 使用独立上下文执行，并通过 `subagent.started/progress/delta/finished` 事件报告过程。
- 运行时限制子 Agent 总数、并发数、嵌套深度、单任务超时和输出大小。
- 子 Agent 不能自行使用只允许主 Agent 的工具，例如业务 CheckPoint 上报。
- 主 Agent负责 fan-in，结合各子任务结果生成最终答案。

## 使用方式

普通使用者只需在对话中选择 Workspace 和知识包并描述任务。模型根据系统策略决定读取哪些知识、查询哪些数据或是否拆分子任务。扩展新工具时，需要实现统一 `BaseTool` 契约、注册 schema、声明调用者和类别，并接入公共事件与安全校验。

## 前置条件

- 配置可用的模型，且模型支持函数/工具调用。
- 需要知识工具时必须存在可用知识包。
- 数据、记忆、搜索、Checkpoint 或 Solver 工具分别需要对应配置和开关。
- 子 Agent 能力受运行时并发和深度参数限制。

## 边界与注意事项

- 工具注册不等于模型一定调用；Operation、Prompt 和用户意图共同影响工具选择。
- 工具参数必须来自当前请求或权威运行上下文，不能从示例中复制业务值。
- 对脚本、Solver 等权威执行路径，失败后不能由模型自行计算一个替代结果。
- 并行只适用于无前后依赖的子任务；有依赖的步骤应顺序执行。

## 主要代码依据

- `consumer/backend/agent/tools/registry.py`：工具注册与上下文筛选
- `consumer/backend/agent/tools/base.py`：工具契约
- `consumer/backend/agent/tools/executor.py`：批量执行、超时和事件
- `consumer/backend/agent/tools/spawn_sub_agent.py`：子 Agent 工具
- `consumer/backend/agent/sub_agents/`：子 Agent 管理与执行
- `consumer/backend/agent/core/jiuwen_engine.py`：ReAct 循环和动态工具装配

