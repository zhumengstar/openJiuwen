---
title: 使用 JVM Agent Client：调用 Gateway 或 Runtime
description: 用 agent-client-sdk-for-jvm 发起 STREAMING、BLOCKING 或 ASYNC 调用，查询投影、续传用户输入并安全暴露本地工具
audience: ai-coding
status: experimental
---

# 使用 JVM Agent Client：调用 Gateway 或 Runtime

JVM Agent Client 提供框架中立的 Java API，把 A2A HTTP/SSE、调用事件、本地工具和恢复策略封装在
`AgentClient` 后面。业务持有 `invocationRef`；服务端 Task 仍是权威状态源。依赖版本和模块关系以
`agent-solution` 发布时的根 POM 为准。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | JVM 应用需要通过 Gateway 或直连 Runtime 调用 Agent |
| ✅ 适用 | 客户端需要流式事件、异步查询、人工补充输入或本地工具 |
| ❌ 不适用 | 把 SDK 快照当服务端数据库；`InvocationSnapshot` 只是当前观察投影 |
| ❌ 不适用 | 依靠 SDK 本地幂等替代下游业务系统的效果幂等 |

## 最小完整示例

依赖 `com.openjiuwen:agent-client-sdk-for-jvm`，并用门面构造器创建客户端：

```java
import com.openjiuwen.client.api.AgentClient;
import com.openjiuwen.client.api.AgentClients;
import com.openjiuwen.client.api.InvocationCall;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.InvocationRequest;
import com.openjiuwen.client.api.InvocationSnapshot;
import com.openjiuwen.client.transport.spi.CredentialProvider;

try (AgentClient client = AgentClients.builder()
        .endpointUrl("http://localhost:8080")
        .credentialProvider(CredentialProvider.staticToken(System.getenv("GATEWAY_TOKEN")))
        .build()) {
    InvocationRequest request = InvocationRequest.gatewayBuilder("assistant")
            .conversationId("conversation-1001")
            .mode(InvocationMode.BLOCKING)
            .input("总结本周进展")
            .build();

    try (InvocationCall call = client.invoke(request)) {
        InvocationSnapshot snapshot = call.completion().toCompletableFuture().join();
        System.out.println(snapshot.outputText());
    }
}
```

`endpointUrl` 是服务基址，SDK 自动补齐 `/a2a`。直连 Runtime 时增加
`.endpointType(EndpointType.RUNTIME)` 并使用 `InvocationRequest.runtimeBuilder()`。

## 能力点逐个展开

### 1. 三种调用模式

- `STREAMING`：`SendStreamingMessage`，订阅 `InvocationCall.events()`；`completion()` 在终态结算。
- `BLOCKING`：`SendMessage(returnImmediately=false)`，直接等待 `completion()`，不是本地聚合 SSE。
- `ASYNC`：`SendMessage(returnImmediately=true)`，等待 `accepted()` 后由业务调用
  `getInvocation(invocationRef)` 查询；SDK 不自动轮询。

### 2. 句柄、Task 与查询

`Handle.invocationRef()` 是业务操作句柄，`diagnosticTaskRef()` 仅供日志诊断。`getInvocation` 会通过
`GetTask` 查询并返回投影；找不到本地句柄映射时返回 `TaskState.UNKNOWN`，不会抛“Task 不存在”异常。
`close()` 只释放客户端观察资源，不会取消服务端 Task。

### 3. 用户输入续传

根 Task 进入非 client_tool 的 `INPUT_REQUIRED` 时，用 `ContinueInputRequest` 关联原 invocationRef：

```java
InvocationCall continued = client.continueInput(ContinueInputRequest.builder()
        .conversationId("conversation-1001")
        .relatedInvocationRef(originalInvocationRef)
        .input("批准继续")
        .build());
```

续传产生新的 invocationRef，但仍关联同一个服务端 Task，并强制继承首轮模式。

### 4. 本地工具与治理

注册工具不等于暴露工具。先通过 `client.tools().register(...)` 注册，再用
`InvocationRequest.Builder.exposure(ToolExposurePolicy.allow(...))` 或
`client.exposeInConversation(...)` 显式授权。ACTION 默认需要审批；执行顺序是策略门禁、审批、去重、执行、
保存结果、续传。生产环境应替换默认内存 `ClientStateStore`。

### 5. 工具调用确认

当事件流收到 `InvocationEvent.ToolConfirmationRequired` 时，先向用户展示
`ToolConfirmation` 中的工具名、调用摘要、风险等级和命中规则，再提交用户选择：

