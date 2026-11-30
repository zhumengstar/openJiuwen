---
title: Java API 总览
description: 按开发任务定位 agent-core-java、agent-runtime-java 和 agent-solution 的公开 API
audience: both
---

# Java API 总览

API 文档只回答“可以直接使用什么公开类型、签名边界是什么”。任务步骤、配置消费链和排错留在 How-to；用户可实现的扩展义务留在 SPI。

| 要完成的任务 | 先查 | 继续查 |
| --- | --- | --- |
| 构造 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent` | [agent-core API](agent-core-java.md) | [Agent 开发路径](../how-to/agent-development-path.md) |
| 用 Harness YAML 构造或发现 DeepAgent | [agent-core API](agent-core-java.md) | [HarnessConfig](../how-to/harness-config.md) |
| 运行代码仓优化流水线 | [agent-core API](agent-core-java.md) | 高级 AutoHarness API；不属于默认 Agent 服务路径 |
| 编排 Workflow、分支、循环、Tool 和人工审批 | [agent-core API](agent-core-java.md) | [Workflow 指南](../how-to/workflow-agent.md) |
| 构建可替换的意图目录、匹配和结果动作 | [Intent Suite API](intent-suite.md) | [Intent Suite SPI](../spi/intent-suite.md) |
| 装配 Studio DSL/IR、知识库、执行器、状态和多 Agent 宿主能力 | [Studio DSL API](studio-dsl.md) | [Studio DSL SPI](../spi/studio-dsl.md) |
| 定义本地 Tool、MCP Tool 或 RESTful API Tool | [agent-core API](agent-core-java.md) | [Tool 指南](../how-to/tools.md) |
| 配置 Rail、Session、Checkpointer、Memory 或 Sandbox | [agent-core API](agent-core-java.md) | [Rails](../how-to/rails.md) / [中间件](../how-to/middleware.md) / [Memory](../how-to/memory.md) |
| 替换 KV、对象、向量、Session、Checkpointer、Workspace、Todo 或 Memory 后端 | [agent-core API](agent-core-java.md) | [基础设施与状态 SPI](../spi/infrastructure.md) |
| 定制模型错误分类、上下文处理或外部沙箱连接器 | [agent-core API](agent-core-java.md) | [基础设施 SPI](../spi/infrastructure.md) / [上下文管理](../how-to/memory.md) / [Sandbox](../how-to/sandbox.md) |
| 接入日志、Trace、Rail 事件与轨迹身份 | [Core 日志与 Trace](agent-core-java.md#日志与-trace-扩展) / [Rail 观测](core-ext.md#rail-事件观测) / [轨迹身份](runtime-ext.md#轨迹与扩展边界) | [可观测性 SPI](../spi/observability.md) / [接入指南](../how-to/observability.md) |
| 托管 core Agent 或异构 Agent | [agent-runtime API](agent-runtime-java.md) | [AgentHandler SPI](../spi/agent-handler.md) |
| 控制并发准入或查询活动任务 | [agent-runtime API](agent-runtime-java.md) | [生产就绪](../how-to/production-readiness.md) |
| 发布 A2A/REST 服务、处理生命周期和安全 | [agent-runtime API](agent-runtime-java.md) | [生命周期 SPI](../spi/lifecycle.md) / [安全 SPI](../spi/security.md) |
| 使用 SkillHub、远端 A2A 工具或 Custom REST | [runtime-ext API](runtime-ext.md) | [A2A](../how-to/a2a.md) / [SkillHub](../how-to/skillhub.md) / [Custom REST](../how-to/custom-rest.md) |
| 部署 Gateway、Event Bus、Runtime Bus Consumer 或 RDC | [Agent Bus API](agent-bus.md) | [Gateway](../how-to/agent-gateway.md) / [Event Bus](../how-to/event-bus.md) / [RDC](../how-to/registry-discovery.md) |
| 从 JVM 应用调用 Gateway/Runtime 或使用本地工具 | [JVM Agent Client API](agent-client.md) | [JVM Client 指南](../how-to/agent-client.md) / [Client SPI](../spi/agent-client.md) |
| 兼容既有 REST/JSON/SSE 协议 | [runtime-ext API](runtime-ext.md) | [协议外观 SPI](../spi/protocol.md) |

## API 层级

| 层级 | 主要公开入口 | 责任 |
| --- | --- | --- |
| core 语义层 | `com.openjiuwen.core.*`、`com.openjiuwen.harness.*`、`com.openjiuwen.deepagents.*` | Agent、Workflow、Tool、Rail、Session、Memory、Sandbox 和任务循环 |
| runtime spec | `com.openjiuwen.service.spec.*` | Handler、请求/响应 DTO、runtime 编排边界、生命周期、路径、并发和安全契约 |
| runtime 实现 | `com.openjiuwen.service.app.*`、`com.openjiuwen.service.adapters.*` | Spring 托管、配置、Handler 实现和默认基础设施适配 |
| solution 扩展 | `com.openjiuwen.service.*` 的扩展模块、Intent Suite、Studio DSL 和 core-ext | 远端工具、SkillHub、Custom REST、Versatile、意图路由、Studio DSL、rails 和高级集成 |
| Agent Bus | `com.openjiuwen.bus.*`、Gateway 与 RDC 的公开端口 | A2A 入口治理、可靠控制面、发现和路由 |
| JVM Client | `com.openjiuwen.client.*` | 调用句柄、事件投影、本地工具和可替换传输 |

API 页面只列用户会直接 import 或实现的公开类；Controller、内部 Orchestrator、HTTP client、测试 Demo 和实现细节不作为 API 锚点。

## See also

- [Java README](../README.md)
- [SPI 二开总览](../spi/overview.md)
- [版本兼容与依赖坐标](../compatibility.md)
