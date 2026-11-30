---
title: 接入 Runtime Bus Consumer：让 Agent 服务收发总线请求
description: 为 agent-runtime-java 服务启用 agent-service-bus-consumer，映射 Runtime 与 Caller 角色并校验 Task 投影和点对点流式续接
audience: ai-coding
status: verified
---

# 接入 Runtime Bus Consumer：让 Agent 服务收发总线请求

`agent-service-bus-consumer` 把 Event Bus 的 deliver 事件桥接到 Runtime 已有的 A2A `RequestHandler` 和
`TaskStore`，并把 Task 状态投影回总线。业务 `AgentHandler` 不接触 Broker，也不需要复制 A2A 执行逻辑。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | 已有 agent-runtime-java 服务需要被 Gateway BUS 路径调用 |
| ✅ 适用 | Runtime 还要经 Bus 调用其他 Runtime |
| ❌ 不适用 | 只运行 Relay；Relay 使用 `event-bus-relay`，不托管 Agent |
| ❌ 不适用 | 需要通过 Bus 传递 SSE chunk；流数据仍走 Runtime A2A 订阅端点 |

## 最小装配契约

加入 `com.openjiuwen:agent-service-bus-consumer`，并提供稳定的服务标识：

```yaml
openjiuwen:
  service:
    service-id: ${SERVICE_ID:assistant-runtime-01}
    bus:
      consumer:
        enabled: ${AGENT_BUS_ENABLED:false}
        registry-base-url: ${RDC_URL:http://localhost:8092}
        local-cache-ttl: 5s

agent-bus:
  nameserver: ${AGENT_BUS_NAMESERVER:localhost:9876}
  namespace: ${AGENT_BUS_NAMESPACE:ascend-prod}
  producer-group: ${AGENT_BUS_PRODUCER_GROUP:eventbus-producer}
  tenant: ${AGENT_BUS_TENANT:tenant-a}
  event-bus-service-id: ${EVENT_BUS_SERVICE_ID:eventbus-01}
  role:
    runtime:
      enabled: ${openjiuwen.service.bus.consumer.enabled}
    caller:
      enabled: ${openjiuwen.service.bus.consumer.enabled}
  reliability:
    enabled: false
```

## 能力点逐个展开

### 1. 入站桥接

Consumer 支持创建/续跑、`GetTask` 和 `SubscribeToTask` 控制事件，不支持 `CancelTask`。它校验 tenant、
目标 serviceId、schema、deadline 与 payload 后，直接调用 HTTP A2A 入口共用的处理器，不经过本机 HTTP 回环。

### 2. 出站 Runtime 调用

公共开关同时映射 SDK 的 runtime 和 caller role：前者收请求并发响应，后者让 Runtime 间调用通过
`AgentBusRequestSubmitter` 发出。这里是 Bus Consumer 组合模块的特例，不应据此在普通 Event Bus 进程中任意开启双角色。

### 3. Task、幂等与投影

创建请求按 `tenantId + idempotencyKey` 在当前进程串行受理。同键同正文复用 Task，同键不同正文确定性拒绝。
投影先写进程内 store，再异步 relay；发布失败不回滚已经保存的 Task，repair scheduler 会再次扫描。

### 4. 流式边界

流式创建只经 Bus 返回 `STREAM_READY`、`taskId` 与 `streamRef`。Gateway 随后访问 Runtime 标准
`SubscribeToTask` SSE，并携带 `X-OpenJiuwen-Stream-Ref`。streamRef 默认有效 60 分钟，绑定 tenant 和 Task，
Runtime 重启后失效。

## 配置项参考

- **openjiuwen.service.bus.consumer.enabled**：唯一公共开关，默认 `false`。
- **openjiuwen.service.service-id**：Runtime 稳定逻辑 ID；启用 Consumer 时必填。
- **openjiuwen.service.bus.consumer.registry-base-url**：RDC 基址，默认 `http://localhost:8092`。
- **openjiuwen.service.bus.consumer.local-cache-ttl**：RDC 本地缓存 TTL，默认 `5s`。
- **openjiuwen.service.bus.consumer.tuning.poll-interval**：处理循环间隔，默认 `1s`。
- **openjiuwen.service.bus.consumer.tuning.payload-max-in-flight**：payload 阶段并发上限，默认 `16`。
- **openjiuwen.service.bus.consumer.tuning.bridge-max-in-flight**：A2A bridge 并发上限，默认 `16`。
- **openjiuwen.service.bus.consumer.tuning.projection-max-in-flight**：投影并发上限，默认 `16`。
- **openjiuwen.service.bus.consumer.tuning.response-relay-max-attempts**：响应发布最大次数，默认 `5`。
- **openjiuwen.service.bus.consumer.tuning.response-relay-backoff**：响应重试退避，默认 `100ms`。
- **openjiuwen.service.bus.consumer.tuning.repair-interval**：投影修复周期，默认 `5s`。
- **agent-bus.nameserver / namespace / producer-group / tenant**：Runtime 收发使用的 Broker 连接、Topic 命名空间、producer group 和租户范围。

> ⚠️ 上述是当前 Consumer 支持用户设置的属性；未列出的内部属性不要设置。Runtime 侧必须把
> `agent-bus.reliability.enabled` 保持为 `false`，该组合不要求 Runtime 配置 PostgreSQL outbox。

## 坑位与排错

> ⚠️ 只开启 runtime role 会导致 Runtime 间出站调用缺少 submitter；两个 role 必须都引用同一公共开关。

> ⚠️ serviceId 每次启动变化会造成新 consumer 身份和错误路由。使用部署系统提供的稳定逻辑 ID。

> ⚠️ 当前自动装配只处理 inline payload；只有 `payloadRef` 的正文不会被解析。

> ⚠️ 受理记录、pending call、投影和 streamRef 都是进程内状态，当前不承诺跨重启或多副本共享恢复。

## 端到端校验

启动 RDC、Relay、Broker、Gateway 和目标 Runtime。用 Gateway BUS 模式发送同步与流式请求，确认：

1. Runtime 只处理 targetServiceId 等于自身 serviceId 的事件；
2. 重复 idempotencyKey 不产生第二个 Task；
3. `GetTask` 返回真实 Task 投影；
4. 流式先出现 `STREAM_READY`，随后 SSE 从 Runtime 点对点到达；
5. 关闭开关重启后，服务仍可保持纯 HTTP Runtime，不残留 Bus Bean。

## API 锚点

- `com.openjiuwen.service.bus.consumer.autoconfigure.BusConsumerProperties`
- `com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter`
- `com.openjiuwen.service.spec.spi.AgentHandler`

## See also

- [部署 Event Bus](event-bus.md)
- [部署 Agent Gateway](agent-gateway.md)
- [agent-runtime-java API](../api/agent-runtime-java.md)
- [版本兼容与依赖坐标](../compatibility.md)
