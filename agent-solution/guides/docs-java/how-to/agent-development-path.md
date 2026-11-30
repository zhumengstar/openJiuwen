---
title: 选择 Java Agent 开发路径
description: 在 ReActAgent、WorkflowAgent、DeepAgent 和 Workflow 之间做选型，并确定 core、runtime 与 solution 的边界
audience: both
status: verified
---

# 选择 Java Agent 开发路径

`agent-core-java` 提供 Agent 语义和执行能力，`agent-runtime-java` 提供服务托管；`agent-solution` 只在默认能力或适配契约不足时加入。这里的 `ReActAgent`、`WorkflowAgent` 和 `DeepAgent` 是三种不同的 core 构造/执行形态，不是一个可以互换的通用类型。

## 适用场景 / 不适用场景

| 目标 | 选择 | 不要选择 |
| --- | --- | --- |
| 让模型在工具之间自主决策 | `ReActAgent` | 用 Workflow 模拟开放式推理循环 |
| 固定步骤、分支、循环或人工审批 | `WorkflowAgent` + `Workflow` | 把流程控制藏在 Tool 的字符串约定里 |
| 长任务拆解、工作区交付物和可选子 Agent | `DeepAgent` | 直接 `new DeepAgent` 绕过 `HarnessFactory` |
| 对外提供 REST/A2A | `agent-runtime-java` + 对应 Handler | 在 core Agent 中自行实现 Controller |
| 接入非 core 执行引擎 | `AgentHandler` SPI | 为 `agent-core-java` 的 Agent 自己实现 Handler |

## 最小完整示例

先复制 [ReAct 完整用例](../examples/react/)，再按 [工程目录结构](../conventions/project-structure.md) 将语义代码放到 `agent/`、服务装配放到 `service/`。Workflow 和 DeepAgent 只替换 `agent/` 中的构造，服务入口不变。

## 能力点逐个展开

### `ReActAgent`

使用 `com.openjiuwen.core.singleagent.agents.ReActAgentConfig` 构造配置，再创建 `com.openjiuwen.core.singleagent.agents.ReActAgent`。Tool 和 Rail 仍属于 Agent 语义层。

### `WorkflowAgent`

使用 `com.openjiuwen.core.application.workflow.WorkflowAgent` 持有一个或多个 `com.openjiuwen.core.workflow.Workflow`。DAG 中显式放入 `Start`、`End`、分支、循环、LLM、Tool 或 `ReActAgentComp` 等组件；需要远端 Agent 时也在 Workflow 中显式建模，不把远端调用误认为通用自动注入。

### `DeepAgent`

使用 `com.openjiuwen.harness.schema.config.DeepAgentConfig` 描述工作区、任务循环、Tool、Rail、MCP、SubAgent 和权限，再由 `com.openjiuwen.harness.factory.HarnessFactory` 或对应工厂完成装配。工作区路径和 Tool 权限必须明确限制；服务层仍交给 `JiuwenCoreAgentHandler`。

### 运行时资源注册

需要按 `agent-id` 查找 Agent、Tool 或 Workflow 时，在应用启动装配阶段通过 `com.openjiuwen.core.runner.Runner.resourceMgr()` 注册。YAML 只能选择已注册资源和配置 runtime，不会凭一个字符串自动构造 Agent。

## 配置项参考

- **`spring.application.name`**：服务身份和 A2A Card 的名称。
- **`openjiuwen.service.agent-id`**：runtime 选择已注册 Agent 的标识；必须与注册时使用的 ID 一致。
- **模型和凭据配置**：可以由 runtime 的 `LlmConfigResolver` 解析，也可以由应用显式读取后传入 core；凭据使用环境变量或外部 secret provider。
- **DeepAgent 工作区配置**：限制在业务允许的目录和权限范围内；不要把本机绝对路径写入公共示例。

## 坑位与排错

> ⚠️ `WorkflowAgent`、`DeepAgent` 和 `ReActAgent` 的执行边界不同。不要把「基于 `agent-core-java` 开发的 Agent」写成一个未指明类型的并列概念，也不要为了接入 runtime 复制执行循环。

正确：基于 `agent-core-java` 开发的 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent`，统一交给 runtime 的 core Handler 托管。

错误：把 `agent-core-java` SDK、`Workflow` 图和 `DeepAgent` 执行形态混写成同一层概念，或让 YAML 直接“创建”一个 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent`。

## 端到端校验

1. 纯 Java 测试先验证 Agent 构造、Tool 输入输出和 Workflow DAG。
2. 执行 `mvn -DskipTests package`。
3. 启动 runtime 服务并检查 `GET /health`。
4. 用 `POST /v1/query` 验证非流式结果，再按选择验证 SSE、中断恢复或 A2A。

## API 锚点

- `com.openjiuwen.core.singleagent.agents.ReActAgent`
- `com.openjiuwen.core.application.workflow.WorkflowAgent`
- `com.openjiuwen.core.workflow.Workflow`
- `com.openjiuwen.harness.deep_agent.DeepAgent`
- `com.openjiuwen.harness.schema.config.DeepAgentConfig`
- `com.openjiuwen.harness.factory.HarnessFactory`
- `com.openjiuwen.core.runner.Runner`

## See also

- [ReAct Agent](react-agent.md)
- [WorkflowAgent](workflow-agent.md)
- [DeepAgent](deepagent.md)
- [工程目录结构](../conventions/project-structure.md)
- [agent-core-java API](../api/agent-core-java.md)
