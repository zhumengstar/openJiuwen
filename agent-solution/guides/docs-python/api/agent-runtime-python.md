---
title: agent-runtime Python 接口文档
description: AgentHandler SPI、领域契约、两类入站入口、状态端口与配置模型的自包含参考——按模块边界一页写完
audience: ai-coding
status: verified
---

# agent-runtime Python 接口文档

本 runtime 是嵌入宿主进程的 Agent 托管 SDK：提供执行契约、标准服务入口、状态与生命周期，不替代 Agent 的推理循环。本页按模块边界记录宿主与适配器开发者会直接 import 的公开面。

## 模块划分

| 模块 | 职责 | 宿主是否直接用 |
|---|---|---|
| `agent_runtime.ports` | 端口协议：Handler、状态、缓存、远端、总线、技能中心 | 是（实现或注入） |
| `agent_runtime.domain` | 领域类型：请求、结果、Task 状态机、续接输入 | 是（产出与消费） |
| `agent_runtime.application` | 执行编排、在途流登记、远端批次 | 少数（共享编排器时） |
| `agent_runtime.adapters.inbound` | A2A、REST、总线入站 | 间接（经工厂） |
| `agent_runtime.adapters.outbound` | agent-core、异构框架、远端、状态、技能中心出站 | 见 [runtime-ext.md](runtime-ext.md) |
| `agent_runtime.bootstrap` | 组合根工厂、配置加载、生命周期、各类 wiring | 是（装配入口） |

依赖方向单向：`adapters` 依赖 `application` 与 `domain`，`domain` 不依赖任何适配层。框架私有对象必须在适配器内部消化。

## AgentHandler SPI（唯一接入点）

以下按返回类型简写契约；实际实现通常用带 `yield` 的 `async def stream_query`。

```python
from collections.abc import AsyncIterator
from typing import Protocol
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse

class AgentHandler(Protocol):
    agent_id: str
    priority: int
    def is_healthy(self) -> bool: ...
    async def query(self, request: ServeRequest) -> QueryResponse: ...
    def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]: ...
    async def start(self) -> None: ...
    async def stop(self) -> None: ...
    async def clear_session(self, conversation_id: str) -> None: ...
```

`start` 只做依赖初始化与就绪所需检查，`stop` 关闭连接并等待在途执行。端口上**没有** `cancel` 方法：取消由消费侧停止拉取驱动，实现在异步生成器的 `finally` 里释放资源。

`stream_query` 的返回值必须是可被 `async for` 消费的异步迭代器；当前 Protocol 和内置实现采用异步生成器。若自行返回 AsyncIterator，应使用不带 `async` 的 `def`；不要写成 `async def` 再返回迭代器，否则得到的是 coroutine，运行期会在编排层消费时失败。

契约检查用 `ports.contract.satisfies` 或 `bootstrap.contract_check.require`；不要只用 `isinstance` 判断协议——运行时协议检查不验证成员类型与签名。

## 关键领域契约

| 对象 | 模块 | 用途 |
|---|---|---|
| `ServeRequest` | `domain.context` | 执行输入；完整非文本 Part 按消息保存在 `messages[].parts`，`metadata` 是请求级关联事实闭集 |
| `MessagePart` | `domain.message_part` | 框架中立的 `text/raw/url/data` Part；`raw` 是已解码字节，保留文件名、媒体类型和元数据 |
| `QueryResponse` | `domain.result` | 非流式聚合结果 `(result, conversation_id)` |
| `QueryChunk` | `domain.result` | 流式领域块；构造器 `of_chunk` / `of_event` / `of_final_answer` / `of_interrupt` / `of_remote_agent_output` / `of_error` |
| `TaskState` 与状态机 | `domain.task.state_machine` | Task 生命周期推进，终态单向 |
| `ResumeInput` | `domain.waiting.continuation` | 交互续接输入 |
| `ClientToolRequest` / `ClientToolOutcome` | `domain.client_tool` | 客户端工具请求与结果 |
| `ServeOrchestrator` | `application.serve` | 执行、在途流登记、批次与状态协作 |

结果规则：内容用 `of_event` / `of_chunk`；终答用 `of_final_answer` 且随后正常结束流；用户输入用 `of_interrupt` 并携带交互标识；错误用 `of_error` 且保留 code、kind、message；远端成员输出用 `of_remote_agent_output`——它不等于发起委派。

## 入站入口：A2A

