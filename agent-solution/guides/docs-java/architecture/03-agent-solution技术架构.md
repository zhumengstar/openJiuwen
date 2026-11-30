---
title: agent-solution 技术架构
description: Core 能力扩展、Runtime 服务扩展、Agent Bus 与 JVM Agent Client 的模块和依赖边界
audience: both
---

# agent-solution：框架扩展与服务集成

> 本文档为 [OpenJiuwen 三仓技术架构总览](00-OpenJiuwen技术架构总览.md) 的子文档，详细分析 `agent-solution` 仓库的架构设计。

---

## 一、工程定位

`agent-solution` 提供 OpenJiuwen 的能力扩展与服务集成模块。仓根 `agent-solution-parent` POM 统一管理发布版本和生产依赖，并聚合非示例 Java 模块；各模块通过父 POM 继承配套版本，以各自 Maven 坐标交付。Core 与 Runtime 分别提供执行核心和服务运行时，Solution 通过公开扩展点组合这些能力。

---

## 二、模块总览

| 模块 | 职责 | 与底座关系 |
|------|------|-----------|
| `agent-core-ext-java` | Agent 能力扩展 | Maven 依赖 + Rail、策略 SPI 与显式装配扩展 agent-core-java |
| `agent-runtime-ext-java` | 协议/框架/入站扩展 | Maven 依赖 + AgentHandler SPI 扩展 agent-runtime-java |
| `agent-bus` | Agent 总线与入口平面 | HTTP/SSE 协议调用 runtime，独立部署 |
| `agent-client` | 端侧访问 SDK | A2A 协议调用 runtime，独立交付 |

具体业务 Agent 和演示工程使用上述框架模块，应用自定义类型不属于框架公共 API。

---

## 三、agent-core-ext-java：Agent 能力扩展

纯 Java SDK，不依赖 Spring 或 runtime-ext，直接依赖 `agent-core-java`。当前聚合模块包括 react-rails、Tool Guardrail、Intent Suite、Studio DSL 等能力；不同模块分别通过 Rail 注册、策略接口、Builder/构造器注入或进程级显式装配接入。

其中 react-rails 给 ReActAgent 补三条认知 Rail，填补 ReActAgent 缺少验证环节的能力空缺：

| Rail | 钩子点 | 职责 |
|------|--------|------|
| 条件验证 Rail | 模型调用后 | 验证最终答案是否满足成功标准；通过则正常结束，失败则降级结束 |
| 重规划 Rail | 模型调用后 | 检测重规划意图，计数限制防止循环发散；超限时降级结束 |
| 根因诊断 Rail | 工具异常 + 模型调用后 | 设备故障时诚实降级终止，不无限重试 |

**扩展机制**：三条 Rail 都通过 `forceFinish` gate 在模型调用后钩子里终止 ReActAgent 循环，复用 `agent-core-java` 的 Rail 注册接口和回调上下文。此外还包含验证器接口与实现、检查清单、验证-重规划桥接、停滞检测、历史压缩、工具调用强制、Rail 事件可观测性等辅助能力。

Intent Suite 提供可替换的意图目录初始化、匹配、结果动作和任务数量识别策略；Studio DSL 提供知识库、Python 执行、子工作流、工具、状态和多 Agent 成员等宿主接口；Tool Guardrail 提供工具调用前后策略、凭据解密与审计扩展。它们不是 Rail 的子类型，具体接口和装配方式分别见 API/SPI 专页。

---

## 四、agent-runtime-ext-java：协议与框架扩展

聚合五个默认子模块和一个 profile 激活子模块，扩展 `agent-runtime-java` 的协议适配、框架兼容和入站能力：

### agent-service-adapters-agentcore-ext

继承基础 AgentCore Handler，在执行前通过 `installBeforeRun` 生命周期安装扩展能力：

- **远程 A2A 工具注入**：读取基础 Runtime 维护的远端 Agent Card 注册表，将远端 Agent 增量、幂等地安装为本地 Agent 的模型工具
- **A2A 委派中断**：模型调用注入的远端工具时产生委派中断，由 Runtime 的 A2A Orchestrator 完成实际远端调用
- **客户端工具**：处理请求级客户端工具，产生中断交由客户端执行
- **SkillHub 中间件**：可选的 Skill 下载与注册，通过 SPI 支持多种 Skill 源

### agent-service-adapters-versatile

将 Runtime 请求转换为 Versatile HTTP/SSE 调用，支持意图路由选择端点、SSE 逐行事件解析、Legacy 结果与三字段结果（含 A2A 委派中断）等多种响应模式。自动装配只绑定配置，宿主必须显式注册 Handler Bean。

