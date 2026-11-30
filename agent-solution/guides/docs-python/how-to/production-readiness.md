---
title: Python Agent 生产就绪
description: 从开发门禁迁移到生产服务时，对状态、并发、协议、安全、观测、部署和交付证据进行收口。
audience: both
status: verified
---

# Python Agent 生产就绪

## 适用场景 / 不适用场景

**适用**：本地语义和装配测试已通过，准备进入共享环境、灰度或生产部署。

**不适用**：还没有跑通 working baseline，或仍在选择 Agent 类型。先完成 [Quick Start](../quick-start/overview.md)。

## 最小交付基线

生产就绪不是一个测试命令，而是以下边界都有可复核证据：

| 领域 | 必须明确 |
| --- | --- |
| 版本 | Python、agent-core、runtime commit、A2A SDK、宿主锁文件 |
| 状态 | Task、Session、Cache、在途句柄各自的所有者、TTL、重启和多副本结论 |
| 并发 | 单实例上限、队列、超时、取消、下游并发预算和 Redis 故障行为 |
| 协议 | A2A Card/Task/Artifact 或 REST JSON/SSE/错误信封的原始 wire |
| 安全 | TLS、认证、授权、租户来源、凭据注入、日志与轨迹脱敏 |
| 生命周期 | start、ready、drain、stop、终止宽限期和资源释放 |
| 观测 | 日志关联、指标、轨迹、审计、降级与数据保留策略 |
| 升级 | 契约、wire、恢复和回滚的重跑范围 |

## 状态与多副本

进程内 Store 只适合单进程验收。多副本、滚动升级或重启恢复场景必须外置协议可见的 Task 状态和需要跨副本读取的 Session；在途流、取消事件和连接句柄仍是进程内运行态，不能直接序列化外置。

外置实现必须说明主键、租户隔离、TTL、CAS/并发覆盖、序列化、幂等、终态单向推进和后端不可用时的行为。内存替身测试不能证明 Redis 或数据库生产档可用。

## 并发与背压

`openjiuwen.service.concurrency` 整段缺省表示准入能力不激活。显式配置 `max_concurrent_tasks: -1` 表示启用活跃任务跟踪但不限流；非负值通过 Redis 槽位实施实例级任务准入。宿主必须调用 `build_task_concurrency`，并将产出的 `admission` 和 `active_task_query` 注入实际入口。

还要分别定义：HTTP/Task 并发、远端委派 `max_concurrency`、排队上限、队列超时、模型/Tool 超时和客户端断连。不能用一个数字代替所有层级的预算。

## 协议与恢复

- A2A 检查 Card 公开地址、版本头、Task 状态序列、Artifact、错误和请求体上限；
- REST 检查路由、Content-Type、同步信封、SSE 原始 framing、错误信封和断连语义；
- 中断与续接检查会话、Task 和输入锚点，不允许重复副作用；
- 同进程双入口共享 orchestrator、TaskStore、准入和轨迹装配件。

## 安全边界

Runtime 提供出站认证、TLS 材料、凭据解密与工具护栏审计扩展，接线见 [A2A 指南](a2a.md)和[基础设施 SPI](../spi/infrastructure.md)。入站 TLS、认证、授权、公开路由、速率限制和管理端点保护由宿主 Web/网关层承担；`RestChannel.build_context` 只把已证实的身份与租户映射到执行上下文，不能自行相信请求体里的声明。

凭据只从环境变量、secret 目录或宿主 secret provider 注入。日志、异常、wire、轨迹和审计记录不得出现 token、认证头、预签名地址或第三方异常中的敏感正文。

## 生命周期与部署

- readiness 必须读取正在服务的同一实例，不临时新建依赖；
- 容器终止宽限期大于 `lifecycle.shutdown_timeout_s`；
- 反向代理关闭 SSE 缓冲，读超时覆盖业务最长响应；
- init hook 失败按配置 fail-fast，不能带病接流量；
- stop 支持部分初始化状态并释放客户端、后台任务、连接和 exporter。

## 验收与证据

执行顺序：

```text
unit/semantic → assembly → contract（有 SPI 时）→ wire → deploy → upgrade rerun
```

至少记录测试命令、通过/跳过数量、原始协议结果、真实后端故障注入、重启/多副本结论、未验证项和回滚方法。[`verification-evidence.yml`](../snippets/verification-evidence.yml) 和 [`deployment-checklist.yml`](../snippets/deployment-checklist.yml) **仅作为验收记录模板**，不合并到运行配置。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.bootstrap.a2a_app.create_a2a_app`
- `agent_runtime.bootstrap.rest_app.create_rest_app`
- `agent_runtime.bootstrap.concurrency_wiring.build_task_concurrency`
- `agent_runtime.bootstrap.lifespan.runtime_lifespan`
- `agent_runtime.bootstrap.readiness`

## See also

- [部署与切换](deployment.md)
- [验证指南](verification.md)
- [状态与缓存](state-and-cache.md)
- [可观测性](observability.md)
