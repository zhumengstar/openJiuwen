---
title: agent-core Python 接口文档
description: Agent、模型、工具、上下文与记忆、Harness、团队协作及评估优化的 Python 公开接口。
audience: ai-coding
status: verified
---

# agent-core Python 接口文档

`openjiuwen` 是 OpenJiuwen Python 侧的核心 SDK。新业务 Agent 应优先使用本层完成 Agent 语义和智能能力，再通过当前项目的 AgentCore adapter 接入 runtime。当前 runtime 只负责托管、协议投影、状态和生命周期，不替代 Agent 的推理循环。

## 包结构速查

| 能力 | Python 入口 | 用途 |
|---|---|---|
| Agent 名片 | `openjiuwen.core.single_agent.schema.agent_card.AgentCard` | Agent 的 id、name、description 和输入/输出元数据 |
| ReAct Agent | `openjiuwen.core.single_agent.agents.react_agent.ReActAgent` | LLM 推理—工具调用循环 |
| ReAct 配置 | `openjiuwen.core.single_agent.agents.react_agent.ReActAgentConfig` | 模型、Prompt、上下文、迭代和工具相关配置 |
| Workflow Agent | `openjiuwen.core.application.workflow_agent.workflow_agent.WorkflowAgent` | 多 Workflow 的控制器型 Agent。**配置类 `WorkflowAgentConfig` 在 `single_agent.legacy.config`，构造即告警废弃**——托管单条工作流时改用工作流资源登记，见 [Workflow 指南](../how-to/workflow-agent.md) |
| DeepAgent | `openjiuwen.harness.deep_agent.DeepAgent` | 在 ReAct 之上提供任务循环、Workspace、SubAgent 和 Rail |
| Workflow | `openjiuwen.core.workflow` | `Start`、`End`、组件和连接组成的确定性 DAG |
| Runner | `openjiuwen.core.runner.Runner` | `openjiuwen` agent-core Agent 资源和 Workflow 资源的注册、启动和执行入口 |
| 原生流 | `openjiuwen.core.session.stream.OutputSchema` | AgentCore 输出帧；由 runtime adapter 转换为 `QueryChunk` |

