---
title: 部署 Agent Gateway：治理并转发 A2A 请求
description: 配置 Agent Gateway 的鉴权、租户、RDC 路由以及 DIRECT 或 BUS 转发，并验证同步、流式、查询和重订阅请求
audience: both
status: verified
---

# 部署 Agent Gateway：治理并转发 A2A 请求

Agent Gateway 是面向客户端的 A2A JSON-RPC 入口。它在 `POST /a2a` 上完成
Bearer 鉴权、租户绑定、参数校验、幂等与审计，再用 RDC 解析目标并选择 DIRECT 或 BUS 路径。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | 需要统一的 A2A 入口、租户治理和路由，而不希望客户端掌握 Runtime 地址 |
| ✅ 适用 | 需要在直连和可靠总线控制面之间切换 |
| ❌ 不适用 | 单体应用只调用本进程 Agent；直接使用 core API |
| ❌ 不适用 | 想用总线传输 token/SSE 帧；BUS 只承载控制面，数据流仍点对点传输 |

## 最小装配契约

依赖 `com.openjiuwen:agent-gateway`，版本见[兼容性表](../compatibility.md)。DIRECT 模式至少需要
Gateway、RDC、目标 Runtime 和一个有效凭据映射：

```yaml
gateway:
  path-mode: direct
  rdc:
    base-url: http://localhost:8092
    local-cache:
      ttl-ms: 5000
  test-credential:
    token: ${GATEWAY_TOKEN:}
    principalId: ${GATEWAY_PRINCIPAL:local-user}
    tenantId: ${GATEWAY_TENANT:tenant-a}
```

`test-credential` 只适合本地联调。生产环境应提供自己的 `CredentialDirectory` 和 `AuditSink` 实现，
并将自定义 Bean 标为 `@Primary`，或者显式排除包内默认组件，避免多实现注入歧义。

## 能力点逐个展开

### 1. 请求治理顺序

每个请求先验证 Bearer token，再从凭据获得权威 tenant，随后校验 JSON-RPC 方法与参数、计算幂等键并审计。
创建请求应在 `params.metadata.agentId` 提供目标；Gateway 也接受 `params.agentId`。
查询和订阅请求用 `params.id` 查找原 Task 的粘性路由。

当前方法白名单是 `SendMessage`、`SendStreamingMessage`、`GetTask`、`SubscribeToTask`。
`CancelTask` 尚未开放。治理阶段失败使用非 2xx HTTP；已进入方法执行后的失败使用 HTTP 200 加
JSON-RPC `error`，调用方不能只看 HTTP 状态码。

### 2. DIRECT 路径

`gateway.path-mode=direct` 是默认值。Gateway 向 RDC 解析路由句柄，随后把 unary 请求或 SSE
直接转给 Runtime。首次拿到 Task 后会记录 Task owner；`GetTask`、续跑与 `SubscribeToTask`
必须回到该 owner，而不是重新按 `agentId` 负载均衡。

### 3. BUS 路径

`gateway.path-mode=bus` 需要 `event-bus-sdk`、RocketMQ 和 PostgreSQL outbox。Gateway 以 caller
角色提交请求，等待 Runtime 经 `resp_out` 返回状态投影。流式创建收到 `STREAM_READY` 后，Gateway
再以 `streamRef` 直连 Task owner 的 `SubscribeToTask` SSE；总线不承载 SSE 帧。

BUS 模式还需：

```yaml
agent-bus:
  nameserver: ${AGENT_BUS_NAMESERVER:localhost:9876}
  namespace: ${AGENT_BUS_NAMESPACE:ascend-prod}
  producer-group: ${AGENT_BUS_PRODUCER_GROUP:eventbus-producer}
  tenant: ${GATEWAY_TENANT:tenant-a}
  gateway-service-id: ${GATEWAY_SERVICE_ID:gateway-01}
  event-bus-service-id: ${EVENT_BUS_SERVICE_ID:eventbus-01}
  role:
    caller:
      enabled: true
  reliability:
    enabled: true

spring:
  datasource:
    url: ${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/agentbus}
    username: ${SPRING_DATASOURCE_USERNAME:agentbus}
    password: ${SPRING_DATASOURCE_PASSWORD:}
```

