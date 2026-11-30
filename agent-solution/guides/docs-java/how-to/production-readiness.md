---
title: Java Agent 生产就绪
description: 将本地 Agent 迁移到可部署服务，逐项核对状态、协议、安全、并发、发现、观测和证据
audience: both
status: verified
---

# Java Agent 生产就绪

生产就绪不是“本机能够启动”，而是服务在真实凭据、持久化状态、多副本、并发流量和依赖故障下仍遵守公开契约。本页给出从开发基线到生产部署的最小迁移清单；具体能力的接线仍以对应 how-to 为准。

## 适用场景 / 不适用场景

适合在已有 Agent 完成语义构造和基础托管后，统一检查状态、协议、安全、发现、观测和交付证据；也适合作为上线评审与版本升级后的回归清单。不适合用它替代 Agent 类型选型、业务验收、容量规划或具体 Provider/Adapter 的实现指南。

## 最小装配契约

生产装配至少保留以下边界：

```text
REST / A2A / Gateway
        ↓
runtime Controller → ServeOrchestrator → AgentHandler
                                           ↓
                            Agent + state + external resources
```

应用提供一个明确的 `AgentHandler` Bean，并按需要提供生命周期、安全、状态或发现扩展 Bean；Controller 和 `ServeOrchestrator` 由 runtime 拥有。先从[独立最小工程](../examples/minimal-agent-service/)取得可工作的基线，再逐项替换开发态依赖，不要在一次改动中同时重写协议、执行引擎和状态层。

## 能力点逐个展开

### 迁移清单

| 开发态 | 生产态替换或确认 | 漏配表现 | 验证 |
| --- | --- | --- | --- |
| 内存 Session/Checkpointer | Redis 或持久化 Provider，明确 TTL 与序列化 | 重启后中断或会话丢失，副本间状态不一致 | 重启、跨副本恢复、过期测试 |
| 单实例请求 | 多副本与并发准入策略 | 同会话并发冲突、过载或资源泄漏 | 相同/不同会话并发，观察准入计数 |
| 本地 REST | 标准 A2A、Custom REST 或 Gateway | Card、错误、SSE、取消语义不兼容 | 原始 HTTP/A2A/SSE wire |
| 测试 API key | IAM/RBAC/OAuth/HMAC 与 TLS | 未授权调用、凭据泄漏、错误详情过度暴露 | 拒绝矩阵、轮换、日志扫描 |
| 静态实例地址 | RDC `DeploymentDiscoveryProvider` 或平台发现 | 路由陈旧、租约过期、多租户串路由 | 注册/注销、租约、租户隔离 |
| 默认日志 | OpenTelemetry、轨迹或审计 sink | 无法关联 task、无法追踪敏感操作 | trace/task 关联、脱敏、sink 故障 |
| 本地工具/文件 | 工作区、Sandbox、资源限额和 allowlist | 越界访问、无限循环或资源耗尽 | 越界、超时、取消和资源释放 |

### 状态与并发

明确区分 Session、Checkpointer、Task 和长期 Memory。runtime 发布构件提供 `TaskAdmissionGate`、`TaskAdmissionListener`、`ActiveTaskQuery` 和 `ConcurrencyLoadSnapshot` 等并发契约；使用 solution 的实现时仍要验证同会话串行策略、全局上限、拒绝错误和配额释放。`shutdown/reset` 当前是 drain 集成预留方法，不能算作已提供的优雅下线能力。开发环境的单线程通过不能证明生产并发正确。

### 构建与恢复验收

按 [版本兼容](../compatibility.md) 的配套依赖构建应用、扩展 JAR、插件和测试模型，
检查依赖树及最终运行 classpath。完成装配与契约测试后，再接入真实协议和后端。

验收覆盖多工具、多 Rail 和子 Agent 中断，错误与重复回复、持久化恢复后的副作用计数、流结束与取消，
以及 SESSION 沙箱在实际执行线程上的隔离。通过公开执行入口验证 DeepAgent 环境和流的正常收尾。

### 协议、发现与部署

直接部署时核对 REST/A2A 路径、流式终态、错误映射和取消；经 Gateway/RDC 部署时，额外核对 opaque route、租户上下文、实例变更、租约和 BUS 路径。业务 Controller 不应绕过 runtime 编排边界直接调用 Handler。

### 安全与观测

