---
title: agent-core-java 技术架构
description: Agent 执行核心引擎的包结构、继承体系、图执行引擎、Runner/Session、记忆与上下文引擎、SPI、Rail 机制
audience: both
---

# agent-core-java：Agent 执行核心引擎

> 本文档为 [OpenJiuwen 三仓技术架构总览](00-OpenJiuwen技术架构总览.md) 的子文档，详细分析 `agent-core-java` 仓库的架构设计。

---

## 一、工程定位

`agent-core-java` 提供 Agent 执行核心，封装 Agent 创建、工作流编排、大模型与工具调用等接口，
并内置异步 IO 和流式图执行。核心可独立嵌入 Java 应用，Spring 服务托管由 runtime 负责。
当前工程按核心、检索和记忆拆分构件，使用长期记忆或完整检索实现时，还需引入对应的
`agent-core-memory-java` / `agent-core-retrieval-java`；依赖随 solution 发布配套选择。

---

## 二、顶层包结构

主要包按职责划分如下；表中 core 内路径以 `com.openjiuwen.core` 为前缀：

| 顶层包 | 职责 |
|--------|------|
| `application` | 应用层 Agent 封装，提供 LLMAgent 和 WorkflowAgent 两种预置智能体 |
| `common` | 公共基础设施：异步工具、客户端连接池、常量、异常体系、日志、安全 |
| `context` | 上下文引擎，管理消息窗口、压缩与卸载 |
| `controller` | 控制器框架，负责任务调度、事件队列、意图识别 |
| `foundation` | 基础设施层：LLM 模型抽象、工具体系、存储抽象、提示模板 |
| `graph` | 图执行引擎，基于 Pregel 模型的 BSP 图计算 |
| `memory` / `com.openjiuwen.memory` | core 记忆接入契约与独立记忆构件中的实现 |
| `multiagent` | 多智能体团队与通信支持 |
| `operator` | 算子层：LLM 调用、工具调用、记忆调用、技能调用算子 |
| `retrieval` / `com.openjiuwen.retrieval` | core 检索基础抽象与独立检索构件中的知识库、后端实现 |
| `runner` | 全局执行门面，统一执行入口、资源管理、回调框架 |
| `session` | 会话管理：状态、检查点、流式输出、追踪、交互 |
| `singleagent` | 单智能体实现：BaseAgent、ReActAgent、Rail 机制 |
| `workflow` | 工作流定义与执行：组件编排、连接边、执行状态 |
| `multitenant` / `sysop` | 租户与工作区隔离、文件/代码/Shell 操作和沙箱 |
| `com.openjiuwen.harness` | DeepAgent、任务循环、工作区、SubAgent 与外层 Rail |

应用与扩展使用 [版本兼容](../compatibility.md) 中的配套依赖。

---

## 三、Agent 继承体系

> 📌 注意继承位置：`WorkflowAgent` 在 `ControllerAgent` 分支、**不是 `BaseAgent`
> 子类**——这正是远端 A2A 工具自动注入（`remote-agents`）只覆盖
> BaseAgent/ReActAgent 与 DeepAgent 内部 BaseAgent 的原因，详见
> [A2A 跨智能体调用机制](../how-to/a2a.md)。

主要执行体系分为当前单 Agent 基类与 legacy Controller 基类；下图各类路径均相对于
`com.openjiuwen`，连线表示继承关系，DeepAgent 单独列出其组合关系：

```
core.singleagent.BaseAgent
├── core.singleagent.agents.ReActAgent
│   ├── core.singleagent.agents.ReActAgentEvolve
│   └── core.multiagent.teams.hierarchical_msgbus.SupervisorAgent（同时实现 CommunicableAgent）
├── core.singleagent.ControllerAgent
└── core.multiagent.teams.handoff.ContainerAgent（同时实现 CommunicableAgent）

core.singleagent.legacy.agent.BaseAgent
├── core.singleagent.legacy.agent.ControllerAgent
│   ├── core.application.llm_agent.LLMAgent
│   └── core.application.workflow_agent.WorkflowAgent
│       └── core.application.workflow.WorkflowAgent（公开兼容入口）
└── core.singleagent.legacy.react_agent.LegacyReActAgent

harness.deep_agent.DeepAgent（组合内部 ReActAgent）
```

ReActAgent 遵循「思考→行动→观察」循环，公开入口为
`com.openjiuwen.core.singleagent.agents.ReActAgent`。WorkflowAgent 沿 legacy Controller
分支编排工作流；DeepAgent 通过组合内部 ReActAgent 增加长任务与工作区能力。
`CommunicableAgent` 是通信接口，不能当成统一的 Agent 抽象父类。

---

## 四、图执行引擎

图执行引擎是 `agent-core-java` 的核心，采用 Pregel 模型的 BSP（Bulk Synchronous Parallel）图计算范式。整体执行流程为：图定义（注册节点与边）→ 图编译（生成可执行图）→ 执行引擎驱动超级步循环 → Checkpointer 状态保存与恢复。

```
用户代码
  → Workflow.invoke() / stream()
    → 图定义层: 注册节点、边、分支
      → 图编译: 生成可执行图 + Checkpointer 绑定
        → 执行引擎: 超级步循环
            → 从 Store 恢复状态或触发起始节点
            → 循环: 收集通道消息 → 确定活跃节点 → 并行执行 → 路由下一批 → 持久化
            → 捕获中断（人机交互）
          → Checkpointer 保存或清理
```

关键机制：