### 4. 鉴权与审计扩展

`CredentialDirectory.find(token)` 返回 `Principal(principalId, tenantId)`；未知或撤销的 token 返回空。
`AuditSink.record(event)` 不得阻塞或破坏已通过的主链路。审计事件不包含 token 和 prompt 正文。
包内默认鉴权目录和日志审计 Bean 会常驻；自定义实现应使用 `@Primary` 覆盖注入选择。

## 配置项参考

- **gateway.path-mode**：`direct` 或 `bus`，默认 `direct`。
- **gateway.rdc.base-url**：RDC 基址，默认 `http://localhost:8092`。
- **gateway.rdc.local-cache.ttl-ms**：RDC 本地路由缓存 TTL，默认 `5000` ms。
- **gateway.bus.accept-window-ms**：等待受理投影窗口，默认 `30000` ms。
- **gateway.bus.response-window-ms**：等待业务响应窗口，默认 `60000` ms。
- **gateway.bus.dispatch-interval-ms**：Gateway outbox 派发周期，默认 `1000` ms。
- **gateway.bus.stream-first-frame-deadline-ms**：点对点 SSE 首帧期限，默认 `10000` ms。
- **gateway.bus.single-response-window-ms**：单次查询/订阅控制响应窗口，默认 `30000` ms。
- **agent-bus.lease-duration-ms**：Gateway outbox claim 租约，默认 `60000` ms。
- **agent-bus.nameserver / namespace / producer-group**：RocketMQ 连接、Topic 命名空间和 producer group。
- **gateway.routing.sticky-ttl-ms**：Task owner 粘性记录 TTL，默认 `3600000` ms。
- **gateway.routing.sticky-cleanup-interval-ms**：过期粘性记录清理周期，默认 `300000` ms。

> ⚠️ 上述是当前接入需要设置的公共参数；未列出的内部属性不要设置。
> `gateway.test-credential.*` 仅用于本地验证。生产凭据、密钥轮转和审计持久化应通过公开 SPI 接入。

## 坑位与排错

> ⚠️ 创建请求应把 `agentId` 放在 `params.metadata`，不能放进 message。
> 路由目标缺失或空白会得到 `VALIDATION_AGENT_ID`。

> ⚠️ BUS 返回 `STREAM_READY` 不是内容结束。确认 Gateway 能访问 Runtime 的 A2A SSE 地址，且
> `X-OpenJiuwen-Stream-Ref` 没有被代理删除。

> ⚠️ 正确 token 仍被拒绝 tenant 时，以凭据绑定 tenant 为权威；不要相信客户端自报 tenant。

> ⚠️ `GetTask` 或 `SubscribeToTask` 返回 Task 不存在时，检查是否使用了服务端 `taskId`，以及
> Gateway 粘性记录是否仍在 TTL 内。

## 端到端校验

```bash
curl -i http://localhost:8080/a2a \
  -H 'Authorization: Bearer <token>' \
  -H 'Content-Type: application/json' \
  --data '{"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{"message":{"role":"ROLE_USER","messageId":"m-1","parts":[{"kind":"text","text":"hello"}]},"metadata":{"agentId":"assistant"}}}'
```

依次验证：缺 token 返回 401；合法 token 不再报鉴权错误；同步请求返回 Task 或 Message；
`SendStreamingMessage` 返回 SSE；从响应取真实 `taskId` 后，`GetTask` 和 `SubscribeToTask` 能路由到同一 Runtime。

## API 锚点

- `com.openjiuwen.gateway.governance.auth.CredentialDirectory`
- `com.openjiuwen.gateway.governance.auth.Principal`
- `com.openjiuwen.gateway.obs.AuditSink`
- `com.openjiuwen.gateway.obs.AuditEvent`

## See also

- [部署 Event Bus](event-bus.md)
- [接入 Runtime Bus Consumer](runtime-bus-consumer.md)
- [部署注册发现中心](registry-discovery.md)
- [使用 JVM Agent Client](agent-client.md)
