---
title: 基础设施与状态高级扩展点
description: Session、State、Cache、Remote、Callback、Bus、Admission 与 Trajectory 端口的适用范围和二开前置判断
audience: both
status: verified
---

# 基础设施与状态高级扩展点

本页说明 Core 的模型、日志、存储和沙箱扩展，以及 Runtime 的状态、安全与观测端口。
先选与需求对应的层：只想改变模型或向量后端时使用 Core 的注册入口；需要改变服务协议状态、出站认证或共享资源时使用 Runtime 的端口。替换前确认版本、装配位置和失败语义。

先执行 [SPI 二次开发七步法](../quick-start/extend-openjiuwen.md)，尤其要确认公开 wiring 是否真的提供注入入口。源码里出现 `Protocol` 但没有公开组合根或 factory 参数时，不应把它写成稳定用户 SPI。

## Core 模型客户端

继承 `openjiuwen.core.foundation.llm.model_clients.BaseModelClient`，实现异步 `invoke`、
流式 `stream` 以及基类要求的图像、语音、视频生成方法。未支持的模态应明确拒绝，不能返回假成功。
构造器接收 `model_config` 与 `model_client_config`；返回消息、工具调用、用量与流结束行为要符合 Core schema。

用 `openjiuwen.core.common.clients.get_client_registry().register_client("acme", client_type="llm")`
作为工厂函数装饰器登记，模型配置的 `client_provider` 使用同一名称；自定义客户端类也可继承
`BaseModelClient` 并设置 `__client_name__` / `__client_type__`，由基类机制自动注册。选择一种明确的
装配方式，并在首次创建模型前完成。
内置 provider 有直接构造路径，注册同名类不能可靠地覆盖它，应使用独立名称。

模型调用使用 Python 的关键字参数。验收至少覆盖异步完成、工具调用消息、流中途失败、取消、超时和连接关闭。

## Core 存储与检查点

| 要替换的能力 | 公开入口 | 实现义务 |
| --- | --- | --- |
| 向量存储 | `foundation.store.BaseVectorStore`，`register_vector_store(name, factory)` | 集合 schema、维度、写入/删除、过滤与检索结果；factory 接收后端配置关键字参数 |
| KV、消息、数据库、对象存储 | 对应 `BaseKVStore`、`BaseMessageStore`、`BaseDbStore`、`BaseObjectStorageClient` | 实现抽象方法并交给使用方公开构造器；没有通用的自动发现开关 |
| 图存储 | `foundation.store.graph.base.GraphStoreFactory.register_backend(name, backend, force=False)` | 实现 `GraphStore`，保持图对象、查询与资源生命周期语义 |
| 执行检查点 | `session.checkpointer.checkpointer.CheckpointerProvider` / `CheckpointerFactory` | `async create(conf)` 返回 `Checkpointer`；支持 Agent/Workflow/Team 对应执行前后、中断、恢复与会话释放 |

表中相对模块以 `openjiuwen.core` 为前缀，完整类型入口见 [Core API](../api/agent-core-python.md)。
向量后端也可通过 `openjiuwen.vector_stores` entry point 发布插件，解析顺序是内置名称、显式注册、已安装插件。
找不到后端或插件加载/构造失败时，`create_vector_store` 可返回 `None`，调用方必须处理；
显式注册 factory 抛出的异常则直接传播。注册不支持并发修改，应在服务启动前完成。

检查点 Provider 使用 `@CheckpointerFactory.register("acme")` 注册，注册时无参实例化 Provider。
`await CheckpointerFactory.create(CheckpointerConfig(type="acme", conf=...))` 创建实例后，
通过 `set_default_checkpointer` 或 `set_checkpointer(store_type, instance)` 安装。
这是进程级配置，不能在请求里反复切换默认实例。Runtime TaskStore 不会替代 Core checkpoint，恢复验收要同时覆盖两层。

## Core 日志与结构化事件

`LoggerProtocol` 定义日志级别方法、通用 `log`、级别设置、handler/filter 管理、底层 logger 与配置更新。
自定义实现通过 `LogManager.register_logger(log_type, instance)` 替换指定类别；仅有 `info/debug` 成员通过注册检查，
不代表其余协议方法已经实现。应对实际使用的完整协议做测试。

