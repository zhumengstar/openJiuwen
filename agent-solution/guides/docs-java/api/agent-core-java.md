---
title: agent-core-java 接口文档
description: ReActAgent / WorkflowAgent / DeepAgent / Workflow 组件的用户接口（自包含参考）
audience: ai-coding
---

# agent-core-java 接口文档

agent-core-java 是框架的**核心 SDK**（`com.openjiuwen.core.*`，纯 Java、不依赖 Spring），
提供三类 agent 与 workflow 编排原语。Spring 托管由 runtime 层负责（见
[agent-runtime-java 文档](agent-runtime-java.md)）。

## 包结构速查

| 包 | 关键类 | 用途 |
| --- | --- | --- |
| `core.singleagent` | `agents.ReActAgent`、`agents.ReActAgentConfig`、`schema.AgentCard` | ReAct 单 agent（reason+act 循环） |
| `core.application.workflow` | `WorkflowAgent`、`schema.WorkflowAgentConfig` | 多 workflow 容器 agent（单 workflow 模式无意图 LLM） |
| `core.workflow` | `Workflow`、`WorkflowCard`、`component.*` | 命令式 DAG：`Start`、`End`、`llm.LLMComponent`、`llm.QuestionerComponent`、`tool.ToolComponent`、`BranchComponent` |
| `core.foundation.llm.schema` | `ModelClientConfig`、`ModelRequestConfig`、`SystemMessage`、`UserMessage` | LLM 接入与消息 |
| `core.common.logging` / `core.session.tracer` | `LoggerProtocol`、`LogManager`、Trace 扩展 handler | 日志实现、结构化事件和 Agent/Workflow Trace 扩展 |
| `core.foundation.tool` | `Tool`、`ToolCard`、`function.LocalFunction` | 工具 SPI |
| `core.foundation.tool.mcp` | `McpClient`、`McpClientFactory`、`McpServerConfig` | MCP Server 连接、工具发现和调用 |
| `core.foundation.tool.service_api` | `RestfulApi`、`RestfulApiCard`、`ApiParamMapper` | 固定 HTTP API 的 Tool 封装 |
| `core.session` / `core.session.checkpointer` | `AgentSessionApi`、`AgentSession`、`Checkpointer`、`InMemoryCheckpointer`、`PersistenceCheckpointer` | 会话接口、具体实现和恢复状态 |
| `com.openjiuwen.memory` / `core.memory.external` | `LongTermMemory`、`MemoryProvider` | 长期记忆实现位于独立 memory 构件；外部记忆接入契约在 core |
| `core.sysop.sandbox` | `SandboxClient` | 受限远程文件、Shell 或代码执行客户端 |
| `core.retrieval` / `com.openjiuwen.retrieval` / `spi.store` | `VectorStore`、`KnowledgeBase`、`*StoreProvider`、`*StoreFactory` | core 存储抽象，以及独立 retrieval 构件中的知识库与检索实现 |
| `harness.deep_agent` / `harness.subagents` | `DeepAgent`、`DeepAgentConfig`、`SubAgentConfig` | 长任务、工作区和子 Agent |
| `harness.schema.config` | `ModelConfigEntry` | DeepAgent 的多模型配置项 |
| `harness.harness_config` | `HarnessConfig`、`HarnessConfigLoader`、`HarnessConfigBuilder`、`HarnessConfigRegistry` | 用独立 YAML 显式构造和发现 DeepAgent 配置 |
| `harness.tools` | `TodoStorage`、`TodoStorageProvider`、`TodoStorageFactory` | DeepAgent 任务清单持久化 SPI |
| `agentteams` | `TeamAgent`、`TeamFactory`、团队 schema | 高级多智能体团队运行时 |
| `com.openjiuwen.auto_harness` | `AutoHarnessOrchestrator`、`AutoHarnessSchema.AutoHarnessConfig` | 面向代码优化流水线的高级专用编排 |
| `core.foundation.store.graph` | `GraphStore`、`GraphConfig`、`GraphStoreFactory` | 图数据后端与查询；后端以类注册，不是 Provider 接口 |

