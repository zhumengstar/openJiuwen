---
title: Java 示例与最小工程
description: 区分可独立运行的 working baseline、按 Agent 类型组织的完整源码骨架和可叠加 snippets
audience: ai-coding
---

# Java 示例与最小工程

`examples/` 提供两种不同用途的产物：一个可独立构建的 working baseline，以及按 Agent 类型组织的完整源码骨架。
它们都用于回答“完整工程应该如何接线”，不是每项能力的独立产品模板。已有服务只增加一项能力时，
不要复制整套 example，改用 [snippets](../snippets/overview.md) 的单文件增量。

README 只提示先选起点；示例能否整体复制、是否可直接构建、复制后要改哪些职责文件，以本页为准。

## 先复制哪一个

| 目标 | 起点 | 可直接构建 | 用法 |
| --- | --- | --- | --- |
| 第一次获得 working baseline | [minimal-agent-service/](minimal-agent-service/) | 是，执行 `mvn test` / `mvn package` | 整体复制，再按 README 修改明确的文件；它不是新的 Agent 类型 |
| 已有 Maven 工程，只需要一种 Agent 骨架 | `react/`、`workflow/`、`deepagent/`、`versatile/` | 目录自身不带 POM | 把 `src/main` 按职责并入现有工程 |
| 已有 Agent 服务，只增加一项能力 | [snippets/](../snippets/overview.md) | 否 | 按对应 How-to 标注的“新增 / 替换 / 合并”动作处理 Java 文件或 YAML |

## 目录规范

所有完整示例都采用相同职责结构：

```text
src/main/java/<base-package>/agent/    Agent、Workflow、Tool、Rail；不依赖 Spring/runtime
src/main/java/<base-package>/service/  Application、Configuration、Handler 和协议装配
src/main/resources/                    application.yml 与非敏感配置
src/test/java/<base-package>/          语义、装配、契约与 wire 测试（独立工程提供基础测试）
```

`service/` 可以依赖 `agent/`，反向依赖禁止。Application 位于 `service/` 时显式扫描业务根包。示例的 `com.openjiuwen.examples.*` 只用于文档命名空间；生成业务代码时替换为自己的业务根包。

## 独立最小工程

[minimal-agent-service/](minimal-agent-service/) 固化：

- Java 17、Spring Boot 和推荐 runtime artifact 配对；
- `agent/` 与 `service/` 分层；
- ReAct Agent 与无外部副作用 Tool；
- ToolCard 元数据和 `Runner.resourceMgr()` 执行体两步注册；
- `JiuwenCoreAgentHandler` 托管；
- 语义单测和不依赖 LLM 凭据的 Spring 装配测试；
- 可执行 fat jar 配置。

它只证明依赖、公开签名和基础装配；真实 LLM、REST/A2A wire 与部署仍按 [Quick Start](../quick-start/overview.md) 验证。
如果已有自己的服务工程，可以跳过该 baseline，直接从类型骨架或 snippets 开始，但仍应保留同等的 Unit、Assembly 和 Wire 证据。

## 类型骨架索引

| 目录 | Agent/adapter 语义 | 主要修改文件 | 指南 |
| --- | --- | --- | --- |
| [react/](react/) | ReAct 推理循环与本地 Tool | `agent/ReactAgentDefinition.java`、`service/ReactAgentRuntimeConfiguration.java` | [ReAct](../how-to/react-agent.md) |
| [workflow/](workflow/) | LLM 结构化输出、Tool、分支、HITL 和收尾 | `agent/PipelineDefinition.java`、`agent/CheckTool.java`、`service/PipelineRuntimeConfiguration.java` | [Workflow](../how-to/workflow-agent.md) |
| [deepagent/](deepagent/) | 任务循环、完成判定和受限工作区工具 | `agent/DeepAgentDefinition.java`、`agent/WorkspaceFileTools.java`、`service/DeepAgentRuntimeConfiguration.java` | [DeepAgent](../how-to/deepagent.md) |
| [versatile/](versatile/) | 将远端工作流适配为 `AgentHandler` | `service/VersatileAgentRuntimeConfiguration.java`、`application.yml` | [Versatile](../how-to/versatile-agent.md) |

## Artifact 映射

版本只从 [compatibility.md](../compatibility.md) 读取。

| 目录 | 需要的 artifact | 说明 |
| --- | --- | --- |
| minimal-agent-service / react / workflow / deepagent | `agent-service-app` + `agent-service-adapters-agentcore` | adapter 传递引入 core |
| versatile | `agent-service-app` + `agent-service-adapters-versatile` | 替换 agentcore adapter；同一服务托管两类 Handler 时才并存 |
| 叠加远端 A2A 工具或 SkillHub | 追加 `agent-service-adapters-agentcore-ext` | 自定义 SkillHub Provider 再追加 `agent-service-spec-ext` |
| 叠加 Custom REST | 追加 `agent-service-app-custom-rest` | Java 协议 SPI 是 `CustomRestProtocolAdapter` |

## 复制后的检查

1. 修改 package、类型名、POM 的坐标与 main class；
2. 同步 `spring.application.name`、`openjiuwen.service.agent-id`、AgentCard/Workflow ID；
3. 密钥、外部 URL 和本机路径只用环境变量；
4. 运行 `mvn test`、`mvn package`；
5. 按目标协议执行 wire 测试并记录版本和边界。

选择 snippets 时，先阅读对应 How-to 的“最小完整示例”小节。该小节会说明片段是新增文件、替换现有
Bean，还是合并到已有 YAML；不能把 snippet 单独当作可启动工程。

## See also

- [Quick Start](../quick-start/overview.md)
- [工程目录结构](../conventions/project-structure.md)
- [Snippets](../snippets/overview.md)