`set_default_logger_class` 是默认构造类入口，但显式的 `default`/`loguru` 后端选择会覆盖构造类选择；
需要确定地替换某类别时优先注册实例。配置应先于实例注册完成，`configure_log` / `configure_log_config`
会重置日志管理器并关闭已有 logger。多线程宿主应自己保证配置和注册的同步，不能在并发请求中重置全局日志。

`openjiuwen.core.common.logging.events.register_event_class(event_type, event_class)`
允许注册自定义结构化事件；用 `create_log_event` 创建，按 `validate_event` 与
`sanitize_event_for_logging` 处理字段。脱敏辅助函数不等于任意业务字段都已脱敏，扩展者仍负责敏感数据边界。
任务步骤见 [可观测性](../how-to/observability.md)。

## Core 系统操作与沙箱

`openjiuwen.core.sys_operation.registry.OperationRegistry.register` 接收操作类、名称、运行模式与描述，
可替换对应模式下的文件/Shell/代码操作。通过 `SysOperationCard` 和 Runner 资源管理器选择操作实例。

`SandboxRegistry.register_launcher(name, launcher_cls)` 注册无参构造的 launcher；
`register_provider(sandbox_type, operation_type, provider_cls)` 注册按 `endpoint`、`config` 构造的操作 provider。
`SandboxLauncher.launch(config, timeout_seconds, isolation_key=None)` 返回 `LaunchedSandbox`，
`pause/resume/delete` 按 `sandbox_id` 操作既有环境。基类除 launch 外提供缺省实现，
因此注册成功不能证明某后端支持暂停或恢复；要以实际后端验证隔离、超时、取消与资源清理。

## Core 上下文与检索扩展

`openjiuwen.core.context_engine.ContextProcessor` 可干预新增消息和生成模型窗口。
对应的 `trigger_add_messages` / `trigger_get_context_window` 默认返回 `False`，
仅覆盖 `on_*` 不会使处理器自动执行。触发后分别返回 `(event, messages)` 或 `(event, window)`，
不能用 `None` 代替窗口。有状态实现提供 `save_state/load_state`，并验证恢复后仍保持工具调用配对。
通过 `ContextEngine.register_processor` 注册，再在配置中引用处理器类型，不能只定义类而没有装配。

检索扩展以 `openjiuwen.core.retrieval` 导出的 `Chunker`、`Extractor`、`Indexer`、
`Embedding`、`Retriever`、`Reranker` 为边界；`Parser` 从
`openjiuwen.core.retrieval.indexing.processor.parser.base` 导入。`SimpleKnowledgeBase` 构造器接收
`parser/chunker/extractor/index_manager/embed_model/retriever/vector_store` 等实现；
其中 `chunker` 与 `index_manager` 是写入文档所必需的能力，缺少时 `add_documents` 会报错。
不要把抽象类的存在写成后端已自动连接。结果应保持文档 ID、片段内容、来源和分数的含义，
更换后端时验证维度、过滤、批量失败以及删除后的索引一致性。
任务步骤见 [会话状态、记忆与缓存](../how-to/state-and-cache.md)。

## Core Rail 与直接回调

`AgentRail` 是可由用户继承的扩展基类，通过 `await agent.register_rail(rail)` 注册，
通过 `await agent.unregister_rail(rail)` 解除。`init/uninit` 是同步生命周期方法，
推理钩子接收 `AgentCallbackContext`，按事件检查 `ctx.inputs` 的具体类型后修改其字段。
不要把 Java 的 `CompletionStage`、强制收尾对象或中断回复结构直接套到 Python。

只需一个事件时，可用 `BaseAgent.register_callback(event, callback, priority)` 注册直接回调；
需要多个钩子与共同状态时用 Rail。优先级越大越先执行，多个改写者必须验证顺序。
有状态 Rail 应随 Agent 实例隔离，并明确关闭和恢复责任；回调异步并不意味着允许阻塞事件循环。
任务循环、消息及 steering 钩子只有对应执行路径才触发，完整清单和装配例子见 [Rails](../how-to/rails.md)。

