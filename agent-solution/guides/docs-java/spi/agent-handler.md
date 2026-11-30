---
title: AgentHandler SPI
description: 为非 agent-core-java 执行引擎实现 AgentHandler，并接入 agent-runtime-java 的统一服务入口
audience: both
status: verified
---

# AgentHandler SPI

`com.openjiuwen.service.spec.spi.AgentHandler` 是 runtime 的执行引擎适配边界。它把异构执行引擎收敛为统一的同步、流式、
生命周期和资源准备契约，`agent-service-app` 继续负责 REST、A2A、健康探针和请求编排。

## 先判断是否需要实现

| 场景 | 做法 |
| --- | --- |
| 已有 `agent-core-java` 的 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent` | 使用 `JiuwenCoreAgentHandler`，不要自行实现 SPI |
| AgentScope 或企业自研执行引擎 | 实现 `AgentHandler`，把私有对象限制在 adapter 内 |
| 只需要改变 URL、JSON 或 SSE 外观 | 使用 Custom REST adapter，不重写 Handler |

## 方法契约

```java
import java.util.Optional;

public interface AgentHandler {
    QueryResponse query(ServeRequest request);
    void streamQuery(ServeRequest request, QueryStreamObserver observer);
    default void start() {}
    default void stop() {}
    default void clearSession(String conversationId) {}
    default Optional<Object> prepareTask(ServeRequest request) { return Optional.empty(); }
    default void completeTask(Optional<Object> taskToken) {}
}
```

- `query` 返回 `QueryResponse`；`result` 的类型是 `Object`，由适配器保持自己的结果形状，不要把固定 Map 写成公共契约。
- `streamQuery` 必须通过 `QueryStreamObserver` 调用 `onNext`、`onError`、`onComplete`；流式取消通过 `isCancelled()` 检查。
- `start` 在服务初始化期间调用一次，`stop` 在服务关闭期间调用；外部连接池和线程必须在这里或对应 hook 释放。
- `clearSession` 用于重置指定 `conversationId` 的持久化状态；没有状态时应安全 no-op。
- `prepareTask` 在一次请求处理开始前调用一次，可以返回本次请求专属的 opaque token；`completeTask` 在 `finally` 中调用，必须只释放该 token 对应的资源。

## 最小适配器骨架

```java
final class ForeignAgentHandler implements AgentHandler {
    private final ForeignEngine engine;

    @Override
    public QueryResponse query(ServeRequest request) {
        return mapResponse(engine.invoke(request.lastUserQuery(), request.getConversationId()));
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        try {
            engine.stream(request.lastUserQuery(), chunk -> observer.onNext(mapChunk(chunk)));
            observer.onComplete();
        } catch (RuntimeException error) {
            observer.onError(error);
        }
    }
}
```

示例只说明边界；真实 adapter 还必须处理引擎取消、超时、异常分类、会话一致性和资源释放。

## 错误和并发边界

- 能映射为稳定错误码时使用 `AgentExecutionException` 和 `AgentFailureDescriptor`；不要把异常堆栈或凭据写入响应。
- 同一会话是否允许并发由适配器明确决定；如果拒绝请求，适配器可以抛出异常或返回 `Optional.empty()`，runtime 会在清理路径传入空 token；`completeTask` 不得误释放其他请求的资源。
- `QueryChunk` 的 `type` 使用 runtime 约定：`chunk`、`interrupt`、`remote_agent_output`、`error`；不要自行伪造一个 `completed` 帧。
- A2A 和 REST 的协议 framing 由 runtime 完成；Handler 只产生领域响应和流式 chunk。

## API 锚点

- `com.openjiuwen.service.spec.spi.AgentHandler`
- `com.openjiuwen.service.spec.spi.QueryStreamObserver`
- `com.openjiuwen.service.spec.dto.ServeRequest`
- `com.openjiuwen.service.spec.dto.QueryResponse`
- `com.openjiuwen.service.spec.dto.QueryChunk`
- `com.openjiuwen.service.spec.exception.AgentExecutionException`
- `com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler`

## See also

- [接入异构 Java Agent 框架](../quick-start/integrate-framework.md)
- [agent-runtime API](../api/agent-runtime-java.md)
- [Custom REST](../how-to/custom-rest.md)