```python
from agent_runtime.bootstrap.a2a_app import create_a2a_app

# handler、runtime_config、store、init 与 readiness 由宿主准备。

app = create_a2a_app(handler, name="example-agent", description="...",
                     url="https://agent.example.com/a2a/", config=runtime_config,
                     task_store=task_store, init_hooks=(init,), readiness=readiness)
```

工厂位于 `bootstrap.a2a_app`。runtime 提供卡片、协议路由、执行器、Task 与就绪视图；`/health` 由宿主自建。公开地址位于卡片的 `supportedInterfaces[0].url`，未配置公开 base URL 时按当前请求地址推导。**显式关键字参数优先于配置段**。

| 操作 | JSON-RPC 方法 | 关键结果 |
|---|---|---|
| 提交 | `SendMessage` | `result` 使用 A2A oneof 信封；Task 结果位于 `result.task` |
| 流式提交 | `SendStreamingMessage` | JSON-RPC 事件流 |
| 查询 | `GetTask` | 参数键为 `id`，返回 Task |
| 列表 | `ListTasks` | 按查询条件返回 Task 列表 |
| 订阅 | `SubscribeToTask` | 订阅已有 Task 的后续事件 |
| 取消 | `CancelTask` | 请求取消指定 Task |

`POST /a2a` 在解析 JSON 前按 `Content-Length` 执行请求体预检，默认上限 100 MiB；缺失、非法或超限返回 HTTP 413 空体，`a2a.max_message_bytes < 0` 时关闭预检。进入协议适配后，Part 必须满足内容互斥、base64、数量、尺寸、文件名、metadata 和 URL scheme 限制；违规映射 JSON-RPC `-32602`。纯文本请求保持既有 `ServeRequest` 消息形态，带非文本 Part 的请求和续接轮才在消息中携带完整 `MessagePart` 集合。具体限额见 [A2A 指南](../how-to/a2a.md)。

## 同进程托管多个 Agent

`agent_runtime.ports.hosting.HostedAgentDefinitions` 声明路由 ID 与 Handler 的对应关系，
`agent_runtime.bootstrap.hosted_app.create_hosted_a2a_app` 一次装配多实例应用。它与单实例工厂是两个入口。

```python
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.hosted_app import create_hosted_a2a_app
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.hosting import HostedAgentDefinitions


def host_agents(first: AgentHandler, second: AgentHandler, config: RuntimeConfig):
    definitions = (HostedAgentDefinitions.builder()
                   .add("writer", first)
                   .add("reviewer", second)
                   .default_agent("writer")
                   .build())
    return create_hosted_a2a_app(
        definitions, config=config, application_name="document-service")
```

注册 ID 大小写敏感，格式为 `[A-Za-z0-9][A-Za-z0-9_-]*`；同一 Handler 对象不能注册为两个 ID。
未指定默认项时使用第一项。Core Handler 还要求底层资源 ID 不重复，且尚未启动或绑定其他托管应用。

| 路径 | 行为 |
| --- | --- |
| `/a2a/agents/{agent_id}` | 指定实例的 A2A JSON-RPC |
| `/a2a`、`/a2a/` | 默认实例的兼容入口 |
| `/a2a/agents` | 实例清单及默认项 |
| `/a2a/agents/{agent_id}/.well-known/agent-card.json` | 指定实例的 Card |

逐实例 Card 和远端配置放在 `a2a.agents.<注册ID>`，不能引用未登记的 ID。
`application_name` 是存储作用域的一部分，必须稳定；省略时读取 `APP_NAME`。
未传 `cache` 时各实例使用内存 TaskStore，适合开发验收；生产外置状态需传共享 Redis 客户端。
当前托管入口会拒绝启用数据库 TaskStore 档或 `guardrail.enabled`，不能将单实例支持的所有配置直接搬入。
共享资源的实现义务见 [基础设施 SPI](../spi/infrastructure.md)，启停顺序见 [生命周期](../how-to/lifecycle.md)。

## 任务实例与请求上下文

`AgentCoreHandler(agent_id, runner, *, priority=0, envs=None, agent_factory=None)`
可接收 `agent_runtime.ports.task_agent.AgentFactory`，为每个任务创建并销毁独立 Agent 对象。
未传工厂时保持按资源 ID 解析的路径；工作流资源不能使用该 Agent 工厂模式。
`TaskScopedHandler.prepare_task(request)` / `complete_task(token)` 是可选协议，未并入必需的 `AgentHandler` 成员。
实现义务见 [AgentHandler SPI](../spi/agent-handler.md)。