## ReActAgent 最小用法

```java
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.util.List;
import java.util.Map;

AgentCard card = AgentCard.builder()
        .id("my-agent").name("my-agent")
        .description("一句话说明 agent 职责")
        .build();
ReActAgent agent = new ReActAgent(card);

ReActAgentConfig config = ReActAgentConfig.builder()
        .promptTemplate(List.of(Map.of("role", "system", "content", "你是……")))
        .maxIterations(12)
        .build()
        .configureModelClient("OpenAI", apiKey, apiBase, modelName, true);
ModelRequestConfig modelConfig = config.getModelConfigObj();
modelConfig.setTemperature(0.0);
modelConfig.setMaxTokens(1024);
agent.configure(config);
```

要点：

- `configureModelClient(clientProvider, apiKey, apiBase, modelName, sslVerify)`
  链式挂在 builder 产物上；工具经 `remote-agents` 配置注入（远端）或 rail/tool 注册
  （本地，见 [Tool 指南](../how-to/tools.md)）。
- **provider 优先用 canonical 值 `OpenAI`**（OpenAI 及兼容端点，文档示例一律取它）。
  当前发布构件内置注册的 provider：`OpenAI` / `OpenRouter` / `SiliconFlow` / `DashScope` /
  `InferenceAffinity`（别名 `inference_affinity`）；匹配不区分大小写，但仍统一用
  canonical 拼写，不依赖大小写回退。**DeepSeek 等 OpenAI 兼容服务没有内置
  provider**——用 `"OpenAI"` + `apiBase`（如 `https://api.deepseek.com`）+ 对应
  modelName 接入；自定义协议经模型客户端注册机制显式扩展（锚点见下）。
- `ModelRequestConfig`（`getModelConfigObj()` 取得）字段全集：`modelName`、
  `temperature`（默认 0.95）、`topP`（默认 0.1）、`maxTokens`、`user`、`seed`、
  `stop`、`extraFields`（`Map<String, Object>`——厂商特定参数一律经它传递）。
- `ToolCard.inputParams` 为 `Map<String, Object>` 原样透传，框架不校验——Schema
  方言取决于目标 LLM：`type` / `properties` / `required` 三件套普遍可用，
  高级关键字（`enum` / `oneOf` / `$ref`）按模型侧支持情况使用。

## WorkflowAgent 最小用法

完整展开见 [WorkflowAgent 本地编排指南](../how-to/workflow-agent.md)，核心三行：

```java
WorkflowAgent agent = new WorkflowAgent(
        WorkflowAgentConfig.builder().id("pipeline").description("...").build());
agent.addWorkflows(List.of(workflow));            // 单 workflow 模式：请求直达 DAG
// 托管：new JiuwenCoreAgentHandler(agent) 注册为 Spring Bean
```

## Runner 与 ResourceMgr：注册与按 ID 解析

core 的运行时持有全局 `ResourceMgr`——「配置驱动装配」与「按 ID 取回 agent」
都建立在它之上：

```java
import com.openjiuwen.core.runner.Runner;

// 注册（应用启动早期完成，保证先于服务流量）
var registration = Runner.resourceMgr().addAgent(card, () -> agent, null);
if (registration.isError()) {
    Object error = registration.getError();
    throw new IllegalStateException("Agent registration failed: " + error,
            error instanceof Throwable cause ? cause : null);
}
```

- `addAgent(card, supplier, tag)`：按 `card.id` 注册并返回 `com.openjiuwen.core.runner.base.Result`；不使用标签时第三个参数传 `null`。同 ID 重复注册返回失败结果，不会覆盖。
- `Result.getError()` 返回 `Object`；作为异常 cause 传递前先判断是否为 `Throwable`，其他错误值保留在异常消息中。
- 按 ID 解析由 handler 在执行时完成（`getAgent(agentId)`，异步返回），
  业务代码通常只需注册、不需自己解析。
- 只被 handler 直接持有实例（手动 Bean 路径）的 agent **不需要**注册——
  注册是为「YAML `agent-id` → 实例」的解析服务的（见
  [配置驱动 Agent](../how-to/config-driven-agent.md)）。

