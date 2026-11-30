---
title: 已有 Agent 的服务化发布与对外集成
description: 将已经完成语义验证的 agent-core-java Agent 接入现有 Java 服务，通过 REST/A2A、生命周期、状态和部署配置对外提供能力
audience: both
status: verified
examples:
  - examples/react
---

# 已有 Agent 的服务化发布与对外集成

本页面向已经完成并验证 `agent-core-java` 语义实现的应用。它不是从零创建 Agent 的必经步骤；如果还没有 Agent，先看
[开发并运行第一个 Java Agent](build-first-agent.md)。这里重点说明如何把已有的 `ReActAgent`、`WorkflowAgent` 或
`DeepAgent` 接入现有服务，选择对外协议，配置生命周期与状态，并完成部署验收。

## 前置条件与接入边界

开始本页前应已经具备：

- 已完成构造、Tool/Workflow/任务循环验证的 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent`；
- 一个可维护的 Java 工程和已有的 Agent 构造入口；
- 已确定服务身份、调用方协议以及是否需要持久化会话或多副本部署。

现有 Agent 仍由 runtime 的 `JiuwenCoreAgentHandler` 托管；不要为 `agent-core-java` Agent 重新实现 `AgentHandler`，也不要复制一套执行循环。
`DeepAgent` 必须继续由 `HarnessFactory` 完成工厂装配。若需要远端 A2A 工具或 SkillHub，再选择 solution 的 ext handler。

如果只是第一次创建并访问 Agent，本页不是必需路径，直接使用 [开发并运行第一个 Java Agent](build-first-agent.md)。

## 接入现有服务

```yaml
spring:
  application:
    name: notes-agent

openjiuwen:
  service:
    agent-id: notes-agent
    a2a:
      streaming: true
```

将已有 Agent 接入现有 Spring Boot 服务时，保留服务的组合根和配置边界：模型密钥、外部地址和本机路径使用环境变量注入；
`spring.application.name` 是服务身份的一部分，远端 A2A 引用时必须保持一致；不要为了接入 Agent 新建第二套 Controller 或执行编排器。

根据调用方选择入口：

- 标准 Agent 调用：使用 runtime 自带 REST/A2A 入口；
- 已有业务 JSON、鉴权头或 SSE 协议：使用 `agent-service-app-custom-rest`，见 [自定义 REST](../how-to/custom-rest.md)；
- 远端 A2A 工具注入或 SkillHub：使用 `agent-service-adapters-agentcore-ext`，见 [runtime 扩展 API](../api/runtime-ext.md)。
- 统一北向治理和动态路由：在服务外部署 [Agent Gateway](../how-to/agent-gateway.md) 与
  [注册发现中心](../how-to/registry-discovery.md)；需要可靠控制面时再接入
  [Runtime Bus Consumer](../how-to/runtime-bus-consumer.md)。

## 入口与验证

- 健康探针：`GET /health`
- 查询入口：`POST /v1/query`
- 重置会话：`POST /v1/reset_conversation`
- Agent Card：`GET /.well-known/agent-card.json`
- A2A JSON-RPC：`POST /a2a/`

完整路径常量见 [AgentServicePaths 和 A2AServicePaths](../api/agent-runtime-java.md)。先验证健康探针和非流式请求，再验证 SSE、
A2A、中断恢复和多副本状态。`QueryResponse.result` 与 `QueryChunk.data` 是 `Object`，客户端不能擅自承诺固定 Map 结构。

## 状态、生命周期与部署验收

对外发布前按已有服务的实际形态完成以下检查：

1. 按 [生命周期与部署](../how-to/lifecycle.md) 验证启动、就绪、停止、取消和资源释放；
2. 按 [中间件配置](../how-to/middleware.md) 和 [Memory 与会话状态](../how-to/memory.md) 选择 checkpointer、Redis 和长期记忆，确认会话隔离、TTL、重启恢复和多副本行为；
3. 按 [A2A 指南](../how-to/a2a.md) 或 [自定义 REST](../how-to/custom-rest.md) 验证 Card、错误、流式、中断和续接，不只检查 HTTP 状态码；
4. 按 [安全与外部调用](../how-to/security.md) 验证鉴权、TLS、目标白名单和敏感信息脱敏；
5. 执行 Maven 构建和目标部署环境的真实 wire 验收。

如果现有执行引擎不是 `agent-core-java`，不要继续沿用本页的 core Handler，改走 [接入异构 Java Agent 框架](integrate-framework.md) 和 [AgentHandler SPI](../spi/agent-handler.md)。

## See also

- [配置驱动 Agent](../how-to/config-driven-agent.md)
- [A2A 指南](../how-to/a2a.md)
- [生命周期与部署](../how-to/lifecycle.md)
- [版本兼容与依赖坐标](../compatibility.md)
