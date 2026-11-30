---
title: 为 Java Agent 增加可观测性
description: 选择 core tracerotel、Agent Teams 观测或 runtime 扩展，并控制 span、轨迹和敏感数据边界
audience: both
status: experimental
---

# 为 Java Agent 增加可观测性

Java 侧有四类可观测性边界：core 日志与 Trace 注册入口、`tracerotel` 的 OpenTelemetry 实现、Agent Teams 观测，以及 solution 中面向服务的轨迹/审计扩展。先按运行范围选择入口，不要把日志工厂、Trace handler、Rail listener 和 runtime 轨迹桥混成同一个扩展。

## 适用场景 / 不适用场景

| 目标 | 入口 |
| --- | --- |
| 替换 core 日志实现或配置来源 | `LoggerProtocol` / `LogManager` |
| 自定义 Agent/Workflow Trace 处理 | `TraceExtAgentHandler` / `TraceExtWorkflowHandler` |
| Agent/Workflow 执行 span | `com.openjiuwen.extensions.tracerotel` |
| react-rails 状态事件 | `RailEventListener` / `RailTelemetry` |
| Agent Teams 成员、协调和团队 trace | `com.openjiuwen.agentteams.observability` |
| runtime 请求、A2A 出站、轨迹和审计 | `agent-solution` 的 runtime 扩展 artifact |

## 最小装配契约

core 侧若只使用现成 OTel 实现，先由 `OtelTracerConfig` 描述导出和脱敏策略，再由 `OtelTracerSetup` 初始化对应 handler。需要自定义后端时，在应用启动阶段完成日志或 Trace 注册；服务化场景优先使用 runtime/solution 自动装配，避免业务代码重复创建 provider。

```java
LogManager.setDefaultLoggerFactory((logType, config) -> new MyLogger(logType, config));
TracerHandlerRegistry.registerHandler("my-agent-trace", new MyAgentTraceHandler());
```

这些注册是进程级状态，必须早于第一次 Agent/Workflow 执行。

## 能力点逐个展开

### Agent 和 Workflow span

`OtelAgentHandler`、`OtelWorkflowHandler` 和 `OtelRail` 把 core 事件映射到 OpenTelemetry span；使用 `OtelTracerSetup` 和 `SemConv` 保持语义属性一致。

若要接入自有后端，可分别继承 `TraceExtAgentHandler` 和 `TraceExtWorkflowHandler`，再通过 `TracerHandlerRegistry.registerHandler(name, handler)` 注册。名称需唯一且不能使用框架保留名。自定义结构化日志事件通过 `EventClassRegistry.register(eventKey, factory)` 注册。

### 日志与 Rail 事件

统一替换 logger 创建逻辑时使用 `LogManager.LoggerFactory`；只替换某类 logger 时使用 `registerLogger(...)`；配置来源通过 `LogManager.LogConfigProvider.setProvider(...)` 设置。三者均为显式注册扩展 API，不是 `ServiceLoader`。

react-rails 的 `RailEventListener` 经 `RailTelemetry.install(...)` 或组合后的 `setCurrent(...)` 安装。监听器异常会被隔离，但慢处理仍会占用触发线程，远端导出应进入有界队列。

### Team 观测

`ObservabilityConfig` 和 `ObservabilitySetup` 负责 Team trace 的初始化、开始、完成和关闭；它有独立的团队模型和脱敏规则。

### runtime 轨迹与审计

solution 的 runtime ext 可以把请求身份、运行树、轨迹和安全决策关联起来。`TrajectoryIdentityBridge.register(...)` 用于安装入口身份 consumer；Bus 等入口调用 `bind(...)`，未启用时为 no-op。该能力依赖对应 artifact 和配置，不应把其内部自动配置类当成稳定业务 API；用户只依赖公开的 ext SPI 和配置项。

## 配置项参考

- **OTLP endpoint/protocol**：使用部署环境提供的 endpoint，默认值以所选 artifact 的配置类为准。
- **service name / session identity**：保持与服务和会话标识一致，避免跨服务串 trace。
- **脱敏和截断**：对 prompt、Tool 参数、凭证、文件内容和用户消息设置边界。
- **导出器生命周期**：应用停止时关闭 provider 和 exporter；不要让业务请求线程拥有全局关闭权。

## 坑位与排错

> ⚠️ 同一 JVM 中不要让多个独立扩展随意调用 `GlobalOpenTelemetry.set()`。优先使用框架提供的 setup/adapter，让 span processor、session ID 和脱敏策略保持一致。

> ⚠️ `LogManager`、`TracerHandlerRegistry`、`RailTelemetry` 和 `TrajectoryIdentityBridge` 都包含进程级注册状态。不要在每次请求中重复覆盖；测试结束和应用停止时按公开 clear/unregister/reset 入口清理。

正确：在一个明确的装配根初始化 provider，并通过公开 handler/rail 接入。

错误：每个 Agent 自建 provider、记录完整凭证或把 demo-only 类名写入业务代码。

## 端到端校验

1. 用测试 exporter 验证 Agent、Tool、Workflow 和错误 span。
2. 验证 session、tenant 和 service identity 属性一致。
3. 模拟取消、异常、A2A 出站和重试，确认父子 span 关系。
4. 检查脱敏、截断和 exporter 关闭。
5. 若使用自定义 logger、Trace handler 或 Rail listener，模拟后端异常和慢消费，确认不会改变 Agent 主流程。

## API 锚点

- `com.openjiuwen.extensions.tracerotel.OtelTracerConfig`
- `com.openjiuwen.extensions.tracerotel.OtelTracerSetup`
- `com.openjiuwen.extensions.tracerotel.OtelAgentHandler`
- `com.openjiuwen.extensions.tracerotel.OtelWorkflowHandler`
- `com.openjiuwen.extensions.tracerotel.OtelRail`
- `com.openjiuwen.extensions.tracerotel.SemConv`
- `com.openjiuwen.core.common.logging.LoggerProtocol`
- `com.openjiuwen.core.common.logging.LogManager`
- `com.openjiuwen.core.common.logging.events.EventClassRegistry`
- `com.openjiuwen.core.session.tracer.TraceExtAgentHandler`
- `com.openjiuwen.core.session.tracer.TraceExtWorkflowHandler`
- `com.openjiuwen.core.session.tracer.TracerHandlerRegistry`
- `com.openjiuwen.agents.reactrails.observability.RailEventListener`
- `com.openjiuwen.agents.reactrails.observability.RailTelemetry`
- `com.openjiuwen.agentteams.observability.ObservabilityConfig`
- `com.openjiuwen.agentteams.observability.ObservabilitySetup`
- `com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge`

## See also

- [Agent Teams](agent-teams.md)
- [生命周期与部署](lifecycle.md)
- [SPI 二开总览](../spi/overview.md)
- [日志、Trace 与轨迹扩展](../spi/observability.md)
