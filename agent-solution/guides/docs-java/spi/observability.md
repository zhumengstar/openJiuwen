---
title: Java 日志、Trace 与轨迹扩展
description: 扩展 core 日志和 Trace 处理器，并接入 Rail 事件与 runtime 轨迹身份
audience: both
---

# Java 日志、Trace 与轨迹扩展

本页说明框架公开的可观测性实现契约和注册入口。日志、core Trace、Rail 事件与 runtime 轨迹身份处在不同层，不能用一个“万能监听器”替代。多数入口是启动期显式注册的扩展 API，不是 Java `ServiceLoader` SPI。

## 扩展面

| 层级 | 类型或入口 | 注册方式 | 用途 |
| --- | --- | --- | --- |
| core 日志 | `LoggerProtocol`、`LogManager.LoggerFactory` | `setDefaultLoggerFactory(...)` 或 `registerLogger(...)` | 替换日志实现或某一日志类型实例 |
| 日志配置 | `LogManager.LogConfigProvider` | `setProvider(...)` | 提供各日志类型的配置 Map |
| 结构化日志事件 | `EventClassRegistry.register(...)` | 按事件 key 显式注册 | 增加自定义事件类工厂 |
| core Agent Trace | `TraceExtAgentHandler` | `TracerHandlerRegistry.registerHandler(...)` | 接收 LLM、Tool、Prompt、Chain、Retriever 等 Agent 事件 |
| core Workflow Trace | `TraceExtWorkflowHandler` | `TracerHandlerRegistry.registerHandler(...)` | 接收节点调用、流式和交互事件 |
| react-rails | `RailEventListener` | `RailTelemetry.install(...)` 或 `setCurrent(...)` | 把 Rail 状态变化送往日志、指标或 Trace 后端 |
| runtime 入口身份 | `TrajectoryIdentityBridge.IngressIdentityConsumer` | `TrajectoryIdentityBridge.register(...)` | 把 Bus 等入口身份写入统一轨迹上下文 |

## 日志扩展

`LoggerProtocol` 定义日志级别、异常、配置更新，以及可选的 JDK `Handler`/`Filter` 操作。统一替换创建逻辑时实现 `LogManager.LoggerFactory.create(logType, config)`，在首次取 logger 前调用 `setDefaultLoggerFactory(...)`；只替换一个日志类型时用 `registerLogger(logType, logger)`。

`LogConfigProvider.setProvider(...)` 接收返回“日志类型到配置”的 Supplier。它与 logger 工厂职责不同：前者提供配置，后者创建实例。二者都是进程级静态状态，应用应在单一启动装配点注册。

自定义结构化事件通过 `EventClassRegistry.register(eventTypeKey, factory)` 注册。事件 key 必须稳定，工厂每次创建独立事件对象；字段、级别和模块信息要满足事件校验规则。

## Trace 处理器

继承 `TraceExtAgentHandler` 或 `TraceExtWorkflowHandler`，再调用 `TracerHandlerRegistry.registerHandler(name, handler)`。注册必须在 `agent.invoke` 或 `workflow.invoke` 之前完成；名称不能为空、不能使用内置保留名，也不能重复。停机或测试清理可使用对应的注销/清空入口。

注册表会把新建 Tracer 的事件交给处理器。实现者负责 span 生命周期、异常状态、输出截断和敏感信息处理，不能假设回调始终来自同一线程。

## Rail 与 runtime 轨迹

`RailEventListener` 只观察 react-rails 状态变化。`RailTelemetry` 会隔离监听器异常，但慢监听器仍会占用触发线程，因此需要把重 I/O 放到有界异步通道。`install(...)` 会安装单个监听器；需要组合多个监听器时，用 `noop().with(...)` 构造后再 `setCurrent(...)`。

`TrajectoryIdentityBridge` 是 runtime 扩展中的入口身份桥。`IngressIdentityConsumer.accept(...)` 接收 context、trace、tenant 和 channel 信息；未注册时 `bind(...)` 是 no-op。它只负责关联身份，不负责持久化轨迹，也不改变 `AgentHandler` 或响应 DTO。

## 失败与安全边界

- 日志、Trace 和审计扩展不得记录凭据、完整敏感 prompt 或未经限制的 Tool 参数。
- 全局注册必须在流量进入前完成，不能在每次请求中反复覆盖。
- 观测后端故障不得无意中改变 Agent 决策；需要 fail-closed 的审计要求应在安全策略中单独定义。
- 日志工厂、Trace 处理器和 listener 创建的连接、线程或 exporter 要由宿主生命周期关闭。

## API 锚点

- `com.openjiuwen.core.common.logging.LoggerProtocol`
- `com.openjiuwen.core.common.logging.LogManager`
- `com.openjiuwen.core.common.logging.events.EventClassRegistry`
- `com.openjiuwen.core.session.tracer.TraceExtAgentHandler`
- `com.openjiuwen.core.session.tracer.TraceExtWorkflowHandler`
- `com.openjiuwen.core.session.tracer.TracerHandlerRegistry`
- `com.openjiuwen.agents.reactrails.observability.RailEventListener`
- `com.openjiuwen.agents.reactrails.observability.RailTelemetry`
- `com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge`

## See also

- [Core 日志与 Trace API](../api/agent-core-java.md#日志与-trace-扩展)
- [Rail 观测 API](../api/core-ext.md#rail-事件观测)
- [Runtime 轨迹身份 API](../api/runtime-ext.md#轨迹与扩展边界)
- [可观测性接入](../how-to/observability.md)
- [生命周期 SPI](lifecycle.md)
- [安全与外部调用 SPI](security.md)
- [通用契约测试](contract-testing.md)
