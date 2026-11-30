---
title: Python API 总览
description: 按开发任务和模块边界定位 agent-core、agent-runtime 与 runtime 扩展接口。
audience: both
status: verified
---

# Python API 总览

API 文档只回答“可以 import 什么、签名和模块边界是什么”。操作步骤、配置消费链和排错留在 how-to；用户二开的版本适用范围与实现义务留在 SPI 页面。

## 按任务定位 API

| 要完成的任务 | 先查 | 继续查 |
|---|---|---|
| 构造 ReAct、Workflow 或 DeepAgent | [agent-core API](agent-core-python.md) | [Agent 开发路径](../how-to/agent-development-path.md) |
| 定义 Tool、Rail 或运行资源 | [agent-core API](agent-core-python.md) | [Tool](../how-to/tools.md) / [Rail](../how-to/rails.md) |
| 托管 `openjiuwen` agent-core Agent 或异构框架 Agent，处理领域请求和流式结果 | [agent-runtime API](agent-runtime-python.md) | [配置驱动装配](../how-to/config-driven-agent.md) |
| 发布 A2A 或自定义 REST 服务 | [agent-runtime API](agent-runtime-python.md) | [A2A](../how-to/a2a.md) / [REST](../how-to/custom-rest.md) |
| 同进程托管多个 Agent、按任务创建实例 | [agent-runtime API](agent-runtime-python.md) | [生命周期](../how-to/lifecycle.md) / [AgentHandler SPI](../spi/agent-handler.md) |
| 接入出站认证、TLS、工具审计或响应元数据 | [基础设施 SPI](../spi/infrastructure.md) | [A2A](../how-to/a2a.md) / [Rails](../how-to/rails.md) |
| 接入异构框架 | [AgentHandler SPI](../spi/agent-handler.md) | [runtime 扩展 API](runtime-ext.md) |
| 替换技能中心、远端、状态或总线适配器 | [runtime 扩展 API](runtime-ext.md) | [SPI 总览](../spi/overview.md) |

## agent-core：Agent 语义层

入口：[agent-core Python 接口](agent-core-python.md)

| 能力域 | 主要对象 | 责任边界 |
|---|---|---|
| Agent | `ReActAgent`、`WorkflowAgent`、`DeepAgent`、`AgentCard` | 推理、编排和任务循环语义 |
| Tool | `ToolCard`、`LocalFunction` | 声明模型可见能力与执行体 |
| Rail | `AgentRail` | 在 Agent 生命周期钩子上增加校验、重规划或人工协作 |
| Runner | `Runner.resource_mgr` | 登记 Agent、Workflow 和 Tool，按标识解析运行资源 |
| 模型与系统操作 | `Model`、`SysOperation`、MCP/REST Tool | 统一模型与工具调用，按后端能力选择模态和执行环境 |
| 上下文、检索与记忆 | `ContextEngine`、`KnowledgeBase`、`LongTermMemory` | 分别管理模型窗口、资料索引和长期记忆 |
| 声明式构造与协作 | `DeepAgentSpec`、`HarnessProtocol`、`TeamAgentSpec` | 配置构造、执行后端和团队协作，三者职责不同 |
| 评估与辅助开发 | `Trainer`、`Metric`、开发工具、Symphony | 独立评估、优化和能力组合；不属于默认请求路径 |

业务 `agent/` 语义层只依赖 agent-core、业务纯 Python 类型和标准库，不反向依赖 runtime 或 Web 框架。

## agent-runtime：托管与协议层

入口：[agent-runtime Python 接口](agent-runtime-python.md)

| 能力域 | 主要对象 | 责任边界 |
|---|---|---|
| 统一执行 | `AgentHandler` | 屏蔽 agent-core、AgentScope 或其他框架差异 |
| 领域契约 | `ServeRequest`、`MessagePart`、`QueryChunk`、`QueryResponse` | 在执行、编排和协议适配之间传递框架无关对象 |
| 入站组合根 | `create_a2a_app`、`create_rest_app` | 装配协议、Task、生命周期和状态协作 |
| 配置 | `ConfigLoader`、`RuntimeConfig` | 绑定 runtime 声明过的配置树 |
| 状态与协作 | Session、State、Cache、Remote、Callback、Bus 端口 | 让基础设施实现可替换，不把具体客户端带入领域层 |

`agent_runtime.ports` 同时包含用户扩展边界和 runtime 内部协作端口。需要外部实现时，先从 [SPI 二开总览](../spi/overview.md)确认职责、装配入口和版本适用范围。

## runtime 扩展：适配器层

入口：[runtime 扩展与适配器接口](runtime-ext.md)

| 适配器族 | 负责什么 | 推荐入口 |
|---|---|---|
| agent-core | 将已登记的 agent-core Agent 资源（ReAct Agent 或 DeepAgent）或 Workflow 资源托管为 `AgentHandler` | `AgentCoreHandler` |
| 异构框架 | 将 AgentScope、自研框架原生输入输出收敛为 runtime 领域契约 | [AgentHandler SPI](../spi/agent-handler.md) |
| Versatile / Remote | 代理远端 Agent、卡片和批次调用 | [Versatile 指南](../how-to/versatile-agent.md) |
| SkillHub | 下载、校验并把技能材料移交给目标框架实例 | [SkillHub 扩展点](../spi/skill-hub.md) |
| State / Cache / Bus | 外置状态、缓存和事件投递 | [基础设施扩展点](../spi/infrastructure.md) |

框架私有对象必须在 adapter 内部消化，不能进入 `application`、`domain` 或公开 wire。

## API 锚点

- `openjiuwen.core.single_agent` / `openjiuwen.core.workflow` / `openjiuwen.core.runner`
- `agent_runtime.ports.handler.AgentHandler`
- `agent_runtime.domain.context.ServeRequest`
- `agent_runtime.domain.message_part.MessagePart`
- `agent_runtime.domain.result.QueryChunk` / `QueryResponse`
- `agent_runtime.bootstrap.a2a_app.create_a2a_app`
- `agent_runtime.bootstrap.rest_app.create_rest_app`
- `agent_runtime.bootstrap.config.loader.ConfigLoader`
- `agent_runtime.adapters.outbound.agentcore.handler.AgentCoreHandler`

## See also

- [Quick Start 总览](../quick-start/overview.md)
- [How-to 总览](../how-to/overview.md)
- [SPI 二开总览](../spi/overview.md)
- [版本兼容与运行基线](../compatibility.md)
