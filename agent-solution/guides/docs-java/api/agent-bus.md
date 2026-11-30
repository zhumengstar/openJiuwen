---
title: Agent Bus API 参考
description: Agent Gateway、Event Bus、Runtime Bus Consumer 与注册发现中心的公开入口、事件信封、状态和路由协议参考
audience: both
---

# Agent Bus API 参考

Agent Bus 由四个相互独立的部署与依赖边界组成：Gateway 是北向 A2A 入口，Event Bus 是可靠控制面，
Runtime Bus Consumer 把控制面桥接到 Agent 服务，RDC 提供发现与路由。当前 Gateway 与 Runtime Consumer 使用 RDC 统一 API v2 处理实例注册、发现与路由。

可靠性边界按进程不同：Gateway 和 Relay 可使用 JDBC outbox/inbox；Runtime Consumer 的请求提交、响应投影与
重试是 Broker handoff 加进程内状态，不保证在 handoff 前的进程崩溃后恢复。

## 模块与入口

| Artifact | 直接使用的入口 | 责任 |
| --- | --- | --- |
| `agent-gateway` | `POST /a2a` | 鉴权、租户、校验、幂等、审计和 DIRECT/BUS 转发 |
| `event-bus-spi` | `AgentBusRequestSubmitter`、信封与端口 | 纯 Java 转发契约 |
| `event-bus-sdk` | Spring role 配置 | RocketMQ、JDBC outbox/inbox、角色自动装配 |
| `event-bus-relay` | 独立进程 | req/deliver 与 resp_in/resp_out 两组 Relay |
| `agent-service-bus-consumer` | Runtime 配置 | A2A bridge、Task 受理与响应投影 |
| `registry-discovery-center` | `/v2/*`，兼容 `/api/registry/*` | Card 发现、实例列表和 routeHandle 解析 |

RDC 的部署源扩展使用 `DeploymentDiscoveryProvider`，负责获取部署实例，与 v2 HTTP 调用的职责不同。

## Gateway 线协议

Gateway 支持 `SendMessage`、`SendStreamingMessage`、`GetTask`、`SubscribeToTask`，不支持
`CancelTask`。创建类请求应在 `params.metadata.agentId` 提供路由目标；Gateway 也接受
`params.agentId`。查询/订阅使用 `params.id` 的服务端 Task ID。SSE 使用标准 `text/event-stream`。

治理失败是非 2xx HTTP；方法执行失败是 HTTP 200 + JSON-RPC error。业务客户端必须同时检查两层。

## Event Bus 契约

`ForwardingEnvelope` 的关键字段：

| 字段 | 约束 |
| --- | --- |
| `messageId` | 消息唯一标识；outbox/inbox 去重键的一部分 |
| `eventType` | 决定 invocation/a2a 家族和 req/deliver/resp_in/resp_out Topic |
| `tenantId` | 必填，必须等于 routeHandle 的 tenant scope |
| `traceId` / `correlationId` / `idempotencyKey` | 必填，分别用于追踪、请求响应关联与业务重放 |
| `routeHandle` | opaque 路由句柄，不可解包推导 endpoint |
| `sourceServiceId` / `targetServiceId` | 逻辑服务身份，不是物理地址 |
| `inlinePayload` / `payloadRef` | DATA_BEARING 信封至少提供一个；inline 默认最大 64 KiB |

业务通常调用 `AgentBusRequestSubmitter.submit(envelope)`，返回 `ForwardingReceipt` 只表示 Broker handoff
是否被接受，不表示 Agent 已完成。

## 状态模型

| 状态空间 | 枚举值 |
| --- | --- |
| Outbox | `PENDING`、`DISPATCHING`、`ACKED`、`RETRY_SCHEDULED`、`DLQ`、`EXPIRED` |
| Inbox | `RECEIVED`、`DUPLICATE_SUPPRESSED`、`CONSUMED`、`REJECTED` |
| 调用投影 | `COMPLETED_RESPONSE`、`ACCEPTED_WITH_TASK`、`INPUT_REQUIRED`、`STREAM_READY`、`REJECTED`、`FAILED`、`UNKNOWN` |

`UNKNOWN` 表示受理窗口内无法确认是否创建 Task，不等价于失败；应复用同一 idempotencyKey 按恢复策略处理。

