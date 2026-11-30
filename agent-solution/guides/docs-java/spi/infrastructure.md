---
title: Java 基础设施与状态 SPI
description: 替换 runtime Redis、core 存储、Session、Checkpointer、Workspace 与 Memory 后端，并保持状态语义和资源边界
audience: both
status: verified
---

# Java 基础设施与状态 SPI

本域回答“状态存在哪里、怎样访问”。它不改变 Agent 执行、REST/A2A 协议或 Task 状态机。发布构件已经公开多组 Provider/Factory，不能只把 Redis 视为基础设施 SPI。

## 扩展面选择

| 要替换的能力 | Provider/Client | 注册入口 | 核心契约 |
| --- | --- | --- | --- |
| runtime Redis 命令门面 | `RuntimeRedisClient` | Spring Bean | text/binary 编码、原子写、TTL、scan、连接释放 |
| 模型客户端协议 | `Model.ModelClientFactory` | `Model.registerFactory(...)` / `registerClientFactory(...)` | provider 名、请求/连接配置、异步调用/流式能力和资源释放 |
| MCP client transport | `McpClientProvider` | `McpClientFactory.register(...)` 或 `ServiceLoader` | client type、连接/调用超时、协议资源和关闭 |
| 通用 KV | `KVStoreProvider` | `KVStoreFactory.register(...)` 或 `ServiceLoader` | type name、配置解析、KV/TTL/批量能力边界 |
| 对象存储 | `ObjectStorageProvider` | `ObjectStorageFactory.register(...)` 或 `ServiceLoader` | object key、读写/删除、流和资源释放 |
| 底层向量存储 | `VectorStoreProvider` | `VectorStoreFactory.register(...)` 或 `ServiceLoader` | schema、维度、过滤、相似度和批量语义 |
| Session store | `SessionStoreProvider` | `SessionStoreFactory.register(...)` 或 `ServiceLoader` | session 隔离、并发更新、恢复和清理 |
| Checkpointer | `CheckpointerProvider` | `CheckpointerFactory.register(...)` 或 `ServiceLoader` | 中断恢复、checkpoint 原子性、过期和重启 |
| 多租户 Workspace | `WorkspaceStoreProvider` | `WorkspaceStoreFactory.register(...)` 或 `ServiceLoader` | tenant/namespace、路径边界和对象一致性 |
| DeepAgent Todo | `TodoStorageProvider` | `TodoStorageFactory.register(...)` 或 `ServiceLoader` | session/tenant 隔离、任务项原子更新、重启恢复和 I/O 失败 |
| 外部长期记忆 | `MemoryProvider` | 使用方公开装配入口 | 初始化、预取、同步 turn、工具调用、关闭和 session 结束 |
| core Memory 宿主 | `MemoryRuntime` | `ServiceLoader`（`MemoryRuntimeResolver`）或显式构造注入 | scope 配置、消息写入、变量读取和记忆检索 |
| runtime Memory Store | `MemoryStoreProvider` | Spring Bean，由 `MemoryStoreFactory` 按 provider name 选择 | 解密凭据、middleware 配置和 store 生命周期 |
| 图数据后端 | `GraphStore` 实现类 | `GraphStoreFactory.registerBackend(...)` | backend 名称、配置、查询/删除、embedding executor 与关闭 |
| 带过期时间的 KV 写入 | `ExpirableKVStore` | 由 KV 后端在装配时提供 | 写入与 TTL 一起生效，刷新 TTL 不创建不存在的 key |

业务检索优先使用 core 的检索层 API；只有新增底层后端时才实现 `VectorStoreProvider`。不要把检索层 `VectorStore` 与 SPI 层 `BaseVectorStore` 混为同一类型。图存储没有 `GraphStoreProvider`；它通过 `GraphStoreFactory.registerBackend(name, implementationClass)` 注册实现类，不能照搬 Provider/Factory 模式。

## RuntimeRedisClient

`com.openjiuwen.service.spec.spi.RuntimeRedisClient` 是 runtime 的公开 Redis 门面。实现至少保持：

- `get`、`set`、`setex`、`setnx`、`del`、`exists`、`expire`、`mget` 和 `scanIter` 的公开语义；
- String 与 byte[] 编码不被私自改写；
- 原子占用、TTL 和删除计数不退化；
- singleton 线程安全；
- 自建连接池由 `close()` 释放。

### RuntimeRedisClient 的结构化命令

以下方法是已有 `RuntimeRedisClient` 的扩展，不是新的 SPI：