## 外部记忆与评估优化

`openjiuwen.core.memory.external.provider.MemoryProvider` 负责可用性、初始化、工具 schema、
工具调用、记忆预取、回合同步及关闭。通过 `ExternalMemoryRail(provider=...)` 注入 DeepAgent，
由宿主明确 Provider 生命周期。验证用户/作用域隔离、重复同步、失败和关闭；不能把方法缺省空实现当作已经持久化。

`openjiuwen.agent_evolving.Metric` 定义评分规则，`BaseEvaluator` 定义样本评估；
`MetricEvaluator` 组合指标。评估返回值须保留预测、标签、得分和可诊断的失败信息。
`BaseEvaluator.evaluate` 是同步方法，批量评估可能并发调用，实现者要保证线程安全。

需要改变更新策略时实现 `Updater`：`bind` 返回实际绑定的可优化对象数量，
按 `requires_forward_data` 声明数据需求，异步更新并实现需要的 `get_state/load_state`。
使用 `BaseOptimizer` 时由 `SingleDimUpdater/MultiDimUpdater` 驱动。
当前 `SingleDimUpdater` 的状态保存为空，不能声称所有底层优化器都支持断点恢复。
验收步骤见 [验证与评估](../how-to/verification.md)。

## 能力指纹与图组合

`openjiuwen.symphony.CapabilityProvider` 提供能力描述和来源快照，
通过 `FingerprintService(capability_provider=..., artifact_root=...)` 注入。
需要一致快照时实现 `AtomicCapabilityProvider.inventory_snapshot`，一次返回来源与能力清单。
不能把不同时刻读取的来源版本和内容标成同一快照。

`SymphonyLLM` 经 FingerprintService 的 `llm` 参数注入，需按协议处理消息、超时和采样参数，返回文本或带 `content/parser_content` 的消息对象；Core `Model` 可以满足这套接口。图规划和执行反馈仍需实际接线，
只生成指纹不能证明已经可以自动执行全部能力，见 [DeepAgent 指南](../how-to/deepagent.md)。

## DeepAgent 构造 Provider

`openjiuwen.harness.schema.deep_agent_spec` 提供三种显式注册：

| 注册方法 | factory 输入 | factory 输出 |
| --- | --- | --- |
| `register_tool_provider(name, factory)` | `(params, context)` | 一个 Tool 或 Tool 列表 |
| `register_rail_provider(name, factory)` | `(params, context)` | 一个 Rail 或 Rail 列表 |
| `register_subagent_provider(name, factory)` | `(factory_kwargs, context)` | 一个 SubAgentConfig 或其列表 |

`context` 是 `BuildContext`，传入语言、工作区及宿主提供的运行期对象。
Provider 负责检查自己的参数，按每次构造创建可变实例；共享连接的所有者和关闭责任由宿主约定。
同名注册会替换已有项，使用业务命名空间，并在服务启动前完成注册。
未知 Tool 类型会报错，未知 Rail 当前会告警跳过；未命中注册表的子 Agent `factory_name`
会保留到 `SubAgentConfig`，由后续构造路径解析，不能把返回配置对象视为工厂已经可用。
验收必须检查最终能力清单并实际构造子 Agent。
`BuildContext.derive` 是浅拷贝，不代表 `extras` 内的对象已经按 Agent 隔离。

`openjiuwen.harness.manifest` 提供元素描述、`harness_element` 和目录注册功能，
用于把元素交给上述构造机制；描述信息本身不构成通用 YAML 加载器。
示例与模板/插件的生命周期见 [DeepAgent 指南](../how-to/deepagent.md)。

## Harness 执行后端与宿主服务

`openjiuwen.harness_protocol.HarnessProvider` 的 `create(config)` 返回未启动的 `HarnessProtocol`，
`card` 声明身份和可用能力。用 `openjiuwen.harness_providers.factory.register_harness_provider(name, factory)`
注册零参 Provider 工厂，或通过 `openjiuwen.harness_providers` entry point 发布；不能覆盖内置名称。