底层转发还公开 `ForwardingDispatcher.dispatch(...)`（入队回执）、
`ForwardingDeliveryPort.deliver(...)`（投递结果）和 `ForwardingCleanupPort`（终态清理）。
它们位于 `com.openjiuwen.bus.forwarding.spi`，装配与实现义务见[Agent Bus SPI](../spi/agent-bus.md#转发投递与终态清理)。

## RDC 统一 API v2

| 方法 | 用途 |
| --- | --- |
| `POST /v2/agents/{agentId}/instances` | 注册实例，返回派生的实例身份与心跳策略 |
| `PUT /v2/agents/{agentId}/instances/{instanceId}/heartbeat` | 空请求体心跳，按返回的间隔继续发送 |
| `DELETE /v2/agents/{agentId}/instances/{instanceId}` | 幂等注销，成功返回 204 |
| `GET /v2/agents/{agentId}/instances` | 查询实例候选，可筛选 contractVersion、region |
| `GET /v2/agents/{agentId}/card` | 读取最新 Card；当前不保存历史版本 |
| `GET /v2/agents` | 分页读取租户下的 Agent 目录 |
| `POST /v2/route-handle:resolve` | 在租户范围内解析 opaque 路由句柄 |

请求携带可信租户上下文，客户端使用 `X-Tenant-ID` 与认证材料。
`GET /v2/agents/{agentId}/instances:watch` 目前只是占位入口，返回能力不支持错误（HTTP 400），不能据此实现增量订阅。

统一 API 返回的 `routeHandle` 使用 `rh1:` 标记，调用方只原样传递。
RDC 必须配置私有的 `openjiuwen.registry.route-handle-secret`，去掉首尾空白后至少 32 个字符。
`auth.caller-tenant-bindings`（同属 `openjiuwen.registry` 前缀）绑定 callerRef 与租户；
已绑定调用方请求其他租户时返回 403 `TENANT_MISMATCH`，缺少或未绑定 callerRef 只审计。
部署步骤见[注册发现指南](../how-to/registry-discovery.md)。

## 兼容的 RDC HTTP API

以下 `/api/registry` 接口仍存在，与 v2 的请求、响应及身份字段不能混用。

| 方法 | 返回边界 |
| --- | --- |
| `POST /api/registry/discover` | 逻辑 Card 候选，无实例 endpoint/routeHandle |
| `GET /api/registry/instances/{tenantId}/{agentId}` | 指定 Agent 的实例 Card，含 opaque routeHandle |
| `GET /api/registry/instances/by-service/{tenantId}/{serviceId}` | 指定服务的实例 Card |
| `GET /api/registry/instances/by-capability/{tenantId}/{capability}` | 指定 capability 的实例 Card |
| `POST /api/registry/route-handle/resolve` | 校验 tenant 后返回 instanceId、物理 endpoint、routeKey 和契约/能力版本 |

开启 deployment discovery 时，`POST /api/registry/register` 返回 410；实例由 provider 协调进入目录。

`DeploymentDiscoveryProvider` 负责部署源快照和变更监听。自定义部署源见 [Agent Bus SPI](../spi/agent-bus.md)。

## API 锚点

- `com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter`
- `com.openjiuwen.bus.forwarding.spi.AgentBusEventType`
- `com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope`
- `com.openjiuwen.bus.forwarding.spi.ForwardingRouteHandle`
- `com.openjiuwen.bus.forwarding.spi.ForwardingReceipt`
- `com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode`
- `com.openjiuwen.bus.forwarding.spi.ForwardingStatus`
- `com.openjiuwen.bus.forwarding.spi.InvocationResponseStatus`
- `com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope.PayloadPolicy`
- `com.openjiuwen.gateway.governance.auth.CredentialDirectory`
- `com.openjiuwen.gateway.obs.AuditSink`
- `com.openjiuwen.rdc.model.deployment.DeploymentDiscoveryProvider`

## See also

- [部署 Agent Gateway](../how-to/agent-gateway.md)
- [部署 Event Bus](../how-to/event-bus.md)
- [接入 Runtime Bus Consumer](../how-to/runtime-bus-consumer.md)
- [Agent Bus SPI](../spi/agent-bus.md)
