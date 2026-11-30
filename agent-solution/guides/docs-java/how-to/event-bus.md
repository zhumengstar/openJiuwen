---
title: 部署 Event Bus：提供可靠的 Agent 控制面转发
description: 部署 RocketMQ、PostgreSQL 和 Event Bus Relay，并按 caller、runtime、relay 角色接入四段请求响应链
audience: both
status: verified
---

# 部署 Event Bus：提供可靠的 Agent 控制面转发

Event Bus 在 caller 与 Runtime 之间提供 `req -> deliver -> resp_in -> resp_out` 四段转发，
用 RocketMQ 传输，并在 Gateway/Relay 侧以 PostgreSQL outbox/inbox 提供可恢复投递与租户、去重、关联校验。
Runtime Consumer 的投影与重试当前仍是进程内状态，不属于跨重启持久化保证。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | Gateway 与 Runtime 需要异步解耦、重试、去重和受理状态投影 |
| ✅ 适用 | 多实例环境需要按 tenant、serviceId 和 routeHandle 精确投递 |
| ❌ 不适用 | 传输 token chunk、SSE frame 或大正文；这些走点对点通道或外部 payload store |
| ❌ 不适用 | 单进程直接调用；引入 Broker 与数据库没有收益 |

## 最小装配契约

模块分工固定：`event-bus-spi` 提供纯 Java 契约，`event-bus-testkit` 只用于测试，
`event-bus-sdk` 提供 RocketMQ/JDBC 与自动装配，`event-bus-relay` 是独立生产进程。

Relay 至少配置：

```yaml
agent-bus:
  nameserver: ${AGENT_BUS_NAMESERVER:localhost:9876}
  namespace: ${AGENT_BUS_NAMESPACE:ascend-prod}
  producer-group: ${AGENT_BUS_PRODUCER_GROUP:eventbus-producer}
  tenant: ${AGENT_BUS_TENANT:tenant-a}
  event-bus-service-id: ${EVENT_BUS_SERVICE_ID:eventbus-01}
  role:
    relay:
      enabled: true
  reliability:
    enabled: true

spring:
  datasource:
    url: ${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/agentbus}
```

启动 `event-bus-relay` 时还必须激活 `eventbus` profile；profile 负责启用调度器，
`agent-bus.role.relay.enabled=true` 负责启用 relay 端口，两者缺一不可。

## 能力点逐个展开

### 1. 四段事件流

caller 产生 `*_req`；Relay 校验并转为 `*_deliver`；Runtime 处理后产生 `*_resp_in`；
Relay 再投影为 caller 消费的 `*_resp_out`。调用和 A2A 各有一组四个 Topic，Topic 名由
`AgentBusEventType` 派生，不在 YAML 中手工声明。

### 2. 角色与端口

三个开关按进程职责装配端口：Relay 进程只开 relay，Gateway 只开 caller；需要同时收发的
Runtime Bus Consumer 会同时开 runtime 与 caller。业务提交优先依赖
`AgentBusRequestSubmitter.submit(ForwardingEnvelope)`；自定义可靠性或 Broker adapter 时才实现
outbox、inbox、producer、consumer 端口。不要在同一进程混装 Relay 与业务收发角色。

### 3. 信封约束

`ForwardingEnvelope` 同时携带 messageId、eventType、tenant、trace、correlation、idempotencyKey、
routeHandle、source/target service 和 payload。信封 tenant 必须与 routeHandle tenantScope 一致。
inline payload 默认上限 64 KiB；超过上限应只放 `payloadRef`，不能把大正文硬塞入消息。

### 4. 状态与可靠性

Outbox 状态为 `PENDING`、`DISPATCHING`、`ACKED`、`RETRY_SCHEDULED`、`DLQ`、`EXPIRED`；
Inbox 状态为 `RECEIVED`、`DUPLICATE_SUPPRESSED`、`CONSUMED`、`REJECTED`。消费端只有在业务处理成功后
commit，确定性坏消息 reject，临时失败保留重试机会。