`HarnessProtocol` 实现者负责并发命令下的状态转换、输入与 turn ID 的关联、有限事件缓冲、取消和关闭。
`events` 与 `turn_events` 只允许一个活动消费者；后一入口按顺序读取下一轮，不能用 turn ID 随意跳过其他轮。
`stop` 必须幂等，取消所有未完成交互并关闭观察流。
不支持的暂停、恢复或模型选择应明确拒绝，不能声明 capability 后返回空成功。

| 可选宿主协议 | 装配与义务 |
| --- | --- |
| `HarnessInteractionHandler` | 经 `HarnessContext.interactions` 注入；`handle` 返回匹配请求类型及 request ID 的响应，`cancel` 幂等释放等待中的交互 |
| `HarnessCheckpointSink` | 经 `HarnessContext.checkpoint_sink` 注入；持久化带版本的后端快照，按协议处理重复和冲突，不复用 Runtime TaskStore 的快照结构 |
| `ToolGateway` | 经 `HarnessContext.tools` 注入；`definitions` 只暴露允许使用的工具，`invoke` 执行权限校验并返回 `ToolExecutionResult` |
| `HarnessHookDispatcher` | 经 `HarnessContext.hooks` 注入；按提示、工具和停止阶段返回协议结果，不能混用 Core AgentRail 的回调类型 |
| `ModelConfigProvider` | Provider 可选实现；把 `ModelChoice` 转成该后端配置，拒绝不支持的端点、回退或推理设置 |
| `HarnessModelControl` | Harness 可选实现；`list_models/set_model` 受 card capability 约束，运行中的一轮保留原模型，新设置作用于后续轮次 |

便捷的 `build_harness_context` 不透传所有宿主服务参数；需要工具网关和 hooks 时使用公开
`HarnessContext` 的对应字段构造上下文。各后端支持的宿主能力不同，应在启动时验证双方声明。
这层扩展不自动成为 Runtime 服务适配器，服务化仍需 `AgentHandler` 的输入、流和生命周期转换。

## Runtime 扩展点地图

| 端口族 | 装配入口与可替换边界 | 先确认的语义 | 任务指南 |
|---|---|---|---|
| `SessionRequestStore` / `RuntimeRedisClient` | 宿主通过组合根传入会话或 Redis 实现 | 会话、Task 与进程内运行句柄不能混为一层 | [Task 状态与缓存](../how-to/state-and-cache.md) |
| `StateStorePort` / `JsonCachePort` | runtime 内部构造；替换通常要自建整条 TaskStore 链，再以 `create_a2a_app(task_store=...)` 传入 | TTL、键和值序列化；不是组合根的直接端口参数 | [中间件配置](../how-to/middleware.md) |
| `DbHandlerPort` | 仅高级 wiring 的 `build_a2a_task_store(..., db_handler_factory=...)` 可注入；`build_a2a_stores_with_init` 当前不透传该参数 | 数据库状态档的连接、迁移、事务与失败恢复 | [中间件配置](../how-to/middleware.md) |
| `RemoteAgentCaller` / `RemoteAgentCardResolver` / `RemoteBatchRunner` | 远端卡片、调用、恢复流和批次的可替换协作端口 | 超时预算、深度、取消、部分失败和结果投影 | [Versatile 对接](../how-to/versatile-agent.md) |
| `CallbackBackfiller` | 异步回灌端口；`CallbackSink` 由 `ServeOrchestrator` 实现，不是宿主替换目标 | 接收与投递方向、重试、去重和顺序 | [基础设施与协议 API](../api/agent-runtime-python.md) |
| `BusDeliveryPort` / `BusResponsePublisher` | 事件消费、确认、发布和投影的可替换端口 | 至少一次投递、幂等、显式确认和失败重试 | [总线事件](../how-to/bus-events.md) |
| `TaskAdmissionGate` / `ActiveTaskQuery` / `ActiveTaskTracker` | 由 concurrency wiring 构造并注入入口 | 准入原子性、租户/实例作用域、释放槽位和降级 | [生产就绪](../how-to/production-readiness.md) |
| `TrajectoryStore` 等轨迹端口 | 由 trajectory wiring 装配，双入口需要共享 | 故障隔离、队列背压、租户隔离、TTL 和脱敏 | [可观测性](../how-to/observability.md) |

