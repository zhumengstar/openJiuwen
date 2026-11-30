---
title: Agent Service 生命周期 SPI
description: 使用 init、shutdown 和 interrupt hooks 扩展 Agent 服务生命周期，并保持 runtime 的就绪与停止语义
audience: both
status: verified
---

# Agent Service 生命周期 SPI

runtime 将服务生命周期分为初始化、可服务、停止和活动执行中断几个边界。业务只通过公开 hook、托管共享资源和并发准入接口扩展预热、清理、中断与容量治理，
不复制 `agent-service-app` 的生命周期管理器。

## 可实现接口

| 接口 | 触发时机 | 适合做什么 |
| --- | --- | --- |
| `AgentInitHook` | Spring Context 就绪、Handler 加载后 | 预热模型/外部连接、校验资源和登记辅助数据 |
| `AgentShutdownHook` | Context 关闭前 | 停止后台任务、关闭业务资源和写出最终指标 |
| `AgentInterruptHandler` | 活动会话被用户或服务生命周期中断 | 取消外部执行、清理会话级资源 |
| `AgentReadiness` | 健康检查读取 | 区分 JVM/HTTP 已启动和 Agent 已完成初始化 |
| `AgentServiceIdentity` | 健康信息和生命周期日志读取 | 提供 `spring.application.name` 对应的服务身份 |
| `HostedSharedLifecycle` | 托管实例装配、统一启动和统一停止 | 管理多个 hosted handler 共用的进程资源 |
| `TaskAdmissionGate` | A2A/托管任务进入与释放配额时 | 实现进程级并发准入和占用计数 |
| `TaskAdmissionListener` | 配额成功占用和最终释放时 | 记录与配额生命周期一致的活动任务 |
| `ActiveTaskQuery` | 活动任务接口读取时 | 返回进程级或指定 hosted agent 的并发快照 |

## Hook 示例

```java
@Component
final class WarmupHook implements AgentInitHook {
    @Override
    public void onInit(AgentLifecycleContext context) {
        context.setAttribute("warmup", "done");
    }
}
```

`AgentLifecycleContext` 提供 `getAppName()`、只读属性视图、`setAttribute` 和类型化 `getAttribute`。属性只用于同一服务生命周期内的协作，
不要把它当作跨请求状态库。

Hook 由 runtime 按 Spring `@Order` 排序；初始化失败应让服务保持未就绪或按应用策略终止。停止和中断实现必须幂等，不能依赖 hook 只调用一次的假设。

## 托管共享资源

`HostedSharedLifecycle` 用于多个 hosted handler 共用一个连接池、执行器或外部客户端的场景。runtime 先调用 `prepare(applicationName, definitions)` 校验并准备共享资源，再统一 `start()`；所有 hosted handler 处理完停止后调用 `stop()`。实现必须容忍只完成部分 prepare/start 就进入停止。需要使用剩余关闭预算时，可覆盖 `stop(long remainingWaitMs)`。

它是 Spring Bean 式宿主扩展，不是单个 Agent 的 Rail，也不能用来接管 Controller 或 Handler 的请求编排。

## 并发准入与活动任务

`TaskAdmissionGate`、`TaskAdmissionListener` 和 `ActiveTaskQuery` 由 runtime 通过 Spring `ObjectProvider` 获取应用 Bean：

- `tryAcquire()` 成功后才形成配额占用，最终必须对应一次 `release()`；`limit()` 返回 `-1` 表示无限制。
- listener 只观察成功占用的任务。`onReleased(...)` 可能在事件处理或 TTL 调度线程中较晚到达，实现不能依赖请求线程或固定时序。
- `ActiveTaskQuery.snapshot()` 返回进程级视图，`snapshot(agentId)` 可选返回某个托管 Agent 的视图。
- `ActiveTaskInfo` 和 `ConcurrencyLoadSnapshot` 是只读数据契约，不是需要另行注册的 SPI。

当前源码将 `TaskAdmissionGate.shutdown()` 和 `reset()` 标记为预留，尚未接入 drain 流程。自定义实现可以为未来保留内部状态，但不能把调用这两个方法写成当前版本已经生效的优雅下线能力。

## 状态与入口

- `AgentHandler.start()` 在服务接收流量前调用；`stop()` 在关闭阶段调用。
- `AgentReadiness.isProcessUp()` 表示 JVM/HTTP 栈可用；`isAgentLoaded()` 表示 Handler 已初始化并可以处理 Query。
- `InterruptReason` 区分 `USER_REQUEST`、`LIFECYCLE_SHUTDOWN`、`LIFECYCLE_INTERRUPT` 和 `OTHER`。
- 活动流的中断由 runtime 处理；hook 只释放自身拥有的外部资源，不直接操作 Controller 或 SSE writer。

## API 锚点

- `com.openjiuwen.service.spec.lifecycle.AgentInitHook`
- `com.openjiuwen.service.spec.lifecycle.AgentShutdownHook`
- `com.openjiuwen.service.spec.lifecycle.AgentInterruptHandler`
- `com.openjiuwen.service.spec.lifecycle.AgentLifecycleContext`
- `com.openjiuwen.service.spec.lifecycle.AgentReadiness`
- `com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity`
- `com.openjiuwen.service.spec.lifecycle.InterruptReason`
- `com.openjiuwen.service.spec.hosting.HostedSharedLifecycle`
- `com.openjiuwen.service.spec.concurrency.TaskAdmissionGate`
- `com.openjiuwen.service.spec.concurrency.TaskAdmissionListener`
- `com.openjiuwen.service.spec.concurrency.ActiveTaskQuery`
- `com.openjiuwen.service.spec.concurrency.ActiveTaskInfo`
- `com.openjiuwen.service.spec.concurrency.ConcurrencyLoadSnapshot`
- `com.openjiuwen.service.spec.spi.AgentHandler`

## See also

- [生命周期与部署](../how-to/lifecycle.md)
- [已有 Agent 的服务化发布与对外集成](../quick-start/publish-agent-service.md)
- [安全与外部调用](security.md)
