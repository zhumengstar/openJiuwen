---
title: 日志、OTel 轨迹与全链路审计
description: 配置 Core 日志与会话关联，并用 Runtime OTel 和 trajectory.link 串联请求、模型、工具与远端调用。
audience: both
status: verified
---

# 日志、OTel 轨迹与全链路审计

## 适用场景 / 不适用场景

**适用**：需要接入自己的日志系统、关联会话日志，或把 HTTP 请求、Agent、LLM、Tool 和远端委派串成可检索链路。

Core 日志可以单独使用。Runtime 链路部分还需要对应的 Collector 或 Redis；只写配置不能证明这些后端已经可用。鉴权、告警和数据保留策略由宿主与观测平台承担。

## 最小装配契约

两段能力可以独立启用：

```yaml
openjiuwen:
  service:
    otel:
      enabled: true
      endpoint: http://otel-collector:4317
      protocol: grpc
      service_name: notes-agent
      sample_rate: 1.0
    trajectory:
      link:
        enabled: true
        ttl_seconds: 604800
        queue_capacity: 10000
        flush_interval_ms: 1000
```

- `otel` 负责 span 采集和 OTLP 上报；需要安装 runtime 的 `otel` 可选依赖。
- `trajectory.link` 负责 trace/run 标识、传播副索引、执行树和审计存储；需要宿主注入 Redis。
- 两段默认都关闭，不应在未配置时增加可感知行为或热路径开销。

## 能力点逐个展开

### Core 日志后端与会话关联

仅需要输出日志时，从 `openjiuwen.core.common.logging` 获取对应类别的 logger。
应用已有日志平台时，实现 `LoggerProtocol`，在启动阶段把实例注册到需要接管的类别：

```python
from openjiuwen.core.common.logging import LogManager, LoggerProtocol


def install_agent_logger(backend: LoggerProtocol) -> None:
    LogManager.register_logger("agent", backend)
```

这只替换 `agent` 类别。模型、工具、工作流分别使用 `llm`、`tool`、`workflow`，
按实际需求分别注册，不要把接管一个类别理解为接管整个进程。
若使用内置配置文件，先调用 `openjiuwen.core.common.logging.log_config.configure_log(path)`，
再注册自定义实例；重载配置会重置管理器并关闭已有 logger。
`default` 与 `loguru` 是内置后端选择，完整实现义务见 [基础设施 SPI](../spi/infrastructure.md)。

自建调用边界可以临时绑定会话标识，并在离开时恢复：

```python
from openjiuwen.core.common.logging import agent_logger, get_session_id, set_session_id


def log_task_started(session_id: str) -> None:
    previous = get_session_id()
    try:
        set_session_id(session_id)
        agent_logger.info("Agent task started")
    finally:
        set_session_id(previous)
```

Python 使用 `ContextVar` 保存关联信息。创建异步任务时会复制当前上下文，但不能假定任意线程池、
其他进程或远端请求都会自动携带它。日志会话标识也不等于 OTel trace ID 或租户授权。
自定义结构化事件使用 `events.register_event_class` 与 `create_log_event`；记录前检查字段和脱敏策略。
验证时并发运行两个会话，确认日志后端收到各自标识，异常结束后旧上下文得到恢复。

### A2A 与 REST 入口

`create_a2a_app` 和 `create_rest_app` 都能按配置装配 HTTP 根 span。AgentCore Handler 支持 `set_trajectory` 时，应用工厂会注入 Agent/LLM/Tool 轨迹装配件；其他 Handler 没有该入口时只保留外层 HTTP 轨迹并记录告警。

同一进程同时暴露 A2A 和 REST 时，应把 A2A 侧生成的 `app.state.trajectory` 和同一 `trajectory_link` 显式传给 REST 入口。各建一份会产生两个 provider、两份后台写任务和分裂的链路树。

### 远端传播

远端协调器会为出站请求安装 W3C `traceparent`。启用 `trajectory.link` 后，还通过传播副索引把父 run id 写入南向 metadata。远端 coordinator / batch runner 必须使用与入口相同的装配件，否则 HTTP span 存在但执行树无法挂父。

### 审计管理端点

`expose_trajectory_manage` 默认 `false`。启用管理查询路由时，宿主必须提供认证、授权和租户证实钩子；仅设置开关不等于管理面已经安全。普通业务入口不得相信请求中自报的 tenant id。

### 故障隔离

OTLP exporter 或审计写入失败不得改变 Agent 业务结果。后台队列满时丢弃新审计记录并告警，不阻塞执行线程；这意味着交付证据必须同时记录业务结果和观测丢弃/降级状态。

## 配置项参考

- **`otel.enabled`**：批一总开关，默认 `false`。
- **`otel.endpoint` / `protocol` / `headers`**：Collector 地址、`grpc|http` 和请求头。
- **`otel.service_name` / `service_version` / `service_instance_id`**：资源标识。
- **`otel.timeout_s` / `sample_rate`**：导出超时和采样率。
- **`trajectory.link.enabled`**：执行树和审计开关，默认 `false`。
- **`trajectory.link.ttl_seconds`**：记录 TTL。
- **`trajectory.link.queue_capacity` / `flush_interval_ms`**：异步写队列与刷新间隔。

## 坑位与排错

- 配了 `otel.enabled=true` 但缺少可选依赖：装配失败或能力隔离关闭；按日志确认，不能宣称已启用。
- `trajectory.link.enabled=true` 但没有 Redis：当前装配会告警并保持关闭。
- A2A 有轨迹、REST 没有：检查是否向两入口传入同一装配件。
- 远端 span 没有父链：检查 remote wiring 是否拿到 `trajectory` / `trajectory_link`。
- 管理端点能匿名访问：这是宿主安全缺口，立即关闭 `expose_trajectory_manage` 或补齐认证和租户证实。

## 端到端校验

至少验证：

1. 默认关闭时没有 exporter 和后台审计任务；
2. HTTP 请求、Agent、LLM、Tool span 具有同一 trace；
3. A2A 与 REST 共存时属于同一装配实例；
4. 远端调用携带有效 `traceparent`，执行树能关联父 run；
5. Redis、Collector 或队列故障不改变业务响应；
6. token、认证头、用户正文和内部地址符合脱敏策略；
7. 关停执行 flush 和 shutdown，不遗留后台任务。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.bootstrap.config.runtime_config.OtelConfig`
- `agent_runtime.bootstrap.config.runtime_config.TrajectoryLinkConfig`
- `agent_runtime.bootstrap.trajectory.maybe_assemble` / `maybe_assemble_link`
- `agent_runtime.ports.trajectory.TrajectoryStore`
- `agent_runtime.adapters.inbound.trajectory` / `adapters.outbound.trajectory`

## See also

- [配置驱动装配](config-driven-agent.md)
- [生命周期](lifecycle.md)
- [生产就绪](production-readiness.md)
- [runtime 扩展 API](../api/runtime-ext.md)