- **BSP 模型**：每个 super-step 中所有活跃节点并行执行，步末通过 Channel 同步，再进入下一步
- **Channel 通信**：节点间通过通道传递消息，包括屏障通道（屏障同步）和触发通道（触发式调度）两种类型
- **路由策略**：条件路由（根据运行时结果选择目标节点）、静态路由（固定路由）、屏障路由（屏障同步）
- **状态持久化**：图状态保存通道值、节点版本、步数、待处理缓冲，支持中断恢复
- **中断恢复**：节点可产生图中断，引擎捕获后保存状态，下次同 sessionId 恢复执行
- **流式执行**：基于 Actor 模型的流式图执行，支持节点级流式输出

---

## 五、Runner 与 Session 协作

Runner 是全局单例门面，统一管理 Workflow、Agent、AgentGroup 的执行入口。它持有三组核心组件：资源管理器（管理 Agent/Workflow/Tool/Model/Prompt 等资源的注册与查找）、本地消息队列（pubsub 机制）、异步回调框架（提供 filter/chain/metrics/circuit breaker 能力）。

**运行 Agent 时的协作流程**：

执行侧依赖 `AgentSessionApi` 接口；`AgentSession` 是普通会话实现，`DeepAgentSession`
是 Harness 会话实现。回调读已有会话参数，线程上下文读取使用带类型的
`SessionContextHolder.getCurrentSession(AgentSessionApi.class)`，避免把所有会话强转为同一实现。
内建会话环境 `getEnvs()` 返回顶层浅拷贝，生命周期由所选 Runner/DeepAgent 入口维护。

1. Runner 从输入中提取 `conversation_id` 作为 sessionId，创建或复用 AgentSession
2. Checkpointer 在执行前恢复已有 agent 状态，注入交互输入
3. Agent 执行（ReActAgent 通过 ContextEngine 管理上下文，调用 Model，执行 Tools）
4. Checkpointer 在执行后**保存** agent 状态（支持多轮对话延续，非清理）
5. `Runner.release(sessionId)` 显式清理该 session 的所有状态

**运行 Workflow 时**：正常完成后自动清理 checkpoint；异常或中断则保存，供下次恢复。

**Checkpointer 命名空间**：Agent 会话状态、Agent 团队状态、Workflow 执行状态、图执行 checkpoint 四个独立命名空间，通过 `sessionId:namespace:entityId:suffix` 格式的 Key 隔离。Agent 完成后不自动清理（持续会话），Workflow 正常完成后自动清理（图恢复用）。

---

## 六、记忆引擎与上下文引擎

**记忆引擎** 以单例为入口，需四类存储（KV、向量、数据库、嵌入模型）齐备。`scopeId` 是业务隔离边界，配置持久化到 KV。记忆类型包括变量记忆、片段记忆、摘要记忆和图记忆。还提供离线记忆整理（「梦境」机制）和团队共享记忆能力。

**上下文引擎**管理 `sessionId + contextId` 级别上下文，核心概念是 ContextWindow——一次送入模型的快照。内置多个处理器（当前轮次压缩、对话压缩、轮次级压缩、消息卸载、消息摘要卸载），处理器链参与消息写入和窗口获取两个阶段，确保上下文在 Token 限制内最大化有效信息。

---

## 七、SPI 扩展点

`agent-core-java` 的基础设施扩展同时使用 Java `ServiceLoader` 和显式注册机制。
下表列出主要类别，完整契约见 [基础设施 SPI](../spi/infrastructure.md)：

| SPI 接口 | 说明 |
|----------|------|
| Model 客户端工厂 | 通过 `Model.registerFactory/registerClientFactory` 显式注册；调用使用 options 与异步结果 |
| MCP 客户端提供者 | MCP 协议客户端，已实现 SSE/Stdio/OpenAPI/StreamableHttp/Playwright 等 |
| 检查点提供者 | Checkpointer 实现，已实现内存/持久化/Redis 三种 |
| KV 存储提供者 | KV 存储，已实现内存版 |
| 对象存储提供者 | 预留扩展点，暂无实现 |
| 向量存储提供者 | 向量存储，已实现内存/Chroma/Milvus/PGVector/Elasticsearch 五种 |

---

## 八、Rail 机制与中断

Rail（轨道）机制是 Agent 执行过程中的回调钩子链，定义在 `singleagent` 包中。它提供了模型调用后（`AFTER_MODEL_CALL`）、工具异常时（`ON_TOOL_EXCEPTION`）等钩子点，扩展模块通过注册自定义 Rail 在 ReActAgent 循环中插入验证、重规划、降级等逻辑。`forceFinish` gate 允许 Rail 短路 invoke 循环，是实现「验证→降级」控制流的基础。

`AgentRail` 的高层 hook 返回 `void`，底层 `AgentCallback` 返回 `CompletionStage<Void>`。
`DeepAgentRail` 继承 `AgentRail`，通过配置或 `DeepAgent.registerRail(...)` 装配；外层
invoke/任务迭代使用 `CallbackContext`，内部模型/工具事件通过桥接接入，避免重复触发。

中断机制用于人机交互，支持暂停工具调用、等待用户输入后恢复。状态按工具调用 ID 和中断请求 ID
使用两层 Map，并保存待决 Rail 身份和已完成决策；`InterruptRequest` 的扩展信息通过
`extraFields` 表达。回复应定位到对应待决项，状态结构与恢复规则见 [Rail 指南](../how-to/rails.md)。

Rail 机制和中断机制共同构成了 `agent-core-ext-java` 扩展 `agent-core-java` 的基础。