## Redis 客户端实现

实现 `agent_runtime.ports.cache.RuntimeRedisClient`，通过
`build_a2a_stores_with_init(sources, store=...)` 注入，或在已安装包中声明：

```toml
[project.entry-points."openjiuwen.agent_runtime.redis_client"]
acme_redis = "acme_extensions.redis:RedisClient"
```

该组合入口要求配置中存在 `middleware` 段。采用顺序为显式 `store`、发现的插件、按配置创建的实现；
插件按名称、同名按来源排序取第一项，并对多个实现告警。这里不读取
`extensions.redis_client.impl`，部署时应只安装一个目标实现。插件必须产生实例，不能返回空值或函数。

- 必需方法为 `get/set/setex/setnx/delete/delete_if_equals/exists/write_externally_governed/mget/scan/aclose`。
  `get` 返回 `bytes | None`，`mget` 返回对应值列表；连接故障不能伪装成键不存在。`scan` 返回键的异步迭代器。
- `setnx` 的写入与 TTL、`delete_if_equals` 的比较与删除必须各自原子完成。
  `write_externally_governed` 仅供注入 Core 的受外部治理存储使用，不能代替一般带 TTL 的写入。
- 九个结构化命令为可选默认方法；显式继承此 Protocol 可获得抛出 `NotImplementedError` 的默认体。
  未继承且缺少方法时，直接调用会得到 `AttributeError`。
- `hset/sadd/hincrby` 的修改与键级 TTL 必须在同一原子单元完成，TTL 必须为正。
  大批量 Set 操作可以分批，不能承诺整个调用原子。`hincrby` 与 `eval` 不自动重试。
- `eval` 只能操作单 key，脚本负责过期策略；不支持原子语义时明确失败。
- 注入或发现的客户端不再包装默认重试层，实现者负责超时、重试和连接释放；
  正常停机由宿主调用 `aclose()`。装配失败时，框架回收自行创建或发现的客户端，显式注入的由宿主回收。

## 远端事件与回调续跑

实现 `agent_runtime.ports.remote.RemoteAgentCaller` 时，`call(..., event_rail=...)` 接收可选的
`RemoteEventProjector`，通过 `observe_remote_task`、`project_artifact`、`observe_status` 投影事件，
遵守去重与终态保护；不能把远端业务 Artifact 当作用户补充输入。

自定义批次执行器可实现 `agent_runtime.ports.callback.ContinuationSource`，
通过 `attach_continuation(continuation)` 接受宿主提供的异步续跑函数；传入 `None` 表示摘除。
函数接收父 task ID 与批次 ID，只调度续跑，不等待整轮 Agent 完成。
标准 A2A 装配会尝试接入该能力；启用按认证属主分区的 TaskStore 时，宿主需确保续跑使用可读取父任务的可信上下文。
自动装配不会为任意自定义实现保留提前挂接的续跑函数，应显式验证最终挂接对象和取消关闭行为。

## 总线准入与投影存储

`agent_runtime.ports.bus.AdmissionStore` 和 `ProjectionStore` 经
`build_bus_consumer` 的 `admission`、`projections` 参数注入，需与状态投影器共享同一组实例。
它们不拥有 A2A Task 状态机，也不是自动发现的 entry point 插件。

| 接口 | 实现义务 |
| --- | --- |
| `AdmissionStore.reserve(...)` | 按「租户 + 幂等键」原子预留，返回 `(AdmissionOutcome, AdmissionRecord)`：新建、同摘要复用或不同摘要冲突；冲突是正常结果，不抛异常 |
| `AdmissionStore.admit(...)` / `reject(...)` | 受理时可校正标准入口实际创建的 `task_id`；拒绝只表示准入前的确定性拒绝，不能将已受理记录退回拒绝 |
| `get` / `find_by_task_id` / `list_records` | 按租户限定读取，列表遵守 `limit`；任务反查不得先跨租户读取再过滤 |
| `ProjectionStore.append(...)` | 按「租户 + 事件标识」原子写入待发布记录；重复返回 `False`，保留原记录 |
| `is_published` / `mark_published` / `pending` | 仅在发布成功后标记；返回指定租户按发生时刻升序的未发布记录，遵守 `limit` |