## 技能（Skill）：本地目录注册

`BaseAgent` 提供技能注册入口，技能是含 `SKILL.md` 的本地目录：

```java
boolean registered = agent.registerSkill(System.getenv("SKILL_DIR"))
        .toCompletableFuture().join();   // 启动装配阶段等待注册完成
if (!registered) {
    throw new IllegalStateException("Skill registration failed");
}
```

- **前置条件**：agent 配置必须设置 `sysOperationId`
  （`ReActAgentConfig.builder().sysOperationId(...)`），并注册对应系统操作通道。
  缺少 ID 时返回失败的 `CompletionStage`；调用方必须观察异步结果。SkillHub 的 ext handler 可按配置提供本地通道兜底。
- 技能也可以运行期从 Skill Hub 下载注入——见
  [SkillHub 技能注入](../how-to/skillhub.md)（runtime-ext 中间件）。

## 自定义 Rail：AgentRail 钩子链

Rail 是挂在 Agent 执行链上的钩子类，承载护栏、观测、降级收尾等横切逻辑。继承
`com.openjiuwen.core.singleagent.rail.AgentRail` 抽象类并按需覆盖钩子；完整可复制类见
[snippets/custom-rail.java](../snippets/custom-rail.java)。

- **钩子分组**（默认空实现，只覆盖需要的）：
  invoke 级 `beforeInvoke` / `afterInvoke`；模型级 `beforeModelCall` / `afterModelCall` /
  `onModelException`；工具级 `beforeToolCall` / `afterToolCall` / `onToolException`；生命周期
  `init` / `uninit`；另有 `beforeTaskIteration` / `afterTaskIteration`。生命周期的参数为
  `Object agent`，另有接收 `BaseAgent` 的重载，默认委托给 Object 版本；其他 hook 为
  `AgentCallbackContext`。声明了 hook 不代表每种 Agent 都会触发它。
- **读输入**：`context.getInputs()` 按事件转型——模型事件为 `ModelCallInputs`；
  `getResponse()` 返回 `Object`，先用 `instanceof AssistantMessage` 判断，再读取工具调用或答案。
- **控制面**（`AgentCallbackContext`）：
  - `requestForceFinish(Map<String, Object>)`：在 `afterModelCall` 中请求短路循环，
    `invoke` 返回该 **Map**（消费方按 Map 处理，不是纯字符串）——`ReActAgent` 在
    模型回调后消费该请求，core 自带的 `SecurityRail` / `BudgetRail` 等同用此门；
  - `requestRetry(delaySeconds)`：请求一次延迟重试；
  - `pushSteering(message)`：向运行中的 Agent 推引导消息。
- **注册**：BaseAgent/ReActAgent 用 `agent.registerRail(rail)`；DeepAgent 可在工厂创建前经
  `DeepAgentConfig.rails(List<Object>)` 声明，也可调用返回 `CompletableFuture<Void>` 的
  `DeepAgent.registerRail(DeepAgentRail)`；在开始处理请求前完成注册。
- **适用边界**：普通 `AgentRail` 经 DeepAgent 配置进入内部 ReActAgent；继承 `AgentRail` 的
  `DeepAgentRail` 同时支持 Harness 外层回调。外层 invoke/任务迭代使用 `CallbackContext`，
  模型与工具回调桥接到内部执行链。`WorkflowAgent` 属 ControllerAgent 体系，不走这条回调链。

回调输入的公开类型如下；构造测试输入时也必须遵守这些签名：

| 类型 | 构造与读取 |
| --- | --- |
| `InvokeInputs` | 无参构造 + setter；`query` 为 `Object`，通过 `getQuery/setQuery` 读写文本或恢复输入 |
| `ToolCallInputs` | 无参构造 + setter；`toolCall`、`toolArgs`、`toolResult`、`toolMsg` 为 `Object`，使用具体类型前先判断 |
| `ModelCallInputs` | 保留 builder；`messages/tools` 为 `List<Object>`，`response` 为 `Object` |
| `AgentCallbackContext` | `getSession()` 返回 `AgentSessionApi`，不能假定具体实现总是 `AgentSession` |