`agentcore.request_context.enabled` 默认关闭。开启后，应用工厂将开关注入支持它的 Handler，
把部署环境、请求身份与 `runtime.request_context` JSON 快照送入 Core 会话。
身份可读取不等于租户权限已经校验；宿主和使用这些身份的组件仍需执行隔离。
这个开关不创建 Agent，也不自动启用 `agent_factory`。

## 成功响应的元数据

`agent_runtime.adapters.outbound.agentcore.response_metadata.ResponseMetadataProvider`
定义 `response_metadata(session, request)`，可同步或异步返回字符串键的映射；空映射表示不导出。
`create_a2a_app(response_metadata_provider=...)` 优先使用显式参数，其次按
`extensions.response_metadata_provider.impl` 选择已安装的扩展。Handler 必须支持对应注入口。
它读取当前请求的结果信息，不应改变 Agent 状态或返回凭据。可选的会话准备/请求结束钩子及失败语义见
[基础设施 SPI](../spi/infrastructure.md)。

## 入站入口：自定义 REST

```python
from agent_runtime.bootstrap.rest_app import create_rest_app
from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel

# handler、session_store 与 task_store 由宿主准备。

app = create_rest_app(handler, channel=MobileBankChannel(),
                      session_store=session_store, task_store=task_store)
```

工厂位于 `bootstrap.rest_app`，路由由 `build_rest_router` 生成，典型路径 `/v1/{project}/agents/{agent}/conversations/{conversation}` 及其 `/cancel`。`channel` 是可选注入项；省略时使用默认的 `MobileBankChannel`，自定义业务协议才需要显式传入自己的通道。

`RestChannel`（`adapters.inbound.rest.channel`）包含 `name` 和五个方法：`parse_request`、`build_context`、`format_event`、`format_error`、`format_response`。默认 REST 路径为 `/v1/{project}/agents/{agent}/conversations/{conversation}`，请求体通常使用 `input.query`。

`MobileBankChannel.build_context` 产出的 `metadata` 是**闭集**，只有四个关联事实键：

| 键 | 语义 |
|---|---|
| `trace_id` | 入站请求追踪标识 |
| `agent_id` | 路径或请求体中的宿主 Agent 标识 |
| `caller_params` | 查询串的原样映射 |
| `request_body` | 原始请求体，可用于宿主上下文 |

A2A 入站从消息数据片段的 `session_context.body` 取同一个 `request_body` 键；缺失时按空映射处理。runtime 领域层不解释其中字段，它不是控制面。

wire 形态：流式帧为 `custom_rsp_data.event` / `custom_rsp_data.content`，非流式聚合为 `{success, answer}`。错误出口包括 `channel_route_not_found`（404）、`unsupported_media_type`（415）、`invalid_json`、`invalid_body`、`invalid_request` 与远端失败终态——协议错误必须保留状态码与错误字段，不要让框架默认响应替代产品信封。

## 宿主接入

宿主将输入输出适配到 `AgentHandler`，再用公开应用工厂装配服务，
并配置状态存储、运行参数与生命周期。接入步骤见 [部署指南](../how-to/deployment.md)。

## 状态、缓存与其他端口

| 端口 | 模块 | 用途 |
|---|---|---|
| `SessionRequestStore` / `StateStorePort` | `ports.session` / `ports.state_store` | 会话快照、状态外置 |
| `RuntimeRedisClient` / `JsonCachePort` | `ports.cache` / `ports.json_cache` | 过期时间、键与值序列化 |
| `RemoteAgentCaller` / `RemoteAgentCardResolver` / `RemoteBatchRunner` | `ports.remote` / `ports.remote_batch` | 远端调用、卡片解析、批次 |
| `CallbackSink` / `CallbackBackfiller` | `ports.callback` | 回调接收与异步回灌 |
| `BusDeliveryPort` / `BusResponsePublisher` | `ports.bus` | 事件消费、确认、发布与投影 |
| `SkillHubConfig` 与三个协议 | `ports.skill_hub` | 技能中心的取材、移交与目标解析 |
| `SecretValue` | `ports.secret` | 掩码凭据类型 |

Task 状态是**协议可见事实**，会话状态是宿主内部事实，在途流句柄是**进程内运行态**（不可外置）。三者可以共享后端，接口语义必须分开。边界与判据见 [Task 状态与缓存](../how-to/state-and-cache.md)。

## Redis 客户端 API

