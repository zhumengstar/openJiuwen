---
title: runtime 扩展与适配器接口文档
description: 出站适配器矩阵——agent-core、异构框架、远端与 Versatile、技能中心、状态、并发、轨迹与总线；含 Python 侧 ext 与 runtime 合仓的归属说明
audience: ai-coding
status: verified
---

# runtime 扩展与适配器接口文档

## 扩展与包归属对照

**适配器代码随 runtime 包发布。** Versatile、异构框架适配、技能中心客户端、自定义 REST 通道位于 runtime 的 `adapters/` 下。是否启用由对应配置和组合根接线决定；目标框架 SDK、数据库驱动及可选依赖仍须单独安装。存在模块不等于只打开配置就能完成接入。

**agent-core 用原生包。** 直接依赖 `openjiuwen`，没有 core 扩展包，也不需要。

Python Runtime 位于 `agent-solution` 仓的 `common/agent-runtime-ext-python`，导入包为 `agent_runtime`。

本页写的是这批适配器的公开面。

## 适配器矩阵与对应指南

| 适配器 | 模块 | 产出的端口 / 结果 | 对应指南 |
|---|---|---|---|
| agent-core | `adapters.outbound.agentcore` | `AgentHandler`（通用适配器）、客户端工具轨、技能安装 | [ReAct](../how-to/react-agent.md)、[Workflow](../how-to/workflow-agent.md)、[DeepAgent](../how-to/deepagent.md) |
| 异构框架 | `adapters.outbound.framework` | `AgentHandler` | [接入本地框架](../how-to/framework-adapter.md) |
| 宿主 Agent | `adapters.outbound.hostagent` | 字典事件到 `QueryChunk` | [部署与切换](../how-to/deployment.md) |
| Versatile | `adapters.outbound.versatile` | 远端 `AgentHandler`、HTTP、帧翻译 | [Versatile 对接](../how-to/versatile-agent.md) |
| 远端调用 | `adapters.outbound.remote` | 卡片、成员调用、批次、结果投影、委派占位体 | [Versatile 对接](../how-to/versatile-agent.md) |
| 状态与缓存 | `adapters.outbound.state_db` / `state_cached` / `cache_redis` / `session` | 状态外置与过期时间 | [中间件配置](../how-to/middleware.md) |
| 总线 | `adapters.outbound.bus`、`adapters.inbound.bus` | 准入、投影、消费 | [总线事件订阅](../how-to/bus-events.md) |
| 技能中心 | `adapters.outbound.skillhub` | 协调器、Provider、材料移交 | [SkillHub](../how-to/skillhub.md) |
| 任务并发 | `adapters.outbound.concurrency` | Redis 准入闸与活跃任务跟踪 | [生产就绪](../how-to/production-readiness.md) |
| 轨迹与审计 | `adapters.inbound.trajectory`、`adapters.outbound.trajectory` | HTTP 根 span、Agent/LLM/Tool span、传播、执行树和审计存储 | [可观测性](../how-to/observability.md) |

框架私有对象必须在适配器内部消化：`application` 与 `domain` 只接收端口与领域类型。

## agent-core 适配器

`AgentCoreHandler(agent_id, runner)` 是**通用**适配器，不区分推理型、深度型、工作流型：执行期问运行资源「这个标识是不是工作流」，是就走工作流执行入口，否则走通用智能体入口。

构造参数是位置形式的「标识 + 执行器」。`ReActAgentHandler` / `DeepAgentHandler` / `WorkflowAgentHandler` 是该类的别名。

配套件：`stream_adapter` 把原生输出帧转成 `QueryChunk`；`client_tool` 与 `client_tool_rail` 承载客户端工具的挂起与续接——后者区分「本轮不是续接」与「续接对不上本次调用」，前者该挂起、后者该拒绝。

## versatile 与远端适配速览

`adapters.outbound.remote` 负责目录、卡片解析、成员调用、可恢复流与结果投影；`application.remote_batch` 负责预算与深度准入、成员屏障。调用方不应直接依赖 HTTP 客户端的响应对象。

