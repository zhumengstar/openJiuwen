---
title: 任务导向指南（how-to）
description: 按开发旅程组织 Agent 构造、能力叠加、运行协作和生产迁移，给 AI coding 提供可执行步骤
audience: ai-coding
---

# 任务导向指南

How-to 负责“要完成一件事应该怎么做”：说明适用场景、接线步骤、配置边界、排错和验证证据。
先从 [Quick Start](../quick-start/overview.md) 选择路径，再按下面的开发旅程补能力。完整多文件源码从
[examples](../examples/overview.md) 复制；单文件增量从 [snippets](../snippets/overview.md) 复制，
并以具体页面标注的“新增 / 替换 / 合并”动作为准。

README 只保留入口分流；完整能力索引以本页为准。需要增加能力时，先在本页定位任务，再进入具体页面查看最小完整示例、配置边界和端到端校验。

## Build：构造 Agent

| 任务 | 页面 | 配套骨架 / 片段 |
| --- | --- | --- |
| 选 ReAct、Workflow、DeepAgent、Versatile 或异构引擎 | [Agent 开发路径](agent-development-path.md) | [示例总览](../examples/overview.md)（选择完整骨架） |
| 开发 ReAct Agent | [ReAct Agent](react-agent.md) | [ReAct](../examples/react/)（完整骨架） |
| 编排固定步骤、分支与人工审批 | [WorkflowAgent](workflow-agent.md) | [Workflow](../examples/workflow/)（完整骨架） |
| 开发长任务与工作区交付物 | [DeepAgent](deepagent.md) | [DeepAgent](../examples/deepagent/)（完整骨架） |
| 用独立 YAML 构造 DeepAgent | [HarnessConfig](harness-config.md) | 在 DeepAgent 工程中增加受控配置文件 |
| 对接远端工作流 Agent | [Versatile Agent](versatile-agent.md) | [Versatile](../examples/versatile/)（完整骨架） |
| 用 Studio 低码编排并在 Java 服务中运行 | [Studio DSL 低码高码运行](studio-dsl-low-code-high-code-run.md) | 先准备 Studio IR bundle，再接入自有 Java 工程 |
| 配置 Tool、MCP 或 RESTful API Tool | [Tools](tools.md) / [MCP 与 Service API](mcp-and-service-api.md) | 按页面说明选择完整骨架或 snippets |

## Add capabilities：叠加能力

| 任务 | 页面 | 主要增量 |
| --- | --- | --- |
| Rail、工具中断与结构化追问 | [Rails](rails.md) | `custom-rail.java`、`tool-interrupt-rail.java`、`ask-user-interrupt.java`（新增 Java 类） |
| SubAgent | [SubAgent](subagents.md) | `deepagent-subagents.java`（新增或合并配置代码） |
| Session、Checkpointer、Memory 与上下文压缩 | [Memory](memory.md) / [Middleware](middleware.md) | 检查点配置、ContextEngine 与 ProcessorSpec |
| 向量、KV 与对象存储 | [Storage](storage.md) | Provider/Factory 契约 |
| Sandbox 与外部沙箱连接器 | [Sandbox](sandbox.md) | Runtime 客户端装配、Core Connector SPI 与 SysOperation |
| SkillHub | [SkillHub](skillhub.md) | Java 配置类（替换/新增 Bean）+ YAML（合并） |
| runtime 配置驱动托管 | [Config-driven Agent](config-driven-agent.md) | `assembly-application.yml`（合并 YAML） |

## Run：运行与生产准备

| 任务 | 页面 |
| --- | --- |
| 生命周期、就绪、中断、取消和请求资源 | [Lifecycle](lifecycle.md) |
| 生产迁移与多副本检查 | [Production readiness](production-readiness.md) |
| TLS、入站授权和出站认证 | [Security](security.md) |
| 观测、轨迹与审计边界 | [Observability](observability.md) |

## Collaborate：协议与平台协作

| 任务 | 页面 |
| --- | --- |
| A2A 暴露、远端调用与恢复 | [A2A](a2a.md) |
| 兼容既有 REST/JSON/SSE | [Custom REST](custom-rest.md) |
| Agent Gateway 治理和路由 | [Agent Gateway](agent-gateway.md) |
| Event Bus 与 Runtime Bus Consumer | [Event Bus](event-bus.md) / [Runtime Bus Consumer](runtime-bus-consumer.md) |
| 注册发现与部署实例 | [Registry Discovery](registry-discovery.md) |
| JVM 端侧调用 | [Agent Client](agent-client.md) |

## Evidence：完成证据

每页的“端到端校验”只覆盖本页能力；整体验收按 Quick Start 的 `unit → assembly → contract → wire → deploy` 顺序记录。涉及 SPI 时，补充 [SPI 契约测试](../spi/contract-testing.md)。

## 页面状态

使用各能力时，按[兼容性与依赖坐标](../compatibility.md)配置配套依赖，并在目标 LLM、Redis、SkillHub 或远端服务环境中完成联调。标为 `experimental` 的组合应先确认其支持范围。

## See also

- [Quick Start](../quick-start/overview.md)
- [API 总览](../api/overview.md)
- [SPI 总览](../spi/overview.md)
