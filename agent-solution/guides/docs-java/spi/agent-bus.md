---
title: Agent Bus SPI：替换治理、部署发现与转发基础设施
description: 实现 Agent Gateway、Event Bus 和 RDC 的公开端口时需要满足的租户、幂等、租约、线程安全和失败语义
audience: ai-coding
---

# Agent Bus SPI：替换治理、部署发现与转发基础设施

这些 SPI 用于接入企业 IdP、审计平台、部署平台或自定义 Broker/持久化。使用内置实现时不需要实现这些端口；只有需要替换对应后端时才实现。

## Gateway 治理 SPI

| SPI | 方法 | 实现义务 |
| --- | --- | --- |
| `CredentialDirectory` | `Optional<Principal> find(String token)` | 未知/撤销 token 返回空；tenant 来自可信凭据，不信任请求正文 |
| `AuditSink` | `void record(AuditEvent event)` | 不抛异常阻塞主请求；不记录 token 或 prompt 正文 |

两个接口都应线程安全。生产实现应处理凭据轮转、超时和审计后端降级。
Gateway 已包含默认鉴权目录和日志审计 Bean；自定义实现注册到 Spring 时应标记 `@Primary`，
或显式排除对应默认组件，避免按接口注入时出现多候选。

## Event Bus 端口

| SPI | 责任 |
| --- | --- |
| `AgentBusRequestSubmitter` | 高层同步 handoff；返回 accepted 不代表业务完成 |
| `ForwardingOutboxPort` | tenant-scoped enqueue 与受 leaseOwner 保护的 ACK/retry/DLQ/expiry 转移 |
| `ForwardingOutboxClaimPort` | 原子 claim 到期记录并签发租约，是进入 DISPATCHING 的唯一入口 |
| `ForwardingInboxPort` | 以 `(tenantId, messageId, consumerServiceId)` 去重和记录终态 |
| `BrokerForwardingProducerPort` | 把 outbox record 或 outbound message 写入 Broker |
| `BrokerForwardingConsumerPort` | subscribe/poll/commit/reject；声明是否支持 Broker 侧属性过滤 |

实现必须调用框架状态机校验状态转移、对每次操作显式使用 tenant，并在跨租户访问时失败关闭，不能回退成全局查询。
outbox 终态与 retry 要清除租约；错误 leaseOwner、过期租约或非 DISPATCHING 记录必须拒绝修改。

### 转发投递与终态清理

`ForwardingDeliveryPort.deliver(record, nowMillisEpoch)` 接收已领取租约的 outbox 记录，
把成功、重复、可重试或不可重试失败转换为 `ForwardingDeliveryResult`，不写 Task 状态、不自行解包路由句柄。
这是通过转发 worker 构造器注入的传输端口，不是所有 Broker role 都会自动消费的 Spring Bean。
`ForwardingDispatcher.dispatch(...)` 则只负责入队与同步回执，不表示记录已投递或业务完成。

`ForwardingCleanupPort` 提供 `purgeOutboxTerminal(policy)` 与 `purgeInboxTerminal(policy)`。
在启用 reliability、cleanup 且提供 DataSource 的 Spring 环境中，可用该接口 Bean 替换默认 JDBC 清理实现。
它只删除超过保留期的终态记录，保留在途记录；按批次、条数和耗时预算清理，并互斥同库的并发清理任务。
与租户限定的业务读写不同，该维护入口按表所有者权限处理全租户终态数据，不能暴露为普通租户请求接口。
`PurgeResult` 返回已提交删除量和停止原因，部分批次失败不回滚之前已提交的批次。

上述接口均位于 `com.openjiuwen.bus.forwarding.spi`。

## RDC 部署发现 SPI

`DeploymentDiscoveryProvider` 的契约：

- `sourceId()` 在部署源生命周期内稳定；
- `sourceGeneration()` 在 provider 重启后变化；不支持 generation 可返回 0；
- `listInstances()` 返回该源的权威全量快照；源不可用时抛 `DeploymentSourceException`；
- `watchInstances(consumer)` 可选，事件 revision 必须连续，无法恢复的 gap 抛
  `SourceRevisionGapException`，由协调器触发全量恢复。

`DeploymentInstanceEventConsumer.onEvent(event)` 可以从 provider 线程调用，实现不要长时间阻塞或重入 RDC。
`CallerAuthorizationPolicy.authorize(tenantId, callerRef, traceId)` 拒绝时抛 `CallerNotAuthorizedException`。

## 注册发现接入边界

Gateway 与 Runtime Consumer 使用各自客户端访问 RDC 统一 API v2；公开协议见 [Agent Bus API](../api/agent-bus.md)。
接入部署平台时，实现上面的 `DeploymentDiscoveryProvider` 提供实例快照与变更。

## 选择规则

| 需求 | 扩展点 |
| --- | --- |
| 企业 token/claims 映射 | `CredentialDirectory` |
| 企业审计平台 | `AuditSink` |
| Kubernetes、服务网格或 CMDB 实例源 | `DeploymentDiscoveryProvider` |
| tenant/caller 自定义授权 | `CallerAuthorizationPolicy` |
| 替换 PostgreSQL outbox/inbox | forwarding persistence ports |
| 替换 RocketMQ | broker producer/consumer ports |

## API 锚点

- `com.openjiuwen.gateway.governance.auth.CredentialDirectory`
- `com.openjiuwen.gateway.obs.AuditSink`
- `com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter`
- `com.openjiuwen.bus.forwarding.spi.ForwardingOutboxPort`
- `com.openjiuwen.bus.forwarding.spi.ForwardingOutboxClaimPort`
- `com.openjiuwen.bus.forwarding.spi.ForwardingInboxPort`
- `com.openjiuwen.bus.forwarding.spi.broker.BrokerForwardingProducerPort`
- `com.openjiuwen.bus.forwarding.spi.broker.BrokerForwardingConsumerPort`
- `com.openjiuwen.rdc.model.deployment.DeploymentDiscoveryProvider`
- `com.openjiuwen.rdc.model.deployment.DeploymentInstanceEventConsumer`
- `com.openjiuwen.rdc.model.deployment.DeploymentSourceException`
- `com.openjiuwen.rdc.model.deployment.SourceRevisionGapException`
- `com.openjiuwen.rdc.security.CallerAuthorizationPolicy`
- `com.openjiuwen.rdc.model.CallerNotAuthorizedException`

## See also

- [Agent Bus API](../api/agent-bus.md)
- [部署 Event Bus](../how-to/event-bus.md)
- [部署注册发现中心](../how-to/registry-discovery.md)