`adapters.outbound.versatile` 是非标准远端服务代理：`config` 保存端点与超时，`client` 承担 HTTP，`stream_adapter` 负责分帧，`handler` 对齐 `AgentHandler`。

远端委派载荷是 `interrupt`，远端业务输出是 `remote_agent_output`——两者不能都投影成用户追问。

配置驱动的远端寻址当前只完成 `static`：`a2a.remote_invocation.endpoints` 声明端点，宿主把 `build_remote_batch_runner_with_init` 返回的初始化钩子挂入组合根。`dynamic` 枚举已进入配置模型，但装配函数明确抛 `NotImplementedError`；不得把“有配置字段”写成“动态发现已支持”。

## 并发与轨迹装配速览

`bootstrap.concurrency_wiring.build_task_concurrency` 读取可选 `concurrency` 段。整段缺省表示能力不激活；显式配置 `max_concurrent_tasks: -1` 表示启用活跃任务跟踪但不限流，两种状态不能混为一谈。该 wiring 需要 Redis，并把 `admission` / `active_task_query` 注入 A2A 或 REST 组合根。

`bootstrap.trajectory.maybe_assemble` 读取 `otel`，`maybe_assemble_link` 读取 `trajectory.link`。前者负责 span 与 OTLP 上报，后者负责执行树、传播副索引和审计存储；两段可以独立启用。两入口共存时应共享装配件，避免双 provider、双后台写任务或链路分裂。

## 技能注入速览

`ports.skill_hub` 定义三个协议：Provider（去哪儿取材）、Installer（材料交给谁）、可选的 `SkillTargetResolver`（哪个实例能接收技能）。`adapters.outbound.skillhub.factory.build_skill_hub_coordinator` 按配置装出协调器，未启用时返回空，调用方据此不套装饰层。

装配错误在启动期暴露并带配置项路径，不推迟到请求期。错误通过 `SkillHubErrorCategory` 的九类枚举区分。

## 总线状态 API

`agent_runtime.ports.bus` 公开 `AdmissionStore`、`ProjectionStore` 与 `TaskStateProjecting`。
通过 `bootstrap.bus_wiring.build_bus_consumer` 注入准入记录、投影记录和状态观察实现；
这些记录与 A2A TaskStore 分别管理。方法和幂等义务见[总线存储 SPI](../spi/infrastructure.md#总线准入与投影存储)，
装配顺序见[总线事件指南](../how-to/bus-events.md)。

## 回调的两个方向

回调**接收**端点由入站组件消费，回调**投递**由出站客户端发送——两件事不要混。能力位必须由真实类型契约判定，不能因为对象上存在同名属性就宣称支持。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.adapters.outbound.agentcore.handler.AgentCoreHandler`
- `agent_runtime.adapters.outbound.agentcore.stream_adapter` / `client_tool` / `client_tool_rail`
- `agent_runtime.adapters.outbound.remote.client` / `member_caller` / `delegation_rail`
- `agent_runtime.adapters.outbound.versatile`
- `agent_runtime.adapters.outbound.skillhub.factory.build_skill_hub_coordinator`
- `agent_runtime.ports.skill_hub`（`SkillHubConfig`、`SkillHubErrorCategory`）
- `agent_runtime.ports.remote` / `remote_batch` / `bus` / `callback`
- `agent_runtime.bootstrap.remote_wiring` / `concurrency_wiring` / `trajectory`
- `agent_runtime.ports.task_admission` / `trajectory`

## See also

- [Python API 总览](overview.md)
- [SPI 二开总览](../spi/overview.md)
- [Runtime 公开接口](agent-runtime-python.md)
- [接入本地 Agent 框架](../how-to/framework-adapter.md)
- [Versatile 对接](../how-to/versatile-agent.md)
- [SkillHub 技能注入](../how-to/skillhub.md)
- [可观测性](../how-to/observability.md)
