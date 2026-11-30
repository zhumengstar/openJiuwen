# 接入 Agent Bus Consumer

本指南说明如何让一个已有的 Agent Runtime 订阅 Agent Bus 请求事件。业务开发者仍然只需提供
`AgentHandler`；Agent Bus SDK 和 `agent-service-bus-consumer` 负责 Broker 连接、事件订阅、A2A
请求桥接和响应发布。

## 1. 前置条件

- 宿主应用能够启动基础 Runtime，并已提供标准 A2A `RequestHandler` 和 `TaskStore`。
- 宿主已经注册一个可处理业务请求的 `AgentHandler`。
- Agent Bus Relay 和 Broker 可访问，所需 Topic 已按 Agent Bus 的部署要求准备。
- Runtime 的逻辑 `service-id` 和租户范围已经确定。
- 宿主可访问 RDC 统一 API v2（FEAT-048 v2）；caller 角色启用时需提供 Bearer 凭据。

## 2. 添加依赖

在 Runtime 宿主中引入：

```xml
<dependency>
  <groupId>com.openjiuwen</groupId>
  <artifactId>agent-service-bus-consumer</artifactId>
  <version>0.1.3</version>
</dependency>
```

该模块依赖 Agent Bus SDK。宿主不需要实现 Broker consumer、producer 或 Topic 订阅接口。
注册中心方面，模块自带 RDC 统一 API v2 客户端（发现与注册均走该面），宿主**不再需要**
任何注册中心 SPI 或实现依赖（`agent-registry-*` 制品族已废弃，不要引入）。
宿主将版本设为所使用的 Solution 发布版本（当前为 `0.1.3`）。
源码中的 consumer 依赖继承顶层 `${revision}`。

### 2.1 从源码构建

`agent-service-bus-consumer` 在 `agent-runtime-ext-java` 聚合 POM 中属于可选 profile。默认构建
不会包含该模块。从聚合目录构建时必须激活同名 profile：

```bash
cd common/agent-runtime-ext-java
mvn -Pagent-service-bus-consumer clean install
```

只构建 Consumer 模块时可以直接进入其目录，不需要激活聚合 POM 的 profile：

```bash
cd common/agent-runtime-ext-java/agent-service-bus-consumer
mvn clean install
```

单模块构建要求其父 POM、Agent Bus SPI 与 Agent Bus SDK 已能从当前 Maven reactor、本地仓库或远程
仓库解析。业务应用直接依赖已经发布的 `agent-service-bus-consumer` JAR 时也不需要 `-P`；
`-Pagent-service-bus-consumer` 只控制聚合工程是否参与构建，不是 Runtime 的功能开关。

## 3. 配置

### 3.1 RDC 与 Bus 配置

发现面走 RDC 统一 API v2（模块自带客户端）；设置 `AGENT_BUS_ENABLED=true` 启用 Bus：

```yaml
openjiuwen:
  service:
    service-id: ${RUNTIME_SERVICE_ID}
    bus:
      consumer:
        enabled: ${AGENT_BUS_ENABLED:false}
        registry-base-url: ${RDC_BASE_URL:http://127.0.0.1:8092}
        registry-token: ${RDC_REGISTRY_TOKEN}

agent-bus:
  role:
    runtime:
      enabled: ${openjiuwen.service.bus.consumer.enabled}
    caller:
      enabled: ${openjiuwen.service.bus.consumer.enabled}
  nameserver: ${AGENT_BUS_NAMESERVER:127.0.0.1:9876}
  tenant: ${AGENT_BUS_TENANT}
  event-bus-service-id: ${AGENT_BUS_EVENT_BUS_SERVICE_ID}
  reliability:
    enabled: false
```

配置含义：