中断请求、两层状态 Map 和回复归属见 [Rail 与工具中断](../how-to/rails.md)；实现义务见
[能力 Provider 与执行扩展 SPI](../spi/capabilities.md)。

### 底层 AgentCallback

`AgentCallback` 是 Rail 下层的异步回调契约，方法为
`CompletionStage<Void> handle(AgentCallbackContext context)`。需要只监听一个事件或动态组合回调时，
可调用 `BaseAgent.registerCallback(AgentCallbackEvent, AgentCallback, priority)`；一组有状态的横切行为仍优先封装成 `AgentRail`。

这里有两层签名：当前 `AgentRail` 高层 hook 返回 `void`，框架把覆盖的 hook 适配成异步 `AgentCallback`。不要把 `AgentCallback` 的 `CompletionStage` 签名直接写到 Rail override 上。实现义务见[能力 Provider 与执行扩展 SPI](../spi/capabilities.md)。

更底层的通用 callback framework 由 `DecoratorFramework` 定义，`AsyncCallbackFramework` 提供默认实现，`CallbackUtils` 暴露进程级 framework supplier。`Model`、`Tool`、`Workflow` 等类型也有对应的 `setCallbackFramework(...)` 入口。它适合统一事件过滤、优先级、重试、超时和 transform 回调；普通 Agent 生命周期监听优先使用 `AgentCallback`，不要为单个 Agent 覆盖全局 framework。

## Workflow 高级循环回调

`AdvancedLoopComponent.registerCallback(...)` 接收
`com.openjiuwen.core.workflow.component.loop.callback.LoopCallback` 抽象类。实现者按需处理
`firstInLoop`、`startRound`、`endRound` 和 `outLoop` 四个阶段，并可返回 Map 写入 workflow 状态。

core 还存在 `com.openjiuwen.core.workflow.component.loop.LoopCallback` 同名函数式接口；它不是
`AdvancedLoopComponent.registerCallback(...)` 使用的类型。生成 import 时必须使用包含 `.callback.` 的包名。

## DeepAgent

DeepAgent（`com.openjiuwen.harness.deep_agent` 体系）面向长任务拆解与多步执行，
本地运行 + 远端 A2A 工具的组合用法与 ReActAgent 同构（同一套 `remote-agents` 声明）。
完整装配、任务循环与工作区工具见 [DeepAgent 指南](../how-to/deepagent.md)。

### 动态模型配置

`DeepAgentConfig.modelConfigs` 可以为一个 DeepAgent 配置多个模型，并通过 `isDefault` 指定默认模型。
每个 `ModelConfigEntry` 包含模型 ID、请求参数 `ModelRequestConfig` 和连接参数 `ModelClientConfig`。
请求执行时，可以在 `AgentCallbackContext` 设置 `dynamicModelId`，由 `ModelMgr`/`ResourceMgr` 按 ID 解析对应模型；不设置时使用默认模型。原有的 `model` 与 `backend` 单模型配置仍然可用。

这项能力的完整配置入口面向 DeepAgent；只有接入同一模型注册和解析链路的 Agent 才能按请求切换模型，不能把它理解为所有 Agent 自动拥有的通用配置项。运行期注册、更新、删除和查询模型时，使用 `ModelMgr` 或 `ResourceMgr` 的公开模型管理方法，并保证模型 ID 唯一、默认模型始终存在。

### HarnessConfig：独立的 DeepAgent 声明格式

`HarnessConfigLoader.load(...)` 解析独立 YAML，`HarnessConfigBuilder.build(resolved, model, workspaceRoot)`
返回 `com.openjiuwen.harness.schema.DeepAgentConfig` 配置；宿主通过
`DeepAgentConfigConverter.toRuntime(...)` 转换后交给 `HarnessFactory` 创建 `DeepAgent`。
这不是 runtime `application.yml` 自动装配。配置发现使用
`HarnessConfigRegistry.ConfigPathProvider` 的 Java SPI，Rail 资源使用
`HarnessConfigBuilder.HarnessRailProvider`；当前 Tool 解析尚未实际装配资源。
支持字段、装配与限制见 [HarnessConfig 指南](../how-to/harness-config.md)。