可靠性不是四段都使用同一种实现：Gateway BUS 请求与 Relay 转发使用 JDBC outbox/inbox；Runtime Consumer 关闭
JDBC reliability，响应投影在进程内保存并按有限次数重试。Runtime 在 Broker handoff 前崩溃时，当前版本不承诺
恢复尚未发布的响应。

需要定制物理投递或终态数据清理时，按[转发 SPI 契约](../spi/agent-bus.md#转发投递与终态清理)接入。
自定义清理不得删除在途记录；多副本共享数据库时需保持清理互斥。

## 配置项参考

- **agent-bus.nameserver**：RocketMQ NameServer；SDK 配置模板默认 `localhost:9876`。
- **agent-bus.namespace**：Topic 命名空间；SDK 配置模板默认 `ascend-prod`。
- **agent-bus.producer-group**：producer group；SDK 配置模板默认 `eventbus-producer`。
- **agent-bus.tenant**：进程订阅和发布的租户范围，必须与信封一致。
- **agent-bus.gateway-service-id / event-bus-service-id**：稳定逻辑服务标识。
- **agent-bus.poll-wait-millis**：Broker 拉取等待时间，默认 `3000` ms。
- **agent-bus.lease-duration-ms**：Relay claim outbox 记录的租约，默认 `60000` ms。
- **agent-bus.relay-tick-limit**：单轮 Relay 最多处理的记录数，默认 `100`。
- **agent-bus.relay-fixed-delay-ms**：Relay 调度周期，默认 `1000` ms。
- **agent-bus.role.*.enabled**：按进程职责装配 caller、runtime、relay 端口；Relay 应独立部署。
- **agent-bus.reliability.enabled**：启用 JDBC outbox/claim；默认 `true`，需要 DataSource。
- **agent-bus.max-inline-payload-bytes**：JVM system property，覆盖默认 64 KiB inline 上限。

> ⚠️ 上述是当前部署需要设置的公共参数。Topic、outbox 状态、重试状态机及未列出的内部属性由 SDK
> 管理，不要用自定义 YAML 键绕开它们。

## 坑位与排错

> ⚠️ 不要照搬另一种进程的 role 配置。Gateway 只开 caller，Relay 只开 relay，Runtime Consumer
> 按其组合契约同时开启 caller 与 runtime。

> ⚠️ Relay 启动成功不代表 Broker 已可消费。首次 rebalance 可能需要约 30 秒；生产验收必须跑真实 Broker 测试。

> ⚠️ `reliability.enabled=true` 却没有 DataSource 会缺少 JDBC outbox。确认 Flyway migrations 已执行。

> ⚠️ SQL92 属性过滤未在 RocketMQ Broker 开启时，目标筛选不能按预期工作。

## 端到端校验

1. 启动 PostgreSQL、RocketMQ NameServer/Broker，并创建八个派生 Topic。
2. 启动 `event-bus-relay` 的 `eventbus` profile，确认 Flyway、forward relay 和 response relay 就绪。
3. 用 `event-bus-testkit` 先验证信封、去重和状态机，再在设置真实 NameServer 的环境执行 Broker 集成测试。
4. 提交一条请求，确认同一 correlationId 依次出现在 req、deliver、resp_in、resp_out，重复消息只消费一次。

## API 锚点

- `com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter`
- `com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope`
- `com.openjiuwen.bus.forwarding.spi.ForwardingOutboxPort`
- `com.openjiuwen.bus.forwarding.spi.ForwardingOutboxClaimPort`
- `com.openjiuwen.bus.forwarding.spi.ForwardingInboxPort`
- `com.openjiuwen.bus.forwarding.spi.broker.BrokerForwardingProducerPort`
- `com.openjiuwen.bus.forwarding.spi.broker.BrokerForwardingConsumerPort`

## See also

- [Agent Bus API](../api/agent-bus.md)
- [Agent Bus SPI](../spi/agent-bus.md)
- [部署 Agent Gateway](agent-gateway.md)
- [接入 Runtime Bus Consumer](runtime-bus-consumer.md)