| 方法 | 用途 | 返回值 |
| --- | --- | --- |
| `hset(key, field, value)` | 写入 Hash 字段 | 新增字段返回 `1`，覆盖已有字段返回 `0` |
| `hget(key, field)` | 读取 Hash 字段 | 字段不存在返回 `null` |
| `hdel(key, fields...)` | 删除 Hash 字段 | 删除的字段数 |
| `hgetAll(key)` | 读取整个 Hash | 字段到值的 Map；key 不存在时为空 Map |
| `sadd(key, members...)` | 向 Set 添加成员 | 新增成员数 |
| `sismember(key, member)` | 判断 Set 是否包含成员 | `true` 或 `false` |
| `srem(key, members...)` | 从 Set 删除成员 | 删除的成员数 |
| `hincrBy(key, field, delta)` | 原子递增 Hash 字段 | 递增后的值 |
| `eval(script, keys, args...)` | 执行 Lua 脚本，完成单命令无法表达的原子操作 | 脚本返回值，由调用方按约定转换 |

这些方法均提供 `default` 实现。没有实现相应命令的后端会抛出
`UnsupportedOperationException`，不能用非原子的多步操作悄悄替代。实现 `hincrBy` 时必须保证并发递增不会丢失；使用 `eval` 时应让脚本只引用同一 Redis 集群槽位中的 key。

### ExpirableKVStore

`com.openjiuwen.spi.store.ExpirableKVStore` 用于需要“写入数据并同时设置过期时间”的 KV 后端：

```java
void set(String key, Object value, Duration ttl);
void refreshTtl(List<String> keys, Duration ttl);
```

TTL 必须是正数。`set` 应保证写入和过期设置作为一个可靠操作完成，不能先写入、再无条件补 TTL；`refreshTtl` 只刷新已经存在的 key，不负责创建新 key。后端不支持这些语义时，应明确拒绝，而不是返回看似成功的结果。

默认实现满足时不要声明替换 Bean。

## 模型与外部客户端

`Model.ModelClientFactory` 是 core 模型协议的显式注册扩展。实现 `create(ModelRequestConfig, ModelClientConfig)`，并提供稳定 `providerName()` 后调用 `Model.registerFactory(...)`；也可以通过 `registerClientFactory(provider, factory)` 指定名称。注册应早于第一次模型创建，业务配置中的 `clientProvider` 与注册名保持一致。

工厂返回的 `Model.ModelClient` 实现以下调用契约：

```java
CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options);
Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options);
```

`invoke` 必须返回代表真实调用完成的异步结果；`stream` 有默认的不支持实现，提供流式能力时需覆写。
`ModelInvokeOptions` 位于 `com.openjiuwen.core.foundation.llm`；消息类型位于该包的 `schema` 子包。
继承基类时使用 `com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient`。
自定义客户端和测试 stub 都应满足上述签名。

`options.timeout` 以秒计，控制空闲等待而非整个调用的总时限。实现应明确超时、异常、取消和流结束语义，
并验证取消能否传递到真实后端；不能仅取消一个包装 Future 就宣称网络请求已停止。
自建连接池和流资源由实现及宿主负责释放，不能假设 `Model.ModelClient` 自带统一的 `close()` 回调。
模型调用示例及同步边界见 [Core API](../api/agent-core-java.md)。

`McpClientProvider` 只负责 core MCP transport。服务化宿主需要追加统一认证、TLS、代理或审计时，不必复制 transport，而是提供下列 Spring Bean 式适配接口：

- `AgentCoreMcpClientDecoratorFactory`：包装已经创建的 core `McpClient`；
- `AgentCoreRemoteClientDecoratorFactory`：包装 legacy remote client；
- `AgentCoreRemoteClientFactory`：按服务侧外部配置创建或解析 legacy remote client；
- `ExternalSvcAdapterRegistrar`：在 `Runner` 启动前把服务侧外部 adapter 写入 `RunnerConfig`。

远端工具接入使用 MCP 或标准 A2A；MCP transport 的实现义务见本节，A2A 接入步骤见 [A2A 指南](../how-to/a2a.md)。

Sandbox 的服务侧 client 工厂由现有 [Sandbox 沙箱](../how-to/sandbox.md) 说明，本页不重复一套装配步骤。

## 模型错误分类 SPI

实现 `com.openjiuwen.core.foundation.llm.classification.ModelErrorClassifier` 的
`classify(ModelErrorFacts)`，返回非空 `ModelCallClassification`，包含错误类别、可重试标记和可选延迟。
发布实现时在 `META-INF/services/com.openjiuwen.core.foundation.llm.classification.ModelErrorClassifier`
中写入实现类全限定名，并提供公共无参构造器。

自定义实现优先于内置规则；存在多个实现时当前加载器采用发现的第一个，因此应用应只安装一个明确实现。
`defaultClassifier()` 在首次解析后缓存，运行中添加服务声明不会热切换。
至少覆盖鉴权失败、限流、超时、上下文超限、流已输出后的失败和未知错误；
不能把所有错误都标为可重试，也不要把原始响应里的凭据写入诊断字段。

## 上下文处理器扩展