### agent-service-adapters-agentscope

进程内 AgentScope Agent 适配器，支持 ReAct 和 Harness 两种调用器，映射 runtime 的 query、stream、failure、pause 语义。无自动配置，需宿主显式注册。

### agent-service-app-custom-rest

让宿主暴露自定义 JSON REST 协议入口，框架固定传输、A2A Bridge、任务续接和错误边界，支持同步 JSON 和 SSE 流式响应。

### agent-service-bus-consumer（profile 激活）

Runtime 侧订阅 event-bus 的 deliver 事件，桥接到业务 AgentHandler，投影 Task 状态，发布响应事件。复用基础 Runtime 的 A2A 控制面，不创建独立 Agent。

### agent-service-spec-ext

扩展公共 SPI，当前主要服务 SkillHub 的 Skill 源提供者接口。

---

## 五、agent-bus：Agent 总线与入口平面

三个可独立部署的 Spring Boot 单元，无 root pom，各自独立构建，通过 HTTP/SSE 端口协作：

```
client ──POST /a2a──▶ agent-gateway ──┐
                       │  (RDC 解析路由)
                       ├──DIRECT─▶ runtime /a2a (HTTP/SSE)
                       └──BUS──▶ event-bus-relay ──▶ runtime
                                     ◀── resp ── (两跳回程)
```

### agent-gateway（A2A 入口治理网关）

接收 A2A 请求 → 治理（鉴权/租户/校验/幂等/审计）→ 按路径模式转发。支持两种模式：DIRECT（默认，经 RDC 解析路由后直连 runtime）和 BUS（经 event-bus 两跳转发到 runtime）。RDC 和 runtime 经六边形端口以 HTTP/SSE 触达，无进程内耦合。

### event-bus（转发总线）

gateway/caller 与 runtime 之间的四段 broker 流（req → deliver → resp_in → resp_out），内置去重、租户、correlation 和 poison 守卫。Gateway 与 Relay 使用 JDBC outbox/inbox 和 Flyway 迁移提供持久化投递能力，底层采用 PostgreSQL + RocketMQ；Runtime Consumer 则依赖 Broker handoff，响应投影与有限重试保存在进程内，不承诺 handoff 前崩溃或进程重启后的恢复。模块包括 SPI 契约层（零生产依赖）、测试替身、SDK（JDBC + RocketMQ + Spring 自动装配）和 Relay（独立治理 relay 进程）。Relay 独立启用 relay role，Gateway 启用 caller role；Runtime Bus Consumer 会把同一公共开关映射到 SDK 的 runtime 与 caller 能力，以同时支持入站消费和 Runtime 间出站调用。

### registry-discovery-center（注册发现中心）

Agent 逻辑 Card 注册/发现、运行时实例路由、健康探活。两个平面：逻辑 Agent Card（注册与发现）和运行时实例路由（opaque routeHandle 解析）。基于 PostgreSQL + RLS 多租户隔离，通过 Flyway 管理数据库迁移，内置健康探活调度器。

---

## 六、agent-client：端侧访问 SDK

`agent-client-sdk-for-jvm` 是 JVM 版 SDK 交付物，采用四层包结构，严格依赖单向：

| 层 | 职责 |
|----|------|
| 公共 API/SPI | `invoke`、`getInvocation`、`continueInput`、调用事件、本地工具、状态存储和传输 SPI |
| Core 编排 | 默认客户端实现、工具注册表与分发器、内存状态存储 |
| Transport 适配器 | A2A HTTP 传输提供者、测试用进程内网关 |

设计原则：

- **单一状态权威**：agent-runtime 是服务端 Task 的唯一 owner，SDK 只保存本地投影
- **公共 API 框架中立**：只依赖 JDK 类型，不暴露 Spring/Reactor/Jackson/A2A SDK
- **transport 与语义解耦**：内置 A2A HTTP/SSE，也可替换 `TransportProvider`
- **三种调用模式**：STREAMING、BLOCKING、ASYNC 共用 `InvocationCall`
- **句柄边界**：`invocationRef` 是业务句柄，Task ref 只用于诊断和内部映射
- **本地工具显式暴露**：注册不等于暴露，必须用 `ToolExposurePolicy` 授权

关键约束：公共 API/SPI 禁止 import agent-runtime/agent-core 生产代码；client 与服务端只通过线协议（A2A JSON）通信。

任务与接口入口见 [JVM Agent Client 指南](../how-to/agent-client.md)、
[API 参考](../api/agent-client.md)与 [SPI 参考](../spi/agent-client.md)。
