---
title: 部署注册发现中心：发现 Agent Card 并解析运行时路由
description: 部署 registry-discovery-center，配置部署发现、Card 安全、租户隔离和路由句柄解析，并验证逻辑发现与实例路由两个平面
audience: both
status: verified
---

# 部署注册发现中心：发现 Agent Card 并解析运行时路由

Registry & Discovery Center（RDC）维护 Agent 逻辑 Card 与运行时实例路由。它把“有哪些能力”与
“请求应发往哪个实例”分成两个平面，并用 PostgreSQL RLS 隔离租户数据。当前 Gateway 和 Runtime Consumer 使用统一 API v2；部署源接入通过 `DeploymentDiscoveryProvider` 扩展。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | Gateway 需要按 agentId、serviceId 或 capability 发现健康实例 |
| ✅ 适用 | 部署平台需要以快照或 watch 事件同步 Runtime 实例 |
| ❌ 不适用 | 把 `routeHandle` 当公开 URL；它是 opaque handle，只能交回 RDC 解析 |
| ❌ 不适用 | 用逻辑 Card 发现接口获取实例 endpoint；逻辑候选不包含 endpointUrl |

## 最小装配契约

依赖并启动 `com.openjiuwen:registry-discovery-center`，准备 PostgreSQL 数据库，由 Flyway 建表。

```yaml
spring:
  datasource:
    url: ${RDC_JDBC_URL:jdbc:postgresql://localhost:5432/agent_rdc}
    username: ${RDC_DB_USER:agent_rdc}
    password: ${RDC_DB_PASSWORD:}

server:
  port: 8092

openjiuwen:
  registry:
    route-handle-secret: ${RDC_ROUTE_HANDLE_SECRET:}
    auth:
      adapter: static-token
      token: ${RDC_REGISTRY_API_TOKEN:}

rdc:
  deployment-discovery:
    enabled: true
    reconcile-interval: 30s
    instances: []
  registry:
    security:
      caller-allowlist: {}
    card-fetch:
      verify-signatures: true
      target-cidrs: []
```

生产环境优先提供 `DeploymentDiscoveryProvider` Bean；`instances` 仅适合静态环境或本地验证。
宿主的注册与发现使用 [统一 API v2](../api/agent-bus.md)。

## 能力点逐个展开

### 1. 逻辑 Card 发现

`POST /api/registry/discover` 接收 tenant/caller context 和 agentId、serviceId、a2aSkillId 中至少一个条件，
返回去重后的 Card 候选。结果为 `SUCCESS`、`NO_MATCH`、`VERSION_UNAVAILABLE` 或
`CONSTRAINT_UNAVAILABLE`。模型的新鲜度类型包含 `FRESH`、`STALE_CARD` 和 `STALE_SOURCE`，但当前发现接口会
过滤后两者，只返回 `FRESH` 候选。这一平面不返回 routeHandle 或 endpointUrl。

### 2. 运行时实例路由

实例可按 agent、service 或 capability 列出。响应包含 opaque `v2:` routeHandle，不暴露 endpointUrl。
`POST /api/registry/route-handle/resolve` 在校验 tenant 后返回 instanceId、endpointUrl、routeKey、
contractVersion 和 capabilityVersion。调用方不得自行解析 handle、缓存其内部字段或跨 tenant 复用。

### 3. 部署发现与协调

`DeploymentDiscoveryProvider.listInstances()` 返回权威全量快照，`watchInstances(consumer)` 可选地推送增量。
provider 重启时应改变 `sourceGeneration()`，避免新进程从低 revision 开始而被误判为旧事件。
RDC 会抓取 Agent Card、校验、协调生命周期并周期性刷新。

没有部署平台 provider 时，可用静态实例完成本地联调：

```yaml
rdc:
  deployment-discovery:
    instances:
      - tenant-id: tenant-a
        service-id: assistant-runtime
        instance-id: assistant-runtime-01
        base-url: http://localhost:8090
        readiness: READY
        framework-type: JIUWEN
```

### 4. 安全和健康

`CallerAuthorizationPolicy` 对 tenant/callerRef 做授权。Card fetch 可启用 mTLS、签名校验和目标 CIDR 限制，
防止通过注册地址访问任意网络。健康探针路径可配置，默认使用标准 Agent Card 路径。

### 5. 使用统一 API v2

新注册流程先调用 `/v2/agents/{agentId}/instances`，保留服务端返回的实例 ID 与心跳策略；
按策略发送心跳，实例不存在时重新注册，停止时幂等注销。
发现方查询实例候选，并把 routeHandle 原样交给 `/v2/route-handle:resolve`，不能自行解包。
完整方法表见 [Agent Bus API](../api/agent-bus.md)。当前 `instances:watch` 返回能力不支持，
Card 读取只保留最新快照；不得把占位接口和 version 参数视为已支持订阅或历史回放。

### 6. 统一 API 的签名与租户绑定

所有部署环境都必须配置 `openjiuwen.registry.route-handle-secret`：使用私有随机值，去掉首尾空白后至少
32 个字符。缺失、过短或使用公开开发密钥都会导致启动失败。多个 RDC 副本需使用一致的密钥。
统一 API 返回 `rh1:` 路由句柄，并由 `/v2/route-handle:resolve` 验证签名和租户；
`/api/registry` 的 `v2:` 句柄只能用于对应接口，不能混用或由客户端解码。

