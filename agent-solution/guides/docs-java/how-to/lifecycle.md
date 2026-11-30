---
title: 管理 Java Agent 服务生命周期
description: 使用 agent-runtime-java 的启动、就绪、停止和请求中断扩展点管理服务资源
audience: both
status: verified
---

# 管理 Java Agent 服务生命周期

生命周期扩展只负责资源预热、就绪状态、停止释放和请求中断通知；REST/A2A 编排、Task 状态机和 Handler 调用仍由 `agent-runtime-java` 管理。

## 适用场景 / 不适用场景

适合模型客户端预热、外部连接初始化、关闭时释放资源、暴露就绪状态和接收取消通知。不适合复制 `ServeOrchestrator`、Controller 或在 Hook 中重新执行 Agent。

## 最小装配契约

```java
@Component
final class WarmupHook implements AgentInitHook {
    @Override
    public void onInit(AgentLifecycleContext context) throws Exception {
        // 只做依赖就绪检查或轻量预热
    }
}
```

Hook 类型位于 `com.openjiuwen.service.spec.lifecycle`。应用可以提供 `AgentInitHook`、`AgentShutdownHook`、`AgentInterruptHandler`、`AgentReadiness` 和 `AgentServiceIdentity` Bean。

## 能力点逐个展开

### 初始化和停止

`AgentInitHook.onInit(AgentLifecycleContext)` 在 Spring 上下文就绪且 Handler 加载后执行。`AgentShutdownHook` 用于释放应用拥有的资源。Hook 失败应让服务启动或关闭结果明确失败，不要静默吞异常。

### 就绪状态

`AgentReadiness` 区分进程已启动和 Agent 已完成初始化：`isProcessUp()` 表示 HTTP/JVM 层可用，`isAgentLoaded()` 表示 Handler 可接收查询。健康响应不要把两者混成一个业务成功标志。

### 请求中断

`AgentInterruptHandler.interrupt(conversationId, InterruptReason)` 接收指定会话的中断通知。它不是新的查询入口，也不应删除其他请求拥有的会话资源。

### Handler 请求资源边界

异构 Handler 如果需要按请求借用 Agent 实例或租约，实现 `AgentHandler.prepareTask(ServeRequest)` 并返回 opaque token；请求结束时在 `completeTask(Optional<Object>)` 中只释放与该 token 对应的资源。空 token 和外部 token 必须是 no-op，确保并发请求互不释放资源。

### 托管共享资源与并发准入

多个 hosted handler 共用连接池或执行器时，实现 `HostedSharedLifecycle` Bean，让 runtime 按 `prepare → start → stop` 统一管理。并发治理则分别提供 `TaskAdmissionGate`、可选的 `TaskAdmissionListener` 和 `ActiveTaskQuery` Bean；不要把配额计数写进每个 Handler。

`TaskAdmissionGate.shutdown()` 与 `reset()` 在当前版本仍是 drain 集成预留方法。上线验收只应声明已验证的 `tryAcquire/release/currentCount/limit` 和活动任务快照，不要把预留方法当作现成的优雅停机流程。

## 配置项参考

- **`openjiuwen.service.agent-id`**：服务选择和身份配置，不替代生命周期 Hook。
- **`openjiuwen.service.security.*`**：安全功能开关和 TLS 配置，凭据通过环境变量或外部 secret 注入。
- **应用自有配置**：预热超时、外部连接和关闭等待时间使用业务前缀，不要伪造为 runtime 内置 key。

## 坑位与排错

> ⚠️ `start()`/`stop()` 是 Handler 生命周期；`AgentInitHook`/`AgentShutdownHook` 是应用生命周期扩展；`prepareTask()`/`completeTask()` 是单次请求资源边界。三者不能互相替代。

正确：在 `prepareTask()` 返回本次请求专属 token，在 `finally` 路径由 runtime 调用 `completeTask()`。

错误：在 `completeTask()` 中按 conversation ID 释放全局 Agent，或把请求级资源放到 `stop()` 才释放。

## 端到端校验

1. 启动时验证 Init Hook 执行顺序和失败行为。
2. `GET /health` 分别观察进程和 Agent 就绪状态。
3. 并发提交同一会话和不同会话请求，验证 token 资源不串用。
4. 主动取消流式请求，确认中断通知到达且服务可继续接收新请求。
5. 正常关闭，确认外部客户端、线程池和连接被释放。

## API 锚点

- `com.openjiuwen.service.spec.lifecycle.AgentInitHook`
- `com.openjiuwen.service.spec.lifecycle.AgentShutdownHook`
- `com.openjiuwen.service.spec.lifecycle.AgentInterruptHandler`
- `com.openjiuwen.service.spec.lifecycle.AgentReadiness`
- `com.openjiuwen.service.spec.lifecycle.AgentLifecycleContext`
- `com.openjiuwen.service.spec.hosting.HostedSharedLifecycle`
- `com.openjiuwen.service.spec.concurrency.TaskAdmissionGate`
- `com.openjiuwen.service.spec.concurrency.TaskAdmissionListener`
- `com.openjiuwen.service.spec.concurrency.ActiveTaskQuery`
- `com.openjiuwen.service.spec.spi.AgentHandler`

## See also

- [AgentHandler SPI](../spi/agent-handler.md)
- [生命周期 SPI](../spi/lifecycle.md)
- [已有 Agent 的服务化发布与对外集成](../quick-start/publish-agent-service.md)
- [安全与外部调用](security.md)
