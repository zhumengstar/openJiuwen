---
title: 部署与切换
description: 将宿主接入 Runtime，配置依赖、状态与生命周期，并验证部署、探针和排水行为
audience: both
status: verified
snippets: ../snippets/deployment-checklist.yml
---

# 部署与切换

## 适用场景 / 不适用场景

**适用**：把已经在本地跑通的宿主接入 Runtime 并部署成服务。

**不适用**：

- 本地开发自测 —— 用 [安装、检查与启动](setup-and-run.md)。
- 系统地验证写出来的东西 —— 见 [验证你写的 Agent](verification.md)。

## 最小装配契约

部署前必须确认：

```text
1. 配置来源与优先级已记录（文件 -> secret 目录 -> 环境变量）
2. 状态、并发、远端端点和轨迹配置都有真实 wiring 消费方
3. 两个协议入口共存时共享 orchestrator、TaskStore、admission 和 trajectory
4. 反向代理支持 SSE 长连接且超时大于业务最长响应
5. 管理端点由宿主提供认证、授权与租户证实
6. 终止宽限期大于 shutdown_timeout_s
```

## 能力点逐个展开

### 配置装载

runtime 不读 `.env`。启动方显式装载：`set -a; . deploy/.env; set +a`，或容器的 `--env-file`。环境变量层级用双下划线表达。

### 探针

健康检查说明进程存活，就绪要求依赖到位。就绪端点由宿主自建，读 runtime 提供的就绪视图。两者不能用同一个实现。

### 长连接与超时

流式响应经过反向代理时，代理的读超时必须大于业务最长响应时间，且要关闭响应缓冲——否则客户端看到的是「一次性返回」而不是流。

### 停机排水

收到终止信号后停止接新请求，在途流在排水窗口内结束。容器的终止宽限期必须大于 `shutdown_timeout_s`，否则排水逻辑没跑完就被强杀。

### 状态与并发 wiring

`middleware` 段由独立 cache wiring 读取，不是 `RuntimeConfig` 字段。`concurrency` 整段缺省表示能力不激活；显式配置 `max_concurrent_tasks: -1` 表示跟踪活跃任务但不限流。宿主必须调用 `build_task_concurrency`，并将同一组 `admission` 和 `active_task_query` 注入实际入口；只写 YAML 不会生效。两项能力都依赖可用 Redis，失败策略必须在启动期明确。

### 远端端点与初始化

静态远端端点通过 `a2a.remote_invocation.endpoints` 声明，宿主还必须把 `build_remote_batch_runner_with_init` 返回的初始化 hook 挂到 lifecycle。当前 `discovery: dynamic` 会在装配期抛出 `NotImplementedError`，不能作为可部署能力。远端 metadata 默认不透传，只有端点白名单中的键可以转发。

### OTel、trajectory 与双入口

`otel` 负责 span 与 OTLP 上报，`trajectory.link` 负责传播副索引、执行树和审计存储。A2A 与 REST 同进程时应共享 provider、trajectory link、orchestrator、TaskStore 和准入对象，避免产生两份在途状态、两套后台任务或断裂的执行树。

`/manage/trajectory/**` 默认不暴露。宿主选择开启时，必须同时接入认证、授权和可信的 tenant 解析。Runtime 的出站认证与 TLS 扩展不负责保护入站管理端点，不能把公开路由本身当成已完成安全治理。

### 宿主接入

将框架执行适配到 `AgentHandler`，用公开应用工厂装配服务，并配置状态存储、运行参数和生命周期。上线前验证正常请求、错误、取消和续接行为，确认状态与协议契约符合预期。

## 配置项参考

- **`openjiuwen.service.lifecycle.shutdown_timeout_s`**：排水上限，与容器终止宽限期成对设置。
- **`openjiuwen.service.middleware.*`**：状态后端端点，见 [中间件配置](middleware.md)。
- **`openjiuwen.service.a2a_access.public_url`**：卡片对外地址，反向代理场景必须显式配。
- **`openjiuwen.service.concurrency.max_concurrent_tasks`**：任务级准入；整段缺省与显式 `-1` 的行为不同。
- **`openjiuwen.service.otel.*` / `trajectory.link.*`**：轨迹上报与执行树/审计，两段独立启用。
- **`openjiuwen.service.a2a.remote_invocation.*`**：静态远端端点、并发、队列、深度和失败取消；当前只支持 `static` 发现。

## 坑位与排错

**注意：卡片地址在反向代理后会变。** 不配 `public_url` 时按请求地址推导；代理没有正确透传原始 host 时，对端会拿到错误回连地址。

**排错：SSE 在生产变成一次性返回** —— 代理开了响应缓冲。

**排错：滚动更新期间请求失败** —— 就绪探针用的是健康检查，流量在依赖就绪前就进来了。

**排错：停机丢在途请求** —— 终止宽限期小于排水上限。

[`deployment-checklist.yml`](../snippets/deployment-checklist.yml) **仅作为部署验收记录**，不合并到应用配置；按其中项目逐条记录实际结果。

## 端到端校验

```bash
curl -fsS "$BASE_URL/.well-known/agent-card.json"   # 卡片地址是否为公开地址
curl -N -X POST "$BASE_URL/v1/<project>/agents/<agent_id>/conversations/<conversation_id>" \
  -H 'content-type: application/json' \
  -d '{"input":{"query":"hi"}}' # SSE 是否逐帧到达
kill -TERM $PID                                      # 排水是否完整
```

逐项记录：配置优先级、入口路径探测结果、状态后端档位、代理超时值、终止宽限期与排水耗时。部署级 E2E 的脚本与判据见 [验证与交付判定](verification.md)。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.bootstrap.lifespan.runtime_lifespan`
- `agent_runtime.bootstrap.readiness`
- `agent_runtime.bootstrap.concurrency_wiring.build_task_concurrency`
- `agent_runtime.bootstrap.remote_wiring.build_remote_batch_runner_with_init`
- `agent_runtime.bootstrap.trajectory.maybe_assemble` / `maybe_assemble_link`
- `agent_runtime.bootstrap.config.loader.ConfigLoader`

## See also

- [Runtime 生命周期](lifecycle.md)
- [验证你写的 Agent](verification.md)
- [runtime 生命周期、协议与扩展架构](../architecture/02-agent-runtime-python技术架构.md)