## MCP 与 RESTful API Tool

MCP 与固定 HTTP API 都通过 core Tool 语义接入：

- `McpClient` 提供 connect/disconnect、listTools、listResources、readResource、callTool 和 getToolInfo；传输实现由 `McpClientFactory`/provider 选择。
- `RestfulApi` 由 `RestfulApiCard` 描述 URL、方法、参数位置、超时和响应解析；`ApiParamMapper` 负责把 Tool 输入映射为请求。
- 认证、目标白名单、TLS、超时和响应大小属于宿主安全边界；凭证不要写入 `ToolCard` 或示例。

完整选择和排错见 [MCP 与 RESTful API Tool](../how-to/mcp-and-service-api.md)。

模型协议也提供显式注册入口：实现 `Model.ModelClientFactory`，提供稳定 provider 名，并在首次创建模型前调用 `Model.registerFactory(...)` 或 `registerClientFactory(...)`。这属于可替换的客户端扩展 API，不是 `ServiceLoader` SPI；实现与测试要求见[基础设施与状态 SPI](../spi/infrastructure.md)。

## 模型调用与客户端扩展

推荐使用 `Model.invoke(List<BaseMessage>, ModelInvokeOptions)`，返回
`CompletionStage<AssistantMessage>`。`invoke(String, ModelInvokeOptions)` 也返回同一异步类型。

```java
import java.util.List;
import java.util.concurrent.CompletionStage;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

List<BaseMessage> messages = List.of(new UserMessage("请概括当前任务"));
CompletionStage<AssistantMessage> answer = model.invoke(messages,
        ModelInvokeOptions.builder().temperature(0.1f).maxTokens(1024).timeout(30.0f).build());
```

异步调用方继续组合 `CompletionStage`；同步边界需要限时等待，并处理失败、中断与取消。
`timeout` 单位为秒，限制调用的空闲等待（包括流片段间隔），不代表整个调用的总时限，
也不会扩大响应头等待窗口。总任务时限应由宿主另外约束。

同步长参数重载按以下顺序接收参数：
`messages, tools, temperature, topP, maxTokens, stop, model, outputParser, timeout, kwargs`。
其中 `messages` 为 `List<? extends BaseMessage>`，`tools` 为 `List<?>`。包含多个可选参数时，
优先使用具名 options，避免混淆参数顺序。

`Model.ModelClient.invoke(List<BaseMessage>, ModelInvokeOptions)` 同样返回
`CompletionStage<AssistantMessage>`。自定义实现、方法覆写和模型 stub 应对准该签名；
继承客户端基类时使用 `com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient`。
注册及实现义务见 [基础设施与状态 SPI](../spi/infrastructure.md)。

## 模型错误分类

`com.openjiuwen.core.foundation.llm.classification.ModelErrorClassifier` 把模型失败事实归一为
`ModelCallClassification`，供重试、护栏和熔断层读取。`ModelErrorClassifiers.defaultClassifier()`
首次解析并缓存实现；可用 Java `ServiceLoader` 提供自定义分类器，注册与实现义务见 [基础设施 SPI](../spi/infrastructure.md)。
分类中的「可重试」只描述错误属性，实际是否重试仍受调用配置和剩余预算约束。

## 模型上下文

`com.openjiuwen.core.context.ContextEngine` 负责创建、获取、压缩和保存模型上下文，
`core.context.ModelContext` 表示消息窗口，`core.context.schema.ContextEngineConfig` 提供配置。
自定义处理器通过 `ContextEngine.registerProcessor(type, factory)` 注册，
再以 `ContextEngine.ProcessorSpec(type, config)` 交给实际上下文构造路径。
内置处理器覆盖工具结果预算、对话压缩和消息卸载；使用与恢复步骤见 [会话与记忆](../how-to/memory.md)，
扩展义务见 [基础设施 SPI](../spi/infrastructure.md)。