继承 `com.openjiuwen.core.context.processor.ContextProcessor`，实现 `saveState/loadState`，
按需要覆盖 `triggerAddMessages/triggerGetContextWindow` 与 `onAddMessages/onGetContextWindow`。
触发方法默认返回完成值 `false`；只改写处理方法不会使它自动触发。
方法返回 `CompletionStage`，处理结果使用 `SessionModelContext.ProcessResult`，窗口处理应保留有效窗口。

通过 `ContextEngine.registerProcessor(type, factory)` 注册，factory 接收配置并返回新的处理器，
再由 `ProcessorSpec` 引用同一个名称。注册是进程级行为，应在启动时完成；
有状态处理器不能在多个会话间随意共享。验证触发条件、工具调用/结果配对、压缩失败和恢复后的状态。
任务步骤见 [会话与记忆](../how-to/memory.md)。

## 外部沙箱连接器 SPI

Solution 的 `agent-core-ext-sandbox` 提供
`com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory` 与 `SandboxConnector`。
工厂声明 `sandboxType()`，`validate/baseUrl` 不得出网，`create(ConnectSpec)` 创建线程安全连接器。
同一沙箱的 Shell、文件和代码 Provider 共享连接器；`capabilities()` 只声明实际实现的可选能力。
`exec(CommandSpec)` 返回 `CompletableFuture<CommandOutput>`，非零退出码仍是正常执行结果；
连接或执行设施失败通过 `SandboxConnectorException` 或异常 Future 表达，关闭时释放持有资源。

注册用 `ExternalSandboxes.register(factory)`，或发布 ServiceLoader 描述后显式调用 `registerAll()`。
仅安装 JAR 或写 YAML 不会自动执行注册；类型仅允许 `[a-z0-9-]`、长度 1–64，不能覆盖内置 `aio/jiuwenbox`。
验证超时、取消、流终止、能力降级、路径边界及关闭。使用步骤见 [Sandbox](../how-to/sandbox.md)。

## Core Runner 服务适配 SPI

`com.openjiuwen.core.runner.drunner.server_adapter.ServerAdapterProvider` 声明 `protocol()` 和
`create(Map<String,Object>)`；ServiceLoader 发现后按协议名创建对象。
也可用 `ServerAdapterRegistry.registerServerAdapter(name, factory)` 显式注册。
传入非空配置 Map，并处理 `createServerAdapter` 返回 `null` 的失败结果；
协议对象、启动与停止由该 Core 宿主负责。使用 Spring 服务时仍采用 [AgentHandler SPI](agent-handler.md)，
不能把这条 Core 插件路径当成 Runtime 自动配置。

## Provider 注册

core Provider 都采用“稳定 `typeName` + `create(Map<String,Object>)`（或等价 create 方法）+ Factory”的形态。多数 Factory 同时支持 `ServiceLoader` 和显式 `register(...)`；选择显式注册时应在首个 Factory `create(...)` 之前完成，只注册一次。Provider 校验配置并构造资源；业务代码只依赖抽象接口，不直接 new 数据库 client。

`MemoryProvider` 的生命周期更长：`initialize(...)` 失败必须可观察；`prefetch`、`syncTurn` 和工具调用不能跨 tenant/session 串数据；`shutdown()` 和 `onSessionEnd(...)` 要幂等或明确重复调用行为。

`MemoryRuntime` 是 core Agent 使用的宿主级 Memory 契约，负责 scope 配置、消息写入、变量读取和两类记忆搜索；默认由 `MemoryRuntimeResolver` 通过 Java `ServiceLoader` 查找，必须恰好只有一个实现，部分 Rail 构造器也允许显式传入。它不同于外部 `MemoryProvider` 的生命周期接口。runtime 的 `MemoryStoreProvider` 则是 Spring Bean 式 store 工厂，通过 `providerName()` 与 `openjiuwen.service.middleware.memory.provider` 对应。三者处在不同装配层，不能互相当作别名。

`com.openjiuwen.spi.memory.HarnessMemoryRails` 通过 ServiceLoader 提供
`createMemoryRail(embeddingConfig)` 和 `createCodingMemoryRail(directory, embeddingConfig, language)`。
返回的对象为 `DeepAgentRail`；可选 Memory 模块缺失时 resolver 返回空，多个实现时失败。
需要替换整套记忆 Rail 创建逻辑时才实现该接口，普通外部记忆接入优先使用 `MemoryProvider`。

`TodoStorageProvider.typeName()` 必须稳定，`create(Map<String,Object>)` 返回一个 `TodoStorage`。
`TodoStorage.load/save/delete` 以 session ID 为键，并提供带 `TenantContext` 的重载。默认文件实现适合单实例；
多副本使用自定义或 KV 后端时，必须验证同 session 更新、租户命名空间、崩溃恢复和旧数据兼容，不能把
DeepAgent Todo 与通用业务 KV、Session 或 Checkpointer 合并成同一未定义 Map。

