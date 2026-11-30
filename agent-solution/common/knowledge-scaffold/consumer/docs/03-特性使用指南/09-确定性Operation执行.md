# 特性 09：确定性 Operation 执行

## 特性概述

确定性执行为必须严格按程序、Schema 和数据快照计算的 Operation 提供权威路径。只有知识包显式声明 `execution.type: deterministic` 的 Operation 才能进入该分支；普通问答和未声明 Operation 保持 ReAct 路径。

## 核心能力

- 发布/导入阶段生成 `.deterministic-lock.json`，锁定文件清单、摘要、路由、Parser、Handler 和 Schema。
- Parser 负责从当前用户请求解析业务参数；Handler 负责确定性计算，职责分离。
- 输入和输出均按 JSON Schema 验证。
- `workspace_id`、`ontology_id`、版本等运行时字段由后端注入，不能由模型伪造。
- Provider 依赖通过受控连接绑定，记录数据库、scope 和配置修订。
- 缺失或歧义输入可生成 checkpoint，用户回答后继续同一确定性语义。
- 成功结果形成权威结果信封，包含执行身份、包修订、运行时修订、参数/结果摘要和执行次数。
- `NotApplicable` 可以退回普通 Agent；安全、契约、执行或持久化错误均失败关闭。

## 执行流程

```text
Operation 匹配
  → 检查 deterministic 声明和 lock
  → Parser 解析当前请求
  → 缺失/歧义则请求用户输入
  → Schema 校验
  → 冻结 Provider/包/运行时依赖
  → JiuwenBox 执行 Handler
  → 输出 Schema 与修订复核
  → 持久化 authoritative result
```

## 前置条件

- Operation 明确声明确定性执行配置。
- 包内 Parser、Handler、输入/输出 Schema 和 lock 完整一致。
- 后端启用确定性执行功能。
- JiuwenBox 及所需 Provider/事实快照可用。
- 当前请求包含必需参数，或调用入口支持人工交互补齐。

## 边界与注意事项

- 功能默认不改变普通 Agent 行为，是否启用由配置和包声明共同决定。
- Runtime 不允许从知识包示例、历史请求或长期记忆拼凑当前执行参数。
- checkpoint 与 Operation、包版本、Schema 和 Provider 修订绑定；任一变化都会得到 `stale_checkpoint`。
- 确定性脚本失败后，模型不得自行计算并宣称权威结果。
- 只读、修订固定和结果持久化属于权威性的组成部分，不能任选其一。

## 主要代码依据

- `consumer/backend/agent/direct_execution/service.py`
- `consumer/backend/agent/direct_execution/contracts.py`
- `consumer/backend/agent/direct_execution/arguments.py`
- `consumer/backend/ontology/operation_execution.py`
- `consumer/backend/persistence/deterministic_terminal.py`
- `consumer/backend/agent/runtime/service.py`
- `consumer/backend/integration/sandbox/`