## Session、Checkpointer、Memory 与 Sandbox

`AgentSessionApi` 是 Agent 会话接口，`AgentSession` 是单 Agent 会话实现，DeepAgent 使用
`DeepAgentSession`。手动创建单 Agent 会话可用
`new AgentSession(sessionId, envs, card)`，需要自定义流时使用带 `StreamWriterManager` 的构造器。
回调已有会话时直接使用；在线程上下文读取时用
`SessionContextHolder.getCurrentSession(AgentSessionApi.class)`，未绑定返回 `null`，绑定类型不匹配会抛出类型转换异常。

通过接口读取环境使用 `getEnvs().get(key)`；内建会话返回顶层浅拷贝，修改顶层 Map 不回写会话，
嵌套对象仍可能共享。`AgentSession.getAgentId/getAgentName/getAgentDescription` 返回 `Object`，
字符串转换应处理空值和实际类型。具体环境写入边界见 [Memory 与会话状态](../how-to/memory.md)。

`Checkpointer` 保存可恢复状态，`LongTermMemory` 处理跨 session 信息；`SandboxClient` 是外部沙箱能力的 core 客户端接口。`InMemoryCheckpointer` 适合开发测试，生产多实例需要 runtime 配置的持久化适配。见 [Sandbox 沙箱](../how-to/sandbox.md)。

当前发布构件还公开了以下 Provider/Factory 对：`McpClientProvider` / `McpClientFactory`、
`SessionStoreProvider` / `SessionStoreFactory`、
`CheckpointerProvider` / `CheckpointerFactory`、`WorkspaceStoreProvider` / `WorkspaceStoreFactory`、
`KVStoreProvider` / `KVStoreFactory`、`ObjectStorageProvider` / `ObjectStorageFactory` 和
`VectorStoreProvider` / `VectorStoreFactory`。它们用于替换后端，不是业务层直接依赖具体数据库 client 的理由。扩展义务见 [基础设施与状态 SPI](../spi/infrastructure.md)。

DeepAgent 的任务清单另有专用 `TodoStorage` / `TodoStorageProvider` /
`TodoStorageFactory`。`TodoStorage` 以 session ID（以及可选 `TenantContext`）读写任务项；自定义 Provider
必须保持租户隔离、原子更新、重启恢复和 I/O 失败语义。它不是通用 KV API，也不能替代 Session 或 Checkpointer。

core 的 `com.openjiuwen.spi.memory.MemoryRuntime` 是另一条宿主 Memory 契约，提供 scope 配置、消息写入、变量读取和记忆搜索。默认由 `MemoryRuntimeResolver` 通过 `ServiceLoader` 解析单一实现，部分使用方也允许构造器显式注入。它与 `core.memory.external.MemoryProvider` 的生命周期接口不是同一个类型。

可选记忆模块还通过 `com.openjiuwen.spi.memory.HarnessMemoryRails` 提供默认记忆 Rail 和编码记忆 Rail。
`HarnessMemoryRailsResolver.find()` 返回可选实现；多个实现同时安装会失败。
它用于接通可选 Memory 模块，不是 `MemoryRuntime` 或外部 `MemoryProvider` 的别名。

Core 的独立服务适配另有 `core.runner.drunner.server_adapter.ServerAdapterProvider` 与
`ServerAdapterRegistry`：按协议名创建 adapter，支持显式注册和 ServiceLoader。
它属于 Core Runner 的服务扩展，不能替代 Spring Runtime 的 `AgentHandler` 或 Custom REST SPI。

## 日志与 Trace 扩展

`LoggerProtocol`、`LogManager.LoggerFactory` 和 `LogManager.LogConfigProvider` 支持替换日志实例、创建逻辑和配置来源；`EventClassRegistry.register(...)` 可注册自定义结构化日志事件。Agent/Workflow Trace 则分别继承 `TraceExtAgentHandler`、`TraceExtWorkflowHandler`，并在执行前通过 `TracerHandlerRegistry.registerHandler(...)` 注册。