## MiddlewareAdapterRegistrar

`com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar` 用于把已解析的 AgentCore 中间件配置写入 `RunnerConfig`。`registerFactories()` 只注册额外 Factory，`applyToRunnerConfig(...)` 在 `Runner.start()` 前执行。它不处理业务请求，也不替代具体 Checkpointer/Memory Provider。

## 远端 Agent 目录

`com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource` 通过 Spring Bean 提供远端 Agent 目录。
`load()` 返回完整的 `RemoteCatalogSnapshot`，版本需单调且同内容保持稳定；预期的网络、协议、反序列化和后端故障
必须转换为 `RemoteCatalogLoadException`，不能返回半加载的快照或用空快照表示加载失败。
空快照表示权威目录为空，会移除已有目录条目；仲裁降级应通过合法快照内容表达。

框架在拉取和应用快照期间遇到 `RemoteCatalogLoadException` 或其他 `RuntimeException` 时，
保留上一份有效目录，记录连续失败次数，并在后续刷新周期重试；首次加载失败且没有有效目录时保持空目录。
成功刷新后连续失败次数归零。实现者仍应修复非预期异常，不能依赖框架的容错掩盖实现错误。
`close()` 释放实现所拥有的调度与连接。

使用 `agent-service-app-direct-registry` 时，应用自有的该接口 Bean 会替换默认合并目录源；普通注册中心接入只需
[配置动态发现](../how-to/a2a.md#runtime-动态目录与实例注册)，无需自行实现。

## 专属契约测试

除 [通用矩阵](contract-testing.md) 外，覆盖：

- 同 key/session 的并发写、不同 tenant 的隔离；
- TTL 边界、过期读取、重启恢复和旧数据格式；
- 后端部分失败、网络闪断、重试与幂等；
- 大对象/批量/向量维度边界；
- 初始化失败、重复关闭、连接池和流资源释放。

## 分层红线

- 不用 Redis client 替代 `AgentHandler` 或 A2A Task 语义；
- 不把 Session、Checkpointer、Task 和长期 Memory 压成同一个未定义 Map；
- 不在 `agent/` 语义层依赖 Redis/数据库 SDK；
- 不让后端 DTO、连接或凭据越过 adapter 边界。

## API 锚点

- `com.openjiuwen.service.spec.spi.RuntimeRedisClient`
- `com.openjiuwen.spi.store.ExpirableKVStore`
- `com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar`
- `com.openjiuwen.core.foundation.llm.Model.ModelClientFactory`
- `com.openjiuwen.core.foundation.tool.mcp.McpClientProvider`
- `com.openjiuwen.core.foundation.tool.mcp.McpClientFactory`
- `com.openjiuwen.service.adapters.agentcore.external.AgentCoreMcpClientDecoratorFactory`
- `com.openjiuwen.service.adapters.agentcore.external.AgentCoreRemoteClientDecoratorFactory`
- `com.openjiuwen.service.adapters.agentcore.external.AgentCoreRemoteClientFactory`
- `com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar`
- `com.openjiuwen.spi.store.KVStoreProvider`
- `com.openjiuwen.spi.store.KVStoreFactory`
- `com.openjiuwen.spi.store.object.ObjectStorageProvider`
- `com.openjiuwen.spi.store.object.ObjectStorageFactory`
- `com.openjiuwen.spi.store.vector.VectorStoreProvider`
- `com.openjiuwen.spi.store.vector.VectorStoreFactory`
- `com.openjiuwen.core.session.store.SessionStoreProvider`
- `com.openjiuwen.core.session.store.SessionStoreFactory`
- `com.openjiuwen.core.session.checkpointer.CheckpointerProvider`
- `com.openjiuwen.core.session.checkpointer.CheckpointerFactory`
- `com.openjiuwen.core.multitenant.workspace.WorkspaceStoreProvider`
- `com.openjiuwen.core.multitenant.workspace.WorkspaceStoreFactory`
- `com.openjiuwen.harness.tools.TodoStorage`
- `com.openjiuwen.harness.tools.TodoStorageProvider`
- `com.openjiuwen.harness.tools.TodoStorageFactory`
- `com.openjiuwen.core.memory.external.MemoryProvider`
- `com.openjiuwen.spi.memory.MemoryRuntime`
- `com.openjiuwen.spi.memory.MemoryRuntimeResolver`
- `com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreProvider`
- `com.openjiuwen.core.foundation.store.graph.GraphStore`
- `com.openjiuwen.core.foundation.store.graph.GraphStoreFactory`

## See also

- [检索与存储](../how-to/storage.md)
- [会话与长期记忆](../how-to/memory.md)
- [中间件配置](../how-to/middleware.md)
- [契约测试](contract-testing.md)