```java
client.respondToConfirmation(
        ToolConfirmationResponse.resume(event.invocationRef(), event.confirmation().toolCallId()))
    .toCompletableFuture()
    .join();
```

拒绝或取消分别使用 `ToolConfirmationResponse.reject(...)` 和 `cancel(...)`。三种回答都关联原
`invocationRef` 与 `toolCallId`，不会创建新的调用；后续状态继续从原事件流返回。回答对象自带幂等键，跨进程重试时可用 `withIdempotencyKey(...)` 固定业务键。

确认超时会收到 `ToolConfirmationTimedOut`，服务端按拒绝处理。对已经回答、已超时、调用不可恢复或已经关闭的确认再次提交，会抛出 `InvocationNotResumableException`；这时应刷新调用快照，不要重复提交旧回答。

## 配置项参考

- **endpointUrl**：Gateway 或 Runtime 基址，必填；与自定义 `transport` 二选一。
- **endpointType**：`GATEWAY`（默认）或 `RUNTIME`。
- **credentialProvider**：每次 Gateway HTTP 请求的 Bearer token 来源；单次请求 token 优先。
- **retryPolicy**：GetTask、SSE 重订阅和创建恢复策略；自定义 Transport 需自行实现。
- **maxDistinctConversations**：Client 生命周期累计不同 conversationId 上限，默认 `5`，名额不回收。
- **stateStore**：本地工具执行记录和提交 ACK；默认仅内存。
- **policyGuard / approvalProvider**：本地工具准入与审批；默认分别为全部放行、自动批准。
- **rawResponseObserver**：异步 wire 观测；启用时必须配置 executor，队列满时丢最新观测而不阻塞主链路。

> ⚠️ Builder 的高级选项是 Java API，不是 Spring/YAML 属性；不要编造 `openjiuwen.client.*` 配置键。

## 坑位与排错

> ⚠️ Gateway 请求使用 `runtimeBuilder()` 会漏掉必需 agentId；Gateway 固定用 `gatewayBuilder(agentId)`。

> ⚠️ 工具注册后远端仍看不到时，检查调用级或会话级 `ToolExposurePolicy`，默认是不额外暴露。

> ⚠️ 默认 state store 进程退出即丢失，不能承诺跨重启工具去重和 ACK 恢复。

> ⚠️ `InvocationCall.close()` 或 Client `close()` 不等于 CancelTask；当前 Gateway 也未开放 `CancelTask`。

> ⚠️ 当前 `AgentClient.close()` 也会关闭外部注入的 Transport 和工具 executor；不要在多个不同生命周期的
> Client 之间共享这些实例。

## 端到端校验

1. 分别以 BLOCKING、STREAMING、ASYNC 调用同一 Agent，确认三种受理与结算行为不同。
2. STREAMING 模式订阅 events，验证背压、终态与 `ProgressUncertain` 后的主动查询。
3. ASYNC 等待 `call.accepted()` 完成后，用 `call.invocationRef()` 调 `getInvocation`，确认最终投影。
4. 触发 `INPUT_REQUIRED`，续传后确认新 invocationRef 与相同 diagnostic Task。
5. 注册但不暴露工具，确认服务端看不到；显式暴露后再验证策略、审批和重复 toolCallId 防重。

## API 锚点

- `com.openjiuwen.client.api.AgentClient`
- `com.openjiuwen.client.api.AgentClients`
- `com.openjiuwen.client.api.InvocationRequest`
- `com.openjiuwen.client.api.InvocationCall`
- `com.openjiuwen.client.api.InvocationSnapshot`
- `com.openjiuwen.client.api.ContinueInputRequest`
- `com.openjiuwen.client.api.InvocationMode`
- `com.openjiuwen.client.api.ToolConfirmation`
- `com.openjiuwen.client.api.ToolConfirmationResponse`
- `com.openjiuwen.client.api.InvocationNotResumableException`
- `com.openjiuwen.client.api.InvocationEvent.ToolConfirmationRequired`
- `com.openjiuwen.client.api.InvocationEvent.ToolConfirmationTimedOut`
- `com.openjiuwen.client.tool.spi.ToolExposurePolicy`

## See also

- [JVM Agent Client API](../api/agent-client.md)
- [JVM Agent Client SPI](../spi/agent-client.md)
- [部署 Agent Gateway](agent-gateway.md)
- [A2A 指南](a2a.md)