这些入口采用进程级显式注册，不是 `ServiceLoader`。注册机制、生命周期和敏感信息边界见[日志、Trace 与轨迹扩展](../spi/observability.md)，实际接入步骤见[可观测性指南](../how-to/observability.md)。

## SubAgent 与 Agent Teams

`DeepAgentConfig.subagents` 使用 `SubAgentConfig` 声明受限的进程内子 Agent，由 `HarnessFactory` 装配；不要把子 Agent 当成独立服务或绕过工作区权限。`com.openjiuwen.agentteams` 则是独立的团队运行时，提供成员、消息、任务、恢复和观测能力，属于高级/实验性路径，见 [SubAgent 指南](../how-to/subagents.md) 和 [Agent Teams](../how-to/agent-teams.md)。

## AutoHarness 高级专用入口

当前发布构件包含 `com.openjiuwen.auto_harness`：`AutoHarnessSchema.AutoHarnessConfig`
描述工作区、代码仓、预算和 CI gate，`AutoHarnessOrchestrator.createAutoHarnessOrchestrator(...)`
创建专用编排器，`runSessionStream(List<AutoHarnessSchema.OptimizationTask>)` 返回执行事件迭代器。
它是面向代码仓优化流水线的高级产品能力，
不是普通 Agent、Workflow 或 runtime Handler 的通用替代品；使用前必须为 Git 写操作、不可变文件、预算、
超时、凭据和 CI gate 建立隔离验收。本开发指导仅给出 API 定位，不把它加入默认 Agent Golden Path。

## API 锚点（jar 内类，按依赖可查）