`openjiuwen.registry.auth.caller-tenant-bindings` 按 callerRef 映射租户。
请求带 `X-Caller-Ref` 且绑定租户与 `X-Tenant-ID` 不一致时返回 403 `TENANT_MISMATCH`。
缺少 callerRef 或没有绑定项时只记录审计，不因此拒绝访问；该映射不能替代完整的身份认证和授权。

## 配置项参考

- **openjiuwen.registry.route-handle-secret**：统一 API 路由句柄签名密钥，必填。
- **openjiuwen.registry.auth.adapter / token**：统一 API 认证实现及其令牌；使用 `static-token` 时从部署密钥注入 token。
- **openjiuwen.registry.auth.caller-tenant-bindings**：callerRef 到租户的绑定映射，默认空。

- **rdc.deployment-discovery.enabled**：启用部署源协调；启用后 push `/register` 返回 410。随应用发布的部署模板默认 `true`；不加载该模板时属性类默认 `false`。
- **rdc.deployment-discovery.reconcile-interval**：快照协调周期。随应用发布的部署模板默认 `30s`；属性类裸默认 `60s`。
- **rdc.deployment-discovery.draining-grace-period**：DRAINING 宽限期，默认 `30s`。
- **rdc.deployment-discovery.removed-retention**：REMOVED 记录保留时间，默认 `7d`。
- **rdc.deployment-discovery.removed-cleanup-interval**：清理周期，默认 `1h`。
- **rdc.registry.security.caller-allowlist**：按 tenant 配置允许的 callerRef；空列表仅要求 callerRef 非空。
- **rdc.registry.card-fetch.verify-signatures**：Card 签名校验，默认 `true`。
- **rdc.registry.card-fetch.signer-pems-by-kid**：可信 signer kid 到 PEM 公钥的映射；开启签名校验时必须提供可匹配的密钥。
- **rdc.registry.card-fetch.mutual-tls**：Card fetch mTLS，默认 `false`。
- **rdc.registry.card-fetch.client-pkcs12-location / client-pkcs12-secret**：mTLS 客户端 PKCS#12 位置与口令。
- **rdc.registry.card-fetch.trust-pkcs12-location / trust-pkcs12-secret**：mTLS 信任库位置与口令。
- **rdc.registry.card-fetch.dial-deadline / response-deadline**：Card 连接与响应期限，默认分别为 `5s`、`10s`。
- **rdc.registry.card-fetch.target-cidrs**：允许访问的目标网段；空值会告警，生产应收紧。
- **rdc.deployment-discovery.instances**：本地或静态环境的实例列表；生产优先使用 provider。
- **agent-bus.registry.mvp.local-cache.ttl-ms**：数据库短暂不可用时的本地路由缓存 TTL，默认 `5000` ms。
- **agent-bus.registry.mvp.probe-path**：实例健康探针路径，默认 `/.well-known/agent-card.json`。

> ⚠️ 上述是部署与安全接入需要设置的公共参数；其余内部属性不要设置。
> 使用 deployment discovery 时，必须关闭 `rdc.pull-registration`。

## 坑位与排错

> ⚠️ `verify-signatures=true` 但未配置可信 signer 时，未签名 Card 会被拒绝。这是默认发布门禁。

> ⚠️ deployment discovery 开启后调用 `/register` 得到 410 是预期行为，不是服务故障。

> ⚠️ `v2:` handle 的 tenant 与请求 tenant 不一致返回 `tenant_isolation_violation`，不要重试到其他租户。

> ⚠️ RDC 与 Event Bus 同机部署时不要让两个 PostgreSQL 都占宿主 5432；显式分配端口和数据库。

## 端到端校验

1. 启动数据库和 RDC，确认 Flyway 完成且 8092 监听。
2. 让部署 provider 返回一个 READY Runtime，并确认 RDC 成功抓取其 Agent Card。
3. 调用 `/api/registry/discover`，确认逻辑候选不含实例 URL。
4. 调用 `/api/registry/instances/{tenantId}/{agentId}` 获取 `routeHandle`，再调用
   `/api/registry/route-handle/resolve`，确认 endpoint 与该实例一致。
5. 用另一 tenant 解析同一 handle，预期被拒绝；停数据库后仅在本地缓存 TTL 内允许降级读取。

## API 锚点

- `com.openjiuwen.rdc.model.deployment.DeploymentDiscoveryProvider`
- `com.openjiuwen.rdc.model.deployment.DeploymentInstanceEventConsumer`
- `com.openjiuwen.rdc.model.deployment.DeploymentInstanceEvent`
- `com.openjiuwen.rdc.model.deployment.ListDeploymentInstancesResult`
- `com.openjiuwen.rdc.model.deployment.DeploymentSourceException`
- `com.openjiuwen.rdc.model.deployment.SourceRevisionGapException`
- `com.openjiuwen.rdc.security.CallerAuthorizationPolicy`
- `com.openjiuwen.rdc.model.CallerNotAuthorizedException`

## See also

- [部署 Agent Gateway](agent-gateway.md)
- [接入 Runtime Bus Consumer](runtime-bus-consumer.md)
- [Agent Bus SPI](../spi/agent-bus.md)
- [版本兼容与依赖坐标](../compatibility.md)