本页说明 Python Core 的公开调用入口。Core 能力参考与 Runtime 服务示例的适用版本见
[组件与依赖范围](../compatibility.md#组件与依赖范围)，服务化时须满足 Runtime 的依赖约束。

## ReActAgent 最小用法

```python
import os

from openjiuwen.core.single_agent.agents.react_agent import (
    ReActAgent,
    ReActAgentConfig,
)
from openjiuwen.core.single_agent.schema.agent_card import AgentCard


def build_agent() -> ReActAgent:
    card = AgentCard(
        id="my-agent",
        name="my-agent",
        description="一句话说明 Agent 职责",
    )
    config = (
        ReActAgentConfig()
        .configure_prompt_template([
            {"role": "system", "content": "你是一个可靠的助手。"},
        ])
        .configure_max_iterations(10)
        .configure_model_client(
            provider="OpenAI",
            api_key=os.environ["LLM_API_KEY"],
            api_base=os.environ["LLM_API_BASE"],
            model_name=os.environ["LLM_MODEL"],
            verify_ssl=True,
        )
    )
    return ReActAgent(card).configure(config)
```

DeepSeek 等 OpenAI 兼容端点使用 agent-core 支持的 `OpenAI` provider，实际模型、网关地址和密钥从环境或宿主配置注入，不写入源码。`AgentCard` 不能省略 id/name；模型配置不能只创建对象而不调用 `configure()`。

## 直接调用与 runtime 托管

开发阶段可以直接调用 Agent 的 `invoke()` / `stream()` 验证语义；服务化时由 runtime 适配器统一持有会话、取消和输出翻译：

```python
from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from openjiuwen.core.runner import Runner


def build_handler(agent_id: str) -> AgentCoreHandler:
    # Agent 在启动阶段已经通过 Runner.resource_mgr 注册。
    return AgentCoreHandler(agent_id, Runner)
```

业务 Agent 不应在 REST/A2A 路由中直接调用 `agent.invoke()` 后拼 JSON。正确链路是：

```text
AgentCard + AgentCore Agent
        ↓ Runner.resource_mgr 注册
AgentCoreHandler
        ↓ AgentHandler / ServeOrchestrator
REST 或 A2A 组合根
```

`AgentCoreHandler` 会根据资源登记选择 `openjiuwen` agent-core Agent 资源或 Workflow 资源的 streaming 入口，将 `OutputSchema` 转成 `QueryChunk`，并统一处理会话、终答、错误、中断和清理。适配器只读 runtime 的公开端口；不要让 `application` 或 inbound adapter 依赖 AgentCore 原生事件。

## Runner 与 ResourceMgr：注册与按标识解析

`Runner` 是执行入口与运行资源的持有者。三类资源各有登记方法，**provider 一律是零参可调用**（运行资源以 `resource_provider()` 取实例；类型注解写成接收卡片的形式，按注解写会在解析时报缺参数）：

```python
from openjiuwen.core.runner import Runner

Runner.resource_mgr.add_tool(tool, skip_if_exists=True)        # 工具执行体
Runner.resource_mgr.add_agent(card, lambda: agent)             # Agent 实例
Runner.resource_mgr.add_workflow(workflow_card, lambda: flow)  # 工作流实例
```

| 方法 | 返回 | 重复标识的行为 |
|---|---|---|
| `add_tool(tool, *, tag=, refresh=, skip_if_exists=)` | `Ok` / `Error` | 默认拒绝；`skip_if_exists` 为真时是幂等空操作，`refresh` 为真时替换 |
| `add_agent(card, provider, *, tag=, interface_url=)` | `Ok` / `Error` | 拒绝并返回 `Error`，**先登记的实例继续服务** |
| `add_workflow(card, provider, *, tag=)` | `Ok` / `Error` | 同上 |
| `get_agent(agent_id)` / `get_workflow(workflow_id)` | 协程，返回实例或空 | 按标识解析 |

**返回值必须检查**：重复登记不抛异常，只在框架日志里记一条，本次构造的实例被静默丢弃。

执行入口：`Runner.run_agent` / `run_agent_streaming` 走通用智能体路径，`run_workflow` / `run_workflow_streaming` 走工作流路径。runtime 的适配器按资源登记形态择取，业务装配不应复制这一分支判断。

## 工具（Tool）：卡片与执行体两步注册

工具由 `ToolCard`（语义契约）与执行体两部分构成，`LocalFunction(card=..., func=...)` 把两者绑在一起，`invoke` 以 `func(**inputs)` 调用——**形参名必须与 `input_params` 的属性名逐字一致**。

装配方式随 Agent 类型不同：ReAct 用「`ability_manager.add(tool.card)` 声明能力 + `resource_mgr.add_tool(tool)` 注册执行体」两步；工作流用 `ToolComponent(...).bind_tool(tool)` 绑实例；DeepAgent 经 `create_deep_agent(tools=[...])` 一次装配。DeepAgent 默认的有状态工具会改成 `<tool_name>_<agent_id>`，`ToolCard.stateless=True` 的共享工具保留裸 ID。逐项说明见 [Tool 指南](../how-to/tools.md)。

`AbilityManager` 的公开方法有 `add` / `add_ability` / `get` / `list` / `list_tool_info` / `remove` / `reorder_tools` / `execute`。

## WorkflowAgent 最小用法

Workflow 适合输入校验、查询、格式化等步骤固定且需要审计的流程。`WorkflowAgent` 的配置类 `WorkflowAgentConfig` 位于 `openjiuwen.core.single_agent.legacy.config`，构造时会触发弃用告警。服务托管推荐直接注册 Workflow 资源，见 [Workflow 指南](../how-to/workflow-agent.md)。典型责任划分是：

```text
agent/
  workflow_definition.py   # WorkflowCard、组件、连接和 AgentCore 定义
service/
  application.py           # Runner 注册、AgentCoreHandler、REST/A2A 工厂
```

运行 Workflow 时使用 `Runner.run_workflow_streaming(...)`；运行单 Agent 时使用 `Runner.run_agent_streaming(...)`。当前 runtime adapter 会基于资源管理器判断标识对应的入口，业务装配不应复制这一分支判断。

## DeepAgent

`DeepAgent` 适合需要任务循环、Workspace、SubAgent 或高阶 Rail 的复杂任务。它仍属于 agent-core/harness 语义层，定义和配置放在 `agent/`；服务入口、Runner 和 Handler 放在 `service/`。DeepAgent 的配置字段和内置工具随 `openjiuwen` 版本演进，应用必须锁定版本并在升级时重新验证：

```python
from openjiuwen.core.foundation.llm import Model
from openjiuwen.core.single_agent.schema.agent_card import AgentCard
from openjiuwen.harness import create_deep_agent


def build_deep_agent(model: Model, workspace_path: str):
    return create_deep_agent(
        model=model,
        card=AgentCard(id="researcher", name="researcher", description="整理资料"),
        system_prompt="根据工作区资料回答问题。",
        workspace=workspace_path,
        restrict_to_work_dir=True,
    )
```

不要为了接入 runtime 在 `service/` 重写 TaskLoop、SubAgent 委派或 Workspace 管理；这些属于 agent-core/harness 能力。

## 自定义 Rail：AgentRail 钩子链

- Tool 的描述、参数 schema 和执行语义属于 agent-core 语义层；协议 DTO 不属于 Tool。
- Rail 负责 Agent 推理循环中的横切逻辑，例如工具前后校验、审计和中断；REST/A2A 级别的状态投影仍由 runtime 负责。
- AgentCore 会话通过 `openjiuwen.core.session.agent.create_agent_session` 创建；续接输入通过 `InteractiveInput` 进入原生恢复路径。runtime 的 `ResumeInput` 只是外部统一契约。
- `OutputSchema` 是框架原生流，不能直接作为 REST SSE 或 A2A Event 返回。

## 模型、日志与状态扩展

| 能力 | 公开入口 | 使用边界 |
| --- | --- | --- |
| 模型客户端 | `openjiuwen.core.foundation.llm.model_clients.BaseModelClient`；`openjiuwen.core.common.clients.get_client_registry` | 用独立 provider 名注册 `llm` 客户端；Python 包名仍是 `model_clients`，不套用 Java 的改名 |
| 日志后端 | `openjiuwen.core.common.logging.LogManager`；`openjiuwen.core.common.logging.protocol.LoggerProtocol` | 注册日志实例或选择内置后端，见 [可观测性](../how-to/observability.md) |
| 向量存储 | `openjiuwen.core.foundation.store.register_vector_store` / `create_vector_store` | 显式注册或安装 `openjiuwen.vector_stores` 插件；内置名称优先 |
| 检查点 | `openjiuwen.core.session.checkpointer.checkpointer.CheckpointerFactory` / `CheckpointerProvider` / `CheckpointerConfig` | 按类型异步创建并设置检查点实例，见 [状态与缓存](../how-to/state-and-cache.md) |
| 图存储 | `openjiuwen.core.foundation.store.graph.base.GraphStoreFactory` | 通过 `register_backend` 注册图后端；与向量存储使用不同工厂 |
| 系统操作 | `openjiuwen.core.sys_operation.SysOperation` / `SysOperationCard`；`openjiuwen.core.sys_operation.registry.OperationRegistry` | 选择文件、Shell、代码执行实现，见 [Tools](../how-to/tools.md) |
| 沙箱 | `openjiuwen.core.sys_operation.sandbox.sandbox_registry.SandboxRegistry` | 分别注册 launcher 与 fs/shell/code provider；注册本身不创建远端环境 |

这些接口的实现职责和失败边界见 [基础设施 SPI](../spi/infrastructure.md)。
存储抽象还包括 `BaseKVStore`、`BaseMessageStore`、`BaseVectorStore`、`BaseDbStore`；
对象存储基类位于 `openjiuwen.core.foundation.store.object.base_storage_client.BaseObjectStorageClient`。
Core 检查点保存执行状态，Runtime TaskStore 保存协议任务，二者不互相替代。

## 声明式 Harness 与可替换执行后端

`openjiuwen.harness.schema.deep_agent_spec.DeepAgentSpec.build(context=None)`
可从序列化配置构建本地 DeepAgent，`BuildContext` 承载不能写入配置文件的运行对象。
工具、Rail、子 Agent 的自定义构造分别通过同模块的 `register_tool_provider`、
`register_rail_provider`、`register_subagent_provider` 注册。

另一层是跨执行后端的 `openjiuwen.harness_protocol.HarnessProtocol` 与 `HarnessProvider`。
`openjiuwen.harness_providers.factory.create_harness(manifest, *, provider=...)`
从 `AgentTemplateSpec` 或模板路径创建协议实例；`build_harness_context` 构造宿主上下文。
内置 provider 名为 `native`、`native_v2`、`claudecode`、`codex`、`dsh`，各自需要的 SDK、程序与凭据须单独准备。
宿主通过协议的 `start`、`send`、事件流和 `stop` 管理执行，按 capability 判断暂停、恢复和检查点能力。
这个协议不等同于 Runtime 的 `AgentHandler`，不能直接替换 `create_a2a_app` 的 Handler 参数。

模板、插件加载以及 Rail/Tool 元素的元数据目录也不相同：
`openjiuwen.harness.manifest.list_elements` 用于发现可构造元素，不能当成一个已经实现的通用 YAML→Agent 加载器。
具体构造和扩展方式见 [DeepAgent 指南](../how-to/deepagent.md)。

## 上下文、检索与记忆

| 入口 | 常用操作 | 用途 |
| --- | --- | --- |
| `openjiuwen.core.context_engine.ContextEngine` | 创建上下文、注册处理器、`save_contexts` | 组织本轮模型输入与持久化上下文；自定义 `ContextProcessor` 决定触发和变换 |
| `openjiuwen.core.retrieval.SimpleKnowledgeBase` / `GraphKnowledgeBase` | `add_documents`、`retrieve`、文档更新和删除 | 管理资料索引与检索；模型、切片和后端需显式装配 |
| `openjiuwen.core.memory.LongTermMemory` | `register_store`、`set_config`、`set_scope_config`、`add_messages`、`search_user_mem` | 按用户与作用域管理长期记忆 |
| `openjiuwen.core.memory.external.provider.MemoryProvider` | 经 `ExternalMemoryRail` 注入 | 把已有外部记忆服务接入 DeepAgent 的回合与工具调用 |

对象的用途、启动顺序与验证方法见 [状态与记忆](../how-to/state-and-cache.md)，
自定义实现的返回值、持久化与装配义务见 [基础设施 SPI](../spi/infrastructure.md)。

## 模型调用与多模态

`openjiuwen.core.foundation.llm.Model` 通过 `ModelClientConfig` 选择客户端与连接，
通过 `ModelRequestConfig` 设置模型及缺省请求参数。
`await model.invoke(messages, ...)` 返回模型响应，`async for chunk in model.stream(messages, ...)`
消费流；工具、采样参数、`max_tokens`、`stop`、`timeout` 等用关键字传入。
`stream` 本身是异步迭代入口，不能先 `await` 再迭代。

`generate_image`、`generate_speech`、`generate_video` 是媒体生成入口，使用相应的请求与响应类型；
是否可用取决于选择的客户端、模型及后端，不能因统一接口存在就假定所有 provider 支持全部模态。
KV cache 的 affinity、evict、offload、prefetch 同样受客户端能力限制。
需要接入新厂商时实现模型客户端 SPI，不能只给不存在的 provider 配一个名称。

## 多 Agent 协作

`openjiuwen.agent_teams` 导出 `TeamAgentSpec`、`TeamAgent`、`TransportSpec` 和 `StorageSpec`。
`TeamAgentSpec.build` 从包含 `leader` 的 Agent 配置构造团队；运行时使用团队的 `invoke/stream`，
显式协作生命周期还包括 `start/follow_up/cancel/destroy_team`。
进程内与跨进程传输、内存与持久化存储必须成套选择，见 [DeepAgent 的团队协作](../how-to/deepagent.md)。

`openjiuwen.core.multi_agent` 的 `BaseTeam/TeamCard/TeamConfig` 是另一套基础团队抽象，
不要把它的配置传给 `agent_teams.TeamAgentSpec`。Runtime 多实例托管只解决服务入口和资源共享，
也不会自动形成一个协作团队。

## 评估、优化与辅助开发

| 能力 | 公开入口 | 使用方式 |
| --- | --- | --- |
| 数据与评分 | `openjiuwen.agent_evolving` 的 `Case`、`BaseEvaluator`、`MetricEvaluator`、`Metric` | 用固定指标或模型评审评估独立样本；步骤见 [验证与评估](../how-to/verification.md) |
| Agent 优化 | 同包 `Trainer`、`Updater`、`SingleDimUpdater`、`MultiDimUpdater`、`BaseOptimizer` | 显式传入数据、评估器与更新器；`train` 为同步入口，适合独立作业 |
| Agent 生成 | `openjiuwen.dev_tools.agent_builder` 的 `AgentBuilder`、`AgentBuilderExecutor`、`AgentBuilderFactory` | 辅助构造 Agent/Workflow；生成结果仍需验收后再服务化 |
| Prompt 与技能评估 | `openjiuwen.dev_tools.prompt_builder` 的 `MetaTemplateBuilder`、`FeedbackPromptBuilder`、`BadCasePromptBuilder`；`openjiuwen.dev_tools.skill_evaluator.SkillEvaluator` | 根据模板、反馈或失败样例改进提示并验证技能 |
| Harness 迭代优化 | `openjiuwen.rsi.AutoHarnessOrchestrator` | 在独立工作区执行有预算约束的优化；不属于在线请求的默认生命周期 |
| 能力指纹与组合 | `openjiuwen.symphony` 的 `FingerprintService`、`OrchestrationService`、`SymphonyRuntime` | 从能力清单构建指纹和图产物，再进行规划与观察；见 [DeepAgent 指南](../how-to/deepagent.md) |

这些能力可按需启用。优化检查点保存的状态取决于具体 Updater，
不能承诺任何优化器都能完整恢复；强化学习相关功能另有训练环境与依赖要求。

## 不要这样做

| 反模式 | 为什么错误 | 替代 |
|---|---|---|
| 在 runtime Handler 内重写 ReAct 循环 | 丢失 agent-core 的模型、Tool、Rail 和会话语义 | 在 `agent/` 使用 `ReActAgent` |
| REST 路由直接调用 Agent 并拼 JSON | 绕过统一取消、Task、终答和错误投影 | `AgentCoreHandler` → runtime 组合根 |
| 只创建 `AgentCard` 不注册 Runner | 服务根据 id 无法找到 Agent | 启动阶段通过 `Runner.resource_mgr` 注册 |
| 直接把 `OutputSchema` 返回给客户端 | 客户端看到框架私有字段，协议无法兼容 | 经 adapter 转成 `QueryChunk` |
| 把 DeepAgent 的 Workspace/TaskLoop 复制到 runtime | 两套生命周期和状态语义会分叉 | 使用 agent-core/harness 原生能力 |
| 把密钥硬编码在 `ReActAgentConfig` | 泄漏凭据且无法按环境部署 | 环境变量或 secret provider |

## API 锚点（包内符号，按依赖可查）

| 符号 | 模块 |
|---|---|
| `AgentCard` / `ReActAgent` / `ReActAgentConfig` | `openjiuwen.core.single_agent` |
| `ToolCard` / `LocalFunction` / `RestfulApi` | `openjiuwen.core.foundation.tool` |
| `Model` / `ModelClientConfig` / `ModelRequestConfig` | `openjiuwen.core.foundation.llm` |
| `Workflow` / `WorkflowCard` / `Start` / `End` / `LLMComponent` / `ToolComponent` / `BranchComponent` / `QuestionerComponent` | `openjiuwen.core.workflow` |
| `create_deep_agent` / `DeepAgent` | `openjiuwen.harness` |
| `TaskCompletionRail` / `TaskPlanningRail` / `HeartbeatRail` | `openjiuwen.harness.rails` |
| `AgentRail` / `ForceFinishRequest` | `openjiuwen.core.single_agent.rail` |
| `Runner`（`resource_mgr`、`run_agent_streaming`、`run_workflow_streaming`） | `openjiuwen.core.runner` |
| `OutputSchema` | `openjiuwen.core.session.stream` |
| `create_agent_session` | `openjiuwen.core.session.agent` |

版本口径见[兼容性基线](../compatibility.md)。升级后必须重做导入检查与装配门禁。

## See also

- [Python API 总览](overview.md)
- [开发并运行第一个 Agent Quick Start](../quick-start/build-first-agent.md)
- [Agent 开发路径](../how-to/agent-development-path.md)
- [ReAct 指南](../how-to/react-agent.md)、[Workflow 指南](../how-to/workflow-agent.md)、[DeepAgent 指南](../how-to/deepagent.md)
- [Runtime 公开接口](agent-runtime-python.md)
- [项目规范](../conventions/project-conventions.md)