`agent_runtime.ports.cache.RuntimeRedisClient` 提供异步 bytes 读写、过期和资源关闭契约。
`set(key, value, *, ttl_s)`、`setnx(key, value, *, ttl_s)` 必须带 TTL；
`delete_if_equals(key, expected)` 原子地比较并删除领取标记。
结构化命令包括 `hset/hget/hdel/hgetall`、`sadd/sismember/srem`、`hincrby` 和 `eval`；
写入 Hash/Set 的 `hset/sadd/hincrby` 也要求 `ttl_s`。`eval` 只接受一个 key，脚本自行设置过期。
实现、默认方法和重试义务见 [Redis SPI](../spi/infrastructure.md#redis-客户端实现)，
配置与注入见 [中间件配置](../how-to/middleware.md)。

## 服务配置速查

`bootstrap.config.runtime_config.RuntimeConfig` 是配置根，当前有十二个字段：`extensions`、`lifecycle`、`credential`、`security`、`a2a_access`、`otel`、`trajectory`、`a2a`、`runtime_db`、`concurrency`、`guardrail`、`agentcore`。其中 `concurrency` 和 `guardrail` 为可选段。状态缓存段 `middleware` 由 `bootstrap.cache_wiring` 单独按“段是否存在”判定装配，不是 `RuntimeConfig` 数据类字段。

配置绑定不等于能力已装配：远端静态端点需要 `remote_wiring` 的初始化钩子，任务并发需要 `concurrency_wiring` 和 Redis，轨迹由应用工厂按 `otel` / `trajectory.link` 读取并装配。`a2a.remote_invocation.discovery=dynamic` 当前会在装配期拒绝，稳定路径是 `static` 端点清单。

加载器 `bootstrap.config.loader.ConfigLoader` 按 文件 -> secret 目录 -> 环境变量 顺序绑定，环境变量以双下划线表达层级，**不做 `${VAR}` 插值**。逐项说明见 [配置驱动装配](../how-to/config-driven-agent.md)。

## 生命周期

runtime 提供六阶段编排，宿主提供进程与探针端点：

```text
configure -> initialize（init_hooks）-> ready（就绪视图翻转）-> serve -> drain -> close
```

- **`init_hooks`**：启动钩子序列，按序执行。注册运行资源、连库建表都在这一步；**工作流注册必须在这里**（编译要事件循环）。
- **`readiness`**：就绪视图由 runtime 提供、端点由宿主自建。注入自己的实例时，runtime 会把同一个对象既交给生命周期又导出到应用状态——各建一个的话宿主永远读到初始值。
- **`lifecycle.init_fail_fast`**：启动钩子失败时是否让进程启动失败。
- **`lifecycle.shutdown_timeout_s`**：排水上限，默认 30。容器的终止宽限期必须大于它。

**不要再用 Web 框架的启动事件装饰器**：组合根已挂应用生命周期，二者互斥，用事件装饰器注册的逻辑会静默不执行。

## 事件与 wire 的转换边界

```text
框架原生事件 -> QueryChunk -> channel / 协议适配器 -> wire event
                                  └──────────────> 总线事件（可选）
```

三层可以共享事件类别，但对象不能互换。每个投影必须保留关联标识、终态与错误语义，并定义未知事件类别的降级方式。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.ports.handler.AgentHandler`
- `agent_runtime.domain.context.ServeRequest`、`domain.message_part.MessagePart`、`domain.result.QueryChunk` / `QueryResponse`
- `agent_runtime.application.serve.ServeOrchestrator`、`application.active_streams`
- `agent_runtime.bootstrap.a2a_app.create_a2a_app`、`bootstrap.rest_app.create_rest_app`
- `agent_runtime.bootstrap.config.loader.ConfigLoader`、`config.runtime_config.RuntimeConfig`
- `agent_runtime.bootstrap.cache_wiring` / `task_store_wiring` / `state_store_wiring`
- `agent_runtime.bootstrap.remote_wiring` / `concurrency_wiring` / `trajectory` / `bus_wiring`
- `agent_runtime.adapters.inbound.rest.channel.RestChannel`、`inbound.rest.mobile_bank.MobileBankChannel`

## See also

- [Python API 总览](overview.md)
- [SPI 二开总览](../spi/overview.md)
- [agent-core Python 接口](agent-core-python.md)
- [Runtime 扩展与适配器接口](runtime-ext.md)
- [A2A](../how-to/a2a.md)、[自定义 REST 入口](../how-to/custom-rest.md)
- [Agent Runtime Python 技术架构总览](../architecture/00-OpenJiuwen技术架构总览.md)