需要重启恢复时，准入记录与未发布投影必须持久化；发布后标记前崩溃仍可能导致重投，下游也需要幂等。
宿主提供的 `TaskStateProjecting` 负责记住任务租户、观察状态、投影当前状态及按租户修复，
通过 `projector` 注入；它观察 Task，不回写其状态机。
完整装配见[总线事件指南](../how-to/bus-events.md)。

## 扩展发现：名称与导入路径各放在哪里

Runtime 从已安装包的 `openjiuwen.agent_runtime.<扩展点名>` entry point 分组发现实现。
例如提供响应元数据时，在实现包的 `pyproject.toml` 中声明：

```toml
[project.entry-points."openjiuwen.agent_runtime.response_metadata_provider"]
acme_metadata = "acme_extensions.metadata:MetadataProvider"
```

安装该包后，在服务配置中选择名称：

```yaml
openjiuwen:
  service:
    extensions:
      response_metadata_provider:
        impl: acme_metadata
```

`MetadataProvider` 是应用自己实现的类。加载器会无参实例化类；若 entry point 指向函数或已有对象，
则原样返回，不会替宿主调用一个所谓 factory 函数。需要构造参数的实现可在宿主中直接创建，再传给支持它的应用工厂。

配置未写 `impl` 时，`resolve_extension` 返回 `None`，由调用方选择默认行为；指定名称却未安装会失败。
只有实际消费该扩展点的工厂/wiring 才会装配它，任意添加一个配置段不会创建新能力。
手动使用 `ExtensionRegistry.resolve` 而不指定名称时，发现器按优先级数值从小到大选择，同优先级按名称排序；
它与上面的配置缺省规则不同。

## 出站认证、TLS 与凭据解密

| 接口 | 装配入口 | 实现义务 |
| --- | --- | --- |
| `ports.external_auth.ExternalAuthenticator` | `OutboundSecurity(authenticator=...)` | `authenticate(target)` 同步或异步返回 `AuthMaterial`；按目标获取凭据，不将上一目标的认证材料复用到其他目标 |
| `ports.outbound_security.CredentialDecryptor` | `OutboundSecurity(decryptor=...)`；缓存/数据库 wiring 的解密器入口 | `decrypt(ciphertext, *, scene="")` 返回明文；按场景选择密钥，错误和日志不暴露凭据 |
| `ports.outbound_security.TlsSettings` / `GlobalTlsSettings` | 端点 `tls` 配置及 `security.tls` | 数据配置类型；不是需要继承的 SPI |

完整模块前缀为 `agent_runtime`。`OutboundSecurity` 位于
`agent_runtime.adapters.outbound.security.outbound_security`，接收全局 TLS、认证器和解密器，
再由宿主传入远端 wiring 或多实例应用的 `security` 参数。配置目标 TLS 却没有传安全组件时，装配会失败。

`ExternalTargetRef` 携带 `adapter_type`、`target_id`、`url`、`credential_scene`。
`AuthMaterial(headers=..., query_params=..., extensions=...)` 对映射做只读快照，
`extensions` 不发送到远端；返回 `None` 或空认证材料表示匿名调用。需要拒绝调用时应报告认证失败，不能用空材料代替。
材料对象的文本表示会掩码，但自行遍历字段仍可能泄漏密钥。

配置选择的解密器在 `openjiuwen.agent_runtime.credential_decryptor` 分组声明，
由 `credential.decryptor` 选择名称；留空采用透传实现，不代表密文已被解密。
入站身份认证、授权、管理路由保护仍由宿主 Web/网关层负责，出站 SPI 不会替宿主建立入站安全策略。

## 工具护栏审计

