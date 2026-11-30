---
title: 开发并运行第一个 Java Agent
description: 使用 agent-core-java 构造 Agent，接入 agent-runtime-java，并完成最小服务化访问闭环
audience: both
status: verified
examples:
  - examples/react
---

# 开发并运行第一个 Java Agent

本页用 `ReActAgent` 说明从零到可访问服务的最短路径；`WorkflowAgent` 和 `DeepAgent` 只替换 `agent/` 中的语义构造，runtime Handler 接线保持一致。完成本页后，已经完成一个最小服务化闭环，不需要再重复阅读“已有 Agent 的服务化发布与对外集成”。

## 1. 选择 Agent 类型

先把需求归类：开放式工具调用选择 ReAct；固定步骤、分支和审批选择 Workflow；长任务与工作区交付物选择 DeepAgent；已有远端工作流或异构引擎走 adapter/SPI。完整决策表见 [Agent 开发路径](../how-to/agent-development-path.md)。

## 2. 复制 working baseline

按 [compatibility.md](../compatibility.md) 使用其中规定的 Java、Spring Boot 和推荐 Maven 坐标。
先整体复制 [独立最小工程](../examples/minimal-agent-service/)，在不改业务语义前运行 `mvn test` 和
`mvn package`。这一步建立可工作的依赖、目录和装配基线。

使用以下职责结构：

```text
src/main/java/com/acme/demo/agent/       # Agent、Workflow、Tool、Rail
src/main/java/com/acme/demo/service/     # Application、Configuration、Handler
src/main/resources/application.yml      # 服务和模型配置
src/test/java/com/acme/demo/             # 语义、装配和协议测试
```

详细规则见 [工程目录结构](../conventions/project-structure.md)。

## 3. 修改 `agent/` 语义层

在 `agent/` 中创建 `AgentCard`、`ReActAgentConfig` 和 `ReActAgent`；模型凭据从 runtime 配置或环境变量传入，不能硬编码。
工具元数据和执行体按 [Tool 指南](../how-to/tools.md) 分开处理。可直接参考
[ReAct 示例](../examples/react/)。

## 4. 修改 `service/` 并接入 runtime

在 `service/` 中创建 Spring Boot Application 和 Configuration，将已构造的 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent`
交给 `com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler`。不要为 core Agent 自己实现 `AgentHandler`。

```java
@Bean
AgentHandler agentHandler(ReActAgent agent) {
    return new JiuwenCoreAgentHandler(agent);
}
```

`application.yml` 至少设置 `spring.application.name`、`openjiuwen.service.agent-id`、服务端口和模型配置。若使用 Runner 按 ID
解析资源，先在应用启动装配阶段完成注册。

## 5. Unit → Assembly → Wire

1. 用纯 Java 单测验证 Tool、Workflow 或 Agent 构造。
2. 用 Spring 装配测试确认唯一 `AgentHandler`、配置绑定和启动顺序。
3. 执行 `mvn test` 和 `mvn package`，确认公开类、依赖闭包和 fat jar。
4. 配置真实 LLM 后启动应用，访问 `/health`，再调用 `/v1/query`。
5. 按需要验证 A2A Card、SSE、中断恢复和外部依赖；记录请求、响应要点与版本。

## 6. 完成证据

提交前记录 OpenJiuwen artifact 版本、两条 Maven 命令结果、语义/装配测试、真实 wire 结果，以及没有验证的 LLM、Redis、SkillHub 或多副本边界。生产迁移继续看 [生产就绪](../how-to/production-readiness.md)。

## See also

- [ReAct Agent 指南](../how-to/react-agent.md)
- [WorkflowAgent 指南](../how-to/workflow-agent.md)
- [DeepAgent 指南](../how-to/deepagent.md)
- [已有 Agent 的服务化发布与对外集成](publish-agent-service.md)：仅适用于 Agent 已在其他工程中完成并验证，需要接入现有服务或进行对外集成的场景