| 配置项 | 作用 |
|---|---|
| `openjiuwen.service.service-id` | Runtime 的稳定逻辑服务 ID，用来匹配目标为本 Runtime 的请求事件 |
| `openjiuwen.service.bus.consumer.enabled` | Runtime 对外唯一的 Agent Bus 开关；同时启用入站消费和 Runtime 间 Bus Caller |
| `openjiuwen.service.bus.consumer.registry-base-url` | RDC 统一 API v2 地址（默认 `http://localhost:8092`） |
| `openjiuwen.service.bus.consumer.registry-token` | RDC 统一 API v2 的 Bearer 凭据；caller 角色开启时必填，缺失则启动失败 |
| `openjiuwen.service.bus.consumer.local-cache-ttl` | 发现候选的本地缓存 TTL（默认 5s，上限 30s） |
| `agent-bus.role.runtime.enabled` | SDK 内部映射项，值引用公共开关，装配请求 consumer 和响应 producer |
| `agent-bus.role.caller.enabled` | SDK 内部映射项，值引用公共开关，装配请求 submitter 和响应 consumer |
| `agent-bus.nameserver` | Broker 名称服务地址 |
| `agent-bus.tenant` | 本 Runtime 订阅和发布事件时使用的租户范围 |
| `agent-bus.event-bus-service-id` | Agent Bus Relay 的逻辑服务 ID |
| `agent-bus.reliability.enabled` | Runtime 侧设为 `false`，不装配 SDK 的数据库可靠性层 |

发现和缓存由模块自带的 RDC v2 客户端负责：每次调用携带 `X-Tenant-ID` 与
`Authorization: Bearer` 全局头；RDC 404（无卡）按空候选处理，503/网络故障时回退
新鲜缓存答案，缓存过期且无缓存时显式失败。

### 3.2 向 RDC 注册实例（可选）

模块自带注册客户端（走 RDC 统一 API v2 的 A1/A3 面）。需要 Runtime 自注册时，
配置 `openjiuwen.service.registry` 组并启用注册开关；Bus 的 SDK 配置沿用上一节，
注册租户必须与 `agent-bus.tenant` 一致：

```yaml
openjiuwen:
  service:
    registry:
      base-url: ${RDC_BASE_URL:http://127.0.0.1:8092}
      token: ${RDC_REGISTRY_TOKEN}
      tenant-id: ${RUNTIME_TENANT}
      registration:
        enabled: true
        address: ${RUNTIME_ADVERTISED_ADDRESS}
        port: ${RUNTIME_ADVERTISED_PORT}
        endpoint-path: /a2a
        contract-version: ${A2A_PROTOCOL_VERSION}
        card-source: local
        card-json: ${RUNTIME_AGENT_CARD_JSON}
```

将这些键合并到应用现有的 `openjiuwen` 配置段中，保留上一节的 Bus 开关。
`address` 填写调用端可访问的主机名或 IP，不包含协议和路径；`port` 为对应服务端口。
注册使用 `service-id` 作为 `agentId`，实例 ID 为 `agentId@address:port`。

`card-json` 提供与 Runtime 实际 Card 一致的完整 JSON，包括显示名称、业务版本、安全和地址
信息；`card-source` 必须为 `local`。RDC 按字节保真存储 Card，并要求 `Card.name` 与注册的
`agentId` 一致，不一致时注册失败。`contract-version` 是 A2A 协议版本，必须显式配置，
不从 `Card.version` 推导。

`openjiuwen.service.registry.registration.enabled` 默认关闭，且独立于 Bus 开关。
关闭时本模块不做任何注册动作，服务和 Agent 映射按 RDC 服务端既有方式维护。

如宿主已有进程内注册事实来源，可提供名为 `agentRegistrationSupplier` 的
`Supplier<RuntimeRegistrationSpec>` Bean 替换默认配置工厂。该对象仍须通过身份、租户、地址、
路径、协议版本和 Card 校验；仍需配置 Runtime 的 `service-id` 和注册 `tenant-id`。

当前按单默认 Agent、单实例部署，不支持运行中切换注册中心或跨重启恢复在途调用。

### 3.3 消费参数

普通部署不需要调整 consumer 的内部并发、轮询、重试和修复参数。确有容量调优需要时，可在
`openjiuwen.service.bus.consumer.tuning` 下设置：

```yaml
openjiuwen:
  service:
    bus:
      consumer:
        tuning:
          poll-interval: 1s
          payload-max-in-flight: 16
          bridge-max-in-flight: 16
          projection-max-in-flight: 16
          response-relay-max-attempts: 5
          response-relay-backoff: 100ms
          repair-interval: 5s
```

## 4. 业务 Handler

业务 Handler 与普通 A2A Runtime 相同，不需要增加 Agent Bus 专用方法。例如：

