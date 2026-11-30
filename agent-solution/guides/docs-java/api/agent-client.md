---
title: JVM Agent Client API 参考
description: agent-client-sdk-for-jvm 的客户端构造、调用、事件、快照、用户输入续传和本地工具 API 参考
audience: ai-coding
---

# JVM Agent Client API 参考

`agent-client-sdk-for-jvm` 的公共 API 只暴露 JDK 与 SDK 领域类型。业务代码从 `AgentClients.builder()`
创建 `AgentClient`，不需要直接实例化 HTTP/A2A transport 实现。依赖版本和模块关系以
`agent-solution` 发布时的根 POM 为准。

## AgentClients.Builder

| 方法 | 契约 |
| --- | --- |
| `endpointUrl(String)` | 内置 A2A transport 的基址，自动补 `/a2a` |
| `endpointType(EndpointType)` | 默认 `GATEWAY`；直连用 `RUNTIME` |
| `transport(TransportProvider)` | 自定义 transport；与 endpointUrl 二选一 |
| `retryPolicy(RetryPolicy)` | GetTask、SSE 重订阅和幂等创建恢复 |
| `maxDistinctConversations(int)` | Client 生命周期累计会话上限，默认 5 |
| `credentialProvider(CredentialProvider)` | Gateway 每次请求的 Bearer token |
| `toolRegistry` / `stateStore` | 替换本地工具注册表与执行记录存储 |
| `policyGuard` / `approvalProvider` | 工具执行前治理 |
| `toolExecutor` | 替换本地工具执行线程池 |
| `rawResponseObserver` / `rawResponseExecutor` | 有界、异步、best-effort wire 观测；启用结构化观测时 executor 必填 |
| `rawResponseQueueCapacity` / `rawResponseFlushTimeout` | 观测队列容量与关闭排空期限 |

## AgentClient

```java
InvocationCall invoke(InvocationRequest request);
InvocationCall continueInput(ContinueInputRequest request);
CompletionStage<InvocationSnapshot> getInvocation(String invocationRef);
long rawResponseDroppedCount();
void exposeInConversation(String conversationId, ToolExposurePolicy policy);
LocalToolRegistry tools();
void close();
```

Gateway 请求用 `InvocationRequest.gatewayBuilder(agentId)`，Runtime 直连用 `runtimeBuilder()`。
请求必填 `conversationId` 和 `input`，默认 mode 为 `STREAMING`，默认 idempotencyKey 等于自动生成的 invocationId。

## InvocationCall

- `invocationRef()` / `conversationId()`：本次调用的业务句柄与会话标识。
- `accepted()`：服务端受理后返回 `Handle`。
- `events()`：`Flow.Publisher<InvocationEvent>`，用于 STREAMING 增量消费。
- `callTree()`：调用树快照 publisher；不支持的 Transport 可为空 publisher。
- `completion()`：最终或当前结算的 `InvocationSnapshot`。
- `close()`：停止本地观察，不取消服务端 Task。

`AgentClient.close()` 会关闭 Transport 与工具 executor。当前实现尚未区分资源是 Builder 内建还是外部注入，
因此不要把同一个自定义 Transport 或 executor 共享给生命周期不同的多个 Client。

事件类型是 `Accepted`、`StatusChanged`、`ContentDelta`、`InputRequired`、`ProtocolDiagnostic`、
`ProgressUncertain`、`ToolConfirmationRequired`、`ToolConfirmationTimedOut`、`Completed`、`Failed`。
`InputRequired.toolCall` 存在时由 SDK 驱动本地工具；为空时由业务续传用户输入。

## 工具调用确认

当服务端安全规则要求用户确认一次工具调用时，事件流会收到
`InvocationEvent.ToolConfirmationRequired`。其中的 `ToolConfirmation` 包含工具名、调用摘要、命中的规则、风险等级、可选动作和超时时间。

业务根据用户选择创建 `ToolConfirmationResponse`：

- `resume(invocationRef, toolCallId)`：允许本次工具调用；
- `reject(invocationRef, toolCallId, feedback)`：拒绝本次工具调用，并把说明返回给模型；
- `cancel(invocationRef, toolCallId, feedback)`：取消整个任务。

将回答交给 `AgentClient.respondToConfirmation(...)`。它继续原调用，不会创建新的 invocation；后续进展仍从原调用的事件流返回。回答对象默认带幂等键，也可以用 `withIdempotencyKey(...)` 指定业务幂等键。

确认超时后 SDK 会投递 `ToolConfirmationTimedOut`，并按拒绝处理。重复回答、确认已处理、调用或客户端已经关闭、调用不可恢复时，`respondToConfirmation` 会抛出 `InvocationNotResumableException`；超时后的确认不能再次提交。

## 快照与状态

`InvocationSnapshot` 包含 invocationRef、投影 `TaskState`、terminal、diagnosticTaskRef、待处理工具、输出、
错误与恢复线索。状态为 `SUBMITTED`、`WORKING`、`INPUT_REQUIRED`、`COMPLETED`、`FAILED`、`CANCELED`、
`REJECTED`、`UNKNOWN`。只有服务端 Task 是权威状态。

自定义传输的调用树与最终输出分别由 `CallTreeTransportProvider` 和
`InvocationOutputTransportProvider` 提供，方法和空值语义见[客户端 SPI](../spi/agent-client.md#调用树与最终输出)。

## 本地工具 API

`LocalToolDescriptor.builder(toolId)` 声明描述、JSON Schema、必填参数、超时、副作用和审批要求；
`LocalTool.of(...)` 或 `ofAsync(...)` 绑定执行函数；`LocalToolRegistry.register(...)` 返回可关闭的注册句柄。
暴露策略使用 `ToolExposurePolicy.none/all/allow/allExcept`。

## API 锚点

- `com.openjiuwen.client.api.AgentClient`
- `com.openjiuwen.client.api.AgentClients`
- `com.openjiuwen.client.api.EndpointType`
- `com.openjiuwen.client.api.InvocationMode`
- `com.openjiuwen.client.api.InvocationRequest`
- `com.openjiuwen.client.api.InvocationCall`
- `com.openjiuwen.client.api.Handle`
- `com.openjiuwen.client.api.InvocationEvent`
- `com.openjiuwen.client.api.InvocationSnapshot`
- `com.openjiuwen.client.api.ToolConfirmation`
- `com.openjiuwen.client.api.ToolConfirmationResponse`
- `com.openjiuwen.client.api.InvocationNotResumableException`
- `com.openjiuwen.client.api.TaskState`
- `com.openjiuwen.client.api.ContinueInputRequest`
- `com.openjiuwen.client.api.RetryPolicy`
- `com.openjiuwen.client.api.calltree.CallTreeSnapshot`
- `com.openjiuwen.client.tool.spi.LocalTool`
- `com.openjiuwen.client.tool.spi.LocalToolDescriptor`
- `com.openjiuwen.client.tool.spi.LocalToolRegistry`
- `com.openjiuwen.client.tool.spi.ToolExposurePolicy`
- `com.openjiuwen.client.tool.spi.ToolExecutionContext`
- `com.openjiuwen.client.tool.spi.ToolExecutionRecord`
- `com.openjiuwen.client.tool.spi.ToolInvocation`

## See also

- [使用 JVM Agent Client](../how-to/agent-client.md)
- [JVM Agent Client SPI](../spi/agent-client.md)
- [Agent Bus API](agent-bus.md)
