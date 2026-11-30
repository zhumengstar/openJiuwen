---
title: 接入异构 Java Agent 框架：专项实施指南
description: 将 SPI 通用七步法落到 AgentScope 或自研执行引擎的 AgentHandler 适配、注册、测试与 Wire 验收
audience: both
status: verified
---

# 接入异构 Java Agent 框架：专项实施指南

本页不是 SPI 通用流程的重复说明，而是将 [SPI 二次开发](extend-openjiuwen.md) 的七步法应用到
“接入 AgentScope 或自研执行引擎”这一具体场景的专项实施指南。只有执行引擎不是
`agent-core-java`，或现有引擎不能由 core Handler 托管时，才实现 `AgentHandler`；core 的
ReAct、Workflow 和 DeepAgent 直接使用 `JiuwenCoreAgentHandler`。

## 适用边界

| 场景 | 处理方式 |
| --- | --- |
| ReAct、Workflow 或 DeepAgent 已由 core 构造 | 直接使用 `JiuwenCoreAgentHandler`，不要重复实现 `AgentHandler` |
| AgentScope 或自研引擎已有可调用接口，但不是 core Agent | 在本页实现一个执行引擎 Adapter，并注册 `AgentHandler` Bean |
| 只需要兼容既有 URL、JSON 或 SSE | 另看 [协议外观 SPI](../spi/protocol.md)，不要把 HTTP 解析写入 Handler |
| 只需要替换 Redis、存储或认证 | 进入 [SPI 总览](../spi/overview.md) 选择基础设施或安全扩展点 |

通用七步法、SPI 选择表和共性契约测试矩阵统一由 [SPI 二次开发](extend-openjiuwen.md) 与
[契约测试](../spi/contract-testing.md) 维护，本页只展开执行引擎适配特有的实施动作。

## 执行引擎适配实施

### 1. 明确 Runtime 与异构引擎的映射

先画出输入、会话、输出和失败的映射表，再开始写代码：

| Runtime 边界 | Adapter 责任 | 异构引擎对象留在哪里 |
| --- | --- | --- |
| `ServeRequest` | 提取消息、会话、租户、用户、metadata 和 stream 标志 | Adapter 内部请求对象 |
| `QueryResponse` | 将同步结果投影为公开 `Object result` 和 conversation ID | Adapter 内部结果对象 |
| `QueryStreamObserver` / `QueryChunk` | 将增量事件、完成和错误转换为 Runtime 流事件 | Adapter 内部事件对象 |
| `AgentExecutionException` / 失败描述 | 将超时、取消、业务拒绝和上游错误映射为稳定错误码 | 不把第三方异常类型泄漏到 API |

第三方请求、会话、结果和 SDK 类型只允许出现在 Adapter 包中；`agent/` 语义层不得依赖
AgentScope SDK、HTTP client 或协议 SDK。

### 2. 实现同步、流式和生命周期

实现 `AgentHandler` 时，按以下专属边界处理公开方法：

| 方法 | 实施要求 |
| --- | --- |
| `query` | 同步等待异构引擎完成，返回可序列化的 `QueryResponse`；不要返回第三方响应对象 |
| `streamQuery` | 将上游增量按顺序转成 `QueryChunk`，保证完成/失败只发送一次，并响应取消 |
| `start` | 建立或预热共享客户端；失败必须阻止服务进入可用状态或被明确记录 |
| `stop` | 关闭由 Adapter 创建的客户端、线程池和连接；重复调用行为要明确 |
| `clearSession` | 清理异构引擎的会话或映射状态；没有会话能力时显式返回/记录不支持边界 |
| `prepareTask` / `completeTask` | 用 opaque token 管理请求专属资源，必须由同一次请求配对释放 |

取消、超时和上游断连不能靠线程中断“碰运气”；要使用异构引擎支持的取消 API，或在 Adapter
中明确降级语义并留下证据。

### 3. 注册与保留 Runtime 编排

通过 Spring 声明一个 `AgentHandler` Bean，让 runtime 继续拥有 REST、A2A、健康、授权、Task
状态和生命周期编排。Adapter 不得复制 Controller、SSE framing 或 Task 状态机。

接口签名、opaque task token 和资源释放要求见 [AgentHandler SPI](../spi/agent-handler.md)。

## 分层红线

- 不在 `AgentHandler` 中重新实现 A2A JSON-RPC、SSE framing 或 Task 状态机；
- 不用固定 `Map` 替代公开 DTO 和失败契约；
- 不把异构引擎对象、HTTP client 或协议 SDK 写入 `agent/` 语义层；
- 不复制 runtime 的服务编排实现来“接线”；
- `prepareTask` 获取的资源只能由同一次请求的 `completeTask` 释放。

## 专项验收

通用 Contract Test 和 Wire + Upgrade 步骤见 [SPI 二次开发](extend-openjiuwen.md)；执行引擎专项至少补充：

1. 同步请求：结果、conversation ID、租户和用户上下文映射正确；
2. 流式请求：增量顺序、完成事件、上游失败和客户端取消均可观察；
3. 生命周期：启动预热、停止释放、重复停止和上游连接失败有明确结果；
4. 会话：清理、重启恢复和并发访问不会串用其他 conversation；
5. 真实 Wire：通过 runtime 的 REST/A2A 入口验收，不能只直接调用 Adapter 单测。

## See also

- [SPI 二次开发](extend-openjiuwen.md)
- [AgentHandler SPI](../spi/agent-handler.md)
- [协议外观 SPI](../spi/protocol.md)
- [agent-runtime API](../api/agent-runtime-java.md)