- ReAct：`com.openjiuwen.core.singleagent.agents.ReActAgent`、`...singleagent.agents.ReActAgentConfig`、`...singleagent.schema.AgentCard`
- Workflow：`com.openjiuwen.core.application.workflow.WorkflowAgent`、`...application.schema.WorkflowAgentConfig`、`com.openjiuwen.core.workflow.*`
- 注册/解析：`com.openjiuwen.core.runner.Runner`（`resourceMgr()`）、`...runner.resourcemanager.ResourceMgr`
- 技能：`com.openjiuwen.core.singleagent.BaseAgent`（`registerSkill`）
- Rail SPI：`com.openjiuwen.core.singleagent.rail.AgentRail` / `AgentCallbackContext` / `InvokeInputs` / `ToolCallInputs` / `ModelCallInputs`；BaseAgent 注册入口 `...singleagent.BaseAgent.registerRail`；DeepAgent 配置入口 `com.openjiuwen.harness.schema.config.DeepAgentConfig.rails`；外层 Rail `com.openjiuwen.harness.rails.DeepAgentRail` / `CallbackContext`
- 底层回调：`com.openjiuwen.core.singleagent.rail.AgentCallback` / `AgentCallbackEvent`；注册入口 `com.openjiuwen.core.singleagent.BaseAgent.registerCallback`
- 通用 callback framework：`com.openjiuwen.core.runner.callback.DecoratorFramework` / `AsyncCallbackFramework` / `CallbackUtils`
- Workflow 循环回调：`com.openjiuwen.core.workflow.component.AdvancedLoopComponent`、`com.openjiuwen.core.workflow.component.loop.callback.LoopCallback`
- LLM/工具：`com.openjiuwen.core.foundation.llm.schema.*`、`com.openjiuwen.core.foundation.tool.*`
- MCP/REST Tool：`com.openjiuwen.core.foundation.tool.mcp.McpClient` / `McpClientFactory` / `McpServerConfig`；`com.openjiuwen.core.foundation.tool.service_api.RestfulApi` / `RestfulApiCard`
- MCP Transport Provider：`com.openjiuwen.core.foundation.tool.mcp.McpClientProvider`（经 `McpClientFactory.register(...)` 注册）
- Session/Memory/Sandbox：`com.openjiuwen.core.session.AgentSessionApi` / `AgentSession` / `SessionContextHolder`、`...session.store.SessionStoreProvider` / `SessionStoreFactory`、`...session.checkpointer.Checkpointer` / `CheckpointerProvider` / `CheckpointerFactory`、`com.openjiuwen.memory.LongTermMemory`、`com.openjiuwen.core.memory.external.MemoryProvider`、`com.openjiuwen.core.sysop.sandbox.SandboxClient`
- Workspace：`com.openjiuwen.core.multitenant.workspace.WorkspaceStoreProvider` / `WorkspaceStoreFactory`
- DeepAgent/SubAgent：`com.openjiuwen.harness.deep_agent.DeepAgent`、`...harness.factory.HarnessFactory`、`...harness.schema.config.DeepAgentConfig`、`...harness.subagents.SubAgentConfig`
- 动态模型：`com.openjiuwen.harness.schema.config.ModelConfigEntry`、`com.openjiuwen.core.singleagent.rail.AgentCallbackContext`、`com.openjiuwen.core.runner.resourcemanager.ModelMgr`、`com.openjiuwen.core.runner.resourcemanager.ResourceMgr`
- 模型客户端扩展：`com.openjiuwen.core.foundation.llm.Model.ModelClientFactory`、`Model.registerFactory`、`Model.registerClientFactory`
- HarnessConfig：`com.openjiuwen.harness.harness_config.HarnessConfig`、`HarnessConfigLoader`、`ResolvedHarnessConfig`、`HarnessConfigBuilder`、`HarnessConfigRegistry.ConfigPathProvider`、`HarnessConfigBuilder.HarnessRailProvider`；配置转换 `com.openjiuwen.harness.schema.config.DeepAgentConfigConverter`
- DeepAgent Todo：`com.openjiuwen.harness.tools.TodoStorage`、`TodoStorageProvider`、`TodoStorageFactory`
- Agent Teams（高级）：`com.openjiuwen.agentteams.agent.TeamAgent`、`...agentteams.factory.TeamFactory`、`...agentteams.schema.blueprint.TeamAgentSpec`
- AutoHarness（高级专用）：`com.openjiuwen.auto_harness.schema.AutoHarnessSchema.AutoHarnessConfig` / `AutoHarnessSchema.OptimizationTask`、`com.openjiuwen.auto_harness.orchestrator.AutoHarnessOrchestrator`
- 检索与存储：`com.openjiuwen.core.retrieval.vector_store.VectorStore`、`com.openjiuwen.retrieval.vector_store.VectorStoreFactory`（retrieval 构件）、`com.openjiuwen.spi.store.KVStoreProvider` / `KVStoreFactory`、`...spi.store.object.ObjectStorageProvider` / `ObjectStorageFactory`、`...spi.store.vector.VectorStoreProvider` / `VectorStoreFactory`
- 图存储：`com.openjiuwen.core.foundation.store.graph.GraphStore` / `GraphConfig` / `GraphStoreFactory`；后端使用 `registerBackend(...)` 注册实现类
- Memory 宿主：`com.openjiuwen.spi.memory.MemoryRuntime` / `MemoryRuntimeResolver`
- 日志与 Trace：`com.openjiuwen.core.common.logging.LoggerProtocol` / `LogManager`、`com.openjiuwen.core.common.logging.events.EventClassRegistry`、`com.openjiuwen.core.session.tracer.TraceExtAgentHandler` / `TraceExtWorkflowHandler` / `TracerHandlerRegistry`
- 装配示例：[../how-to/workflow-agent.md](../how-to/workflow-agent.md) 与 [../examples/overview.md](../examples/overview.md)（本工程自有）

## See also

- [配置驱动 Agent](../how-to/config-driven-agent.md)：ResourceMgr 注册 + agent-id 装配的完整闭环
- [SkillHub 技能注入](../how-to/skillhub.md)：运行期技能下载注入（技能同步与执行通道）
- [core-ext（react-rails）](core-ext.md)：给 ReActAgent 补 verify/replan/self-heal 三条 rail
- [Intent Suite API](intent-suite.md)：意图目录、匹配和结果动作
- [Studio DSL API](studio-dsl.md)：Studio DSL/IR 的宿主扩展边界