密钥来自环境变量或受管凭据，不写入 YAML、响应和日志。认证失败、授权拒绝、下游超时和系统错误应可区分，但不暴露内部堆栈。每次请求保留可关联的 task、conversation 和 trace 证据，并为审计 sink 故障定义明确的失败或降级策略。

### 交付证据

```text
Versions: <Java/Spring Boot/OpenJiuwen artifacts>
Build: mvn test; mvn package
Assembly: <startup/health/readiness>
State: <checkpointer/memory/restart/multi-replica>
Upgrade: <extension rebuild/pending-task strategy/state compatibility/rollback/idempotency>
Wire: <REST/A2A/SSE request and observable result>
Security: <authz/authn/TLS/secret scan>
Observability: <trace/audit correlation and redaction>
Known limits: <external dependencies and untested boundaries>
```

## 配置项参考

- **状态后端配置**：按 [Middleware](middleware.md) 和所选 Provider 的公开配置设置端点、TTL 与序列化；生产环境不得依赖进程内状态。
- **`openjiuwen.service.security.*`**：控制 runtime 安全和 TLS 能力；密码与 token 通过部署环境或受管 secret 注入。
- **Gateway/RDC/Bus 配置**：仅在选择对应部署路径时设置；实例、租户和路由标识必须来自同一环境的控制面。
- **应用自有资源限制**：模型超时、Tool 超时、工作区配额和关闭等待使用业务前缀，不要伪造成 runtime 内置 key。

> ⚠️ 本页不穷举组件属性。只设置对应 API/how-to 明确公开的配置项；其余实现属性不得作为稳定契约依赖。

## 坑位与排错

> ⚠️ 最常见的误判是把启动成功当成生产就绪。启动只证明装配能够创建；重启恢复、多副本并发、原始协议、安全拒绝、取消和资源释放都需要独立证据。

正确：先保留 working baseline，每替换一类生产依赖就运行该层的 contract test，再运行完整 wire 验收。

错误：一次性替换 Handler、协议、Redis、IAM 和发现实现，只用一次正常查询判定所有边界正确。

## 端到端校验

1. 执行 `mvn test` 与 `mvn package`，记录 Java、Spring Boot 和 `agent-solution` 发布 POM 使用的依赖关系。
2. 启动服务，验证 `GET /health`、就绪状态、`POST /v1/query`、流式终态和 `POST /v1/reset_conversation`。
3. 使用原始 A2A/HTTP/SSE 请求验证 Agent Card、错误映射、超时和取消，而不只验证封装后的 SDK 调用。
4. 重启实例并跨副本恢复会话；分别验证相同会话和不同会话并发、拒绝与资源释放。
5. 运行认证/授权拒绝矩阵、TLS 验证、凭据轮换与日志脱敏检查。
6. 若使用 Gateway、RDC 或 Bus，验证实例注册/注销、租约过期、路由变更、租户隔离和故障恢复。
7. 将构建、装配、状态、wire、安全、观测和已知限制写入交付证据，未验证项不得写成已支持。
8. 用真实挂起状态验证重启恢复、重复回复处理及跨会话沙箱隔离，并保存证据。

## API 锚点

- 执行与编排：`com.openjiuwen.service.spec.spi.AgentHandler`、`com.openjiuwen.service.spec.spi.ServeOrchestrator`
- 生命周期与就绪：`com.openjiuwen.service.spec.lifecycle.AgentReadiness`、`com.openjiuwen.service.spec.lifecycle.AgentInitHook`、`com.openjiuwen.service.spec.lifecycle.AgentShutdownHook`
- 托管共享资源：`com.openjiuwen.service.spec.hosting.HostedSharedLifecycle`
- 并发：`com.openjiuwen.service.spec.concurrency.TaskAdmissionGate`、`TaskAdmissionListener`、`ActiveTaskQuery`、`ConcurrencyLoadSnapshot`
- 安全：`com.openjiuwen.service.spec.security.FineGrainedAuthorizer`、`ExternalAuthenticator`
- 发现：部署源扩展使用 `com.openjiuwen.rdc.model.deployment.DeploymentDiscoveryProvider`；注册与路由调用使用 [RDC 统一 API v2](../api/agent-bus.md)

## See also

- [已有 Agent 服务化](../quick-start/publish-agent-service.md)
- [会话与长期记忆](memory.md)
- [生命周期](lifecycle.md)
- [安全与外部调用](security.md)
- [注册发现](registry-discovery.md)
- [SPI 契约测试](../spi/contract-testing.md)
- [日志、Trace 与轨迹扩展](../spi/observability.md)