```java
@Bean
AgentHandler agentHandler() {
    return new MyAgentHandler();
}
```

Agent Bus 创建、流式创建和查询请求最终复用基础 Runtime 的 A2A `RequestHandler`，并由其调用该
`AgentHandler`。业务 Handler 不应直接消费 Topic，也不应发布 Task 投影事件。

## 5. 启动与检查

推荐按以下顺序启动：

1. 启动 Broker。
2. 启动 Agent Bus Relay。
3. 启动 Runtime 宿主。
4. 启动 Gateway 或调用端。

Runtime 启动时会检查必要装配。如果缺少 `service-id`、租户、A2A `TaskStore`、RDC v2 发现客户端
（caller 角色开启时还要求 `registry-token`）、`runtimeRequestConsumer` 或 `runtimeResponseProducer`，应用会直接启动失败，而不是在收到首条
消息后才报错。

Agent 初始化成功后，Runtime 执行自注册（若启用），再启动请求消费并发布 ready。
初始化或注册失败时，不发布 ready、不启动请求消费。关闭时先撤回 ready 并停止请求消费，
再注销自身，最后执行 Runtime 关闭流程并释放依赖客户端。

成功启动后应能观察到：

- Agent Bus SDK 已创建名为 `runtimeRequestConsumer` 和 `runtimeResponseProducer` 的 Bean。
- consumer 按租户和 `service-id` 订阅发给本 Runtime 的请求事件。
- 收到创建请求后，Runtime 执行业务 Handler，并发布 `*_ACCEPTED` 以及后续响应或状态事件。
- 收到查询请求后，Runtime 按 payload 中的 `taskId` 查询自身 `TaskStore`。

## 6. 流式调用

Agent Bus 只传输流式控制面事件，不传输 token chunk 或 SSE frame：

1. 流式创建请求通过 Agent Bus 到达 Runtime。
2. Runtime 调用 A2A `SendStreamingMessage` 语义，并等待第一个可观察流事件。
3. Runtime 发布 `*_ACCEPTED` 和 `*_STREAM_READY`，其中包含 `taskId` 和 `streamRef`。
4. Gateway 使用这些信息访问 Runtime 的标准 A2A `SubscribeToTask` HTTP/SSE 入口。
5. 后续流数据经点对点 SSE 返回，不再经过 Agent Bus。

`streamRef` 是当前进程生成的、与租户和 Task 绑定的短期接续凭据。它不是 SSE 数据本身。

## 7. 排障

| 现象 | 检查项 |
|---|---|
| 启动提示缺少 delivery adapter | 确认两个 SDK role 属性均引用公共开关，并检查 Agent Bus SDK 是否成功装配 |
| 启动提示缺少 response publisher | 检查公共开关、Broker 地址和 Agent Bus SDK 装配结果 |
| 启动提示缺少 RDC v2 发现配置 | 确认 `openjiuwen.service.bus.consumer.registry-base-url` 指向 RDC，且 caller 角色开启时提供了 `registry-token` |
| 自注册启动失败或持续未 ready | 检查 Agent 初始化结果、Nacos 连接、完整 Card JSON、显式注册地址及注册租户 |
| 自注册未生效 | 确认 `openjiuwen.service.registry.registration.enabled=true`，且 `base-url`/`token`/`tenant-id` 与 `registration.card-json` 配置完整 |
| Runtime 收不到事件 | 检查 tenant、目标 `service-id`、Relay 和 Topic 是否一致 |
| 请求被判定为 Task 不存在 | 查询/订阅 payload 必须携带真实 `taskId`，不能使用 client invocation ID 代替 |
| 流式请求只有 `STREAM_READY` | 这是控制面预期行为；后续数据应从 A2A `SubscribeToTask` SSE 获取 |
| `payloadRef` 请求返回 payload 为空 | 当前自动装配只读取内联 payload，尚不解析仅含 `payloadRef` 的正文 |
| 重启后重复处理历史请求 | 当前受理记录和响应投影记录保存在内存中，不跨进程重启恢复 |

## 8. 示例与相关文档

- [Agent Bus caller/callee 独立 Demo](../../../example/agent-bus-consumer-demo)
- [Agent Bus Consumer 特性](../features/agent-bus-consumer.md)
- [扩展模块 README](../../README.md)