`agent_runtime.ports.guardrail.GuardrailAuditSink` 的 `async write(record)`
接收已补齐运行身份的 `RuntimeGuardrailAuditRecord`。单实例应用工厂的
`guardrail_audit_sink` 参数优先于 `extensions.guardrail_audit_sink.impl`，后者使用同名 entry point 分组。
Runtime 负责消费者任务与失败隔离，Sink 只写入目标后端；写入失败不会撤销已作出的工具决策。

较低层的 `GuardrailAuditListener.on_decision(decision)` 是同步通知，调用位于护栏执行路径，
不能阻塞；它不等同于审计持久化已成功。工具策略配置和确认流程见 [Rail 指南](../how-to/rails.md)。

## 共享生命周期与响应元数据

`SharedLifecycle` 经 `create_hosted_a2a_app(shared_lifecycles=...)` 注入，负责多个实例共享资源的
校验与启停，签名和关闭预算见 [生命周期指南](../how-to/lifecycle.md)。它不参与每一轮推理。

响应元数据扩展位于 `agent_runtime.adapters.outbound.agentcore.response_metadata`：

| 协议 | 调用时机 | 责任 |
| --- | --- | --- |
| `ResponseMetadataProvider.response_metadata(session, request)` | 成功收尾时 | 轻量、只读地返回本次请求的映射，不返回凭据或跨请求可变状态 |
| `ResponseMetadataSessionHook.on_session_ready(session, request)` | 创建会话后、Runner 执行前 | 可选；设置本次执行需要的上下文，抛错会使请求失败 |
| `ResponseMetadataRequestDone.on_request_done(session, request)` | 已调用准备钩子的请求进入 finally 时 | 可选；恢复上下文，清理失败只记录日志，不覆盖原执行结果 |

这些方法可同步或异步实现。装配示例和入口见 [Runtime API](../api/agent-runtime-python.md)。
元数据通过内部收尾帧交给协议层投影，不能把它当成第五种对外 `QueryChunk.type`。
实现上下文关联时带上请求标识并在读取时核对，避免仅依赖异步生成器最终回收来清除上一次请求的数据。

## 三层状态边界

| 状态 | 可见性 | 是否可以外置 |
|---|---|---|
| Task 状态、终态和 Artifact | 协议可见 | 多副本或重启恢复时必须外置 |
| 会话请求和续接关联 | 宿主内部 | 跨副本续接时外置 |
| 在途流、取消事件和连接句柄 | 进程内运行态 | 不可直接外置 |

新的 Store 或 Cache 实现不能用一个通用字典抹平这三层语义。读状态不得触发业务执行，终态只能单向推进一次。

## 二开前置清单

1. 明确数据所有者、主键、租户和会话隔离。
2. 定义超时、重试、幂等、顺序、重复和部分失败语义。
3. 定义 `start`、就绪、排水和 `stop` 期间的行为。
4. 说明单进程、多副本和重启恢复分别能保证什么。
5. 对真实后端执行故障注入，不能只用内存替身证明生产可用。
6. `StateStorePort`、`JsonCachePort` 等内部端口不是组合根直接接收；替换前先确认工厂是否提供注入参数。`CallbackSink` 由 `ServeOrchestrator` 实现，不是普通替换目标；`DbHandlerPort` 的唯一注入面不在便捷的 A2A store 工厂上。
7. 不把数据库、消息总线或 HTTP 客户端对象带入 domain 和 application。

## API 锚点

- `agent_runtime.ports.session` / `state_store`
- `agent_runtime.ports.cache` / `json_cache`
- `agent_runtime.ports.remote` / `remote_batch`
- `agent_runtime.ports.callback`
- `agent_runtime.ports.bus`
- `agent_runtime.ports.task_admission` / `trajectory`
- `agent_runtime.bootstrap.cache_wiring` / `state_store_wiring` / `remote_wiring` / `bus_wiring`
- `agent_runtime.bootstrap.concurrency_wiring` / `trajectory`

## See also

- [SPI 二开总览](overview.md)
- [SPI 二次开发七步法](../quick-start/extend-openjiuwen.md)
- [通用契约测试矩阵](contract-testing.md)
- [agent-runtime API](../api/agent-runtime-python.md)
- [runtime 扩展 API](../api/runtime-ext.md)
- [生命周期指南](../how-to/lifecycle.md)
