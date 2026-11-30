---
title: DeepAgent 指南
description: DeepAgent 目标导向任务循环的创建与装配——HarnessFactory 工厂、TaskCompletionRail 完成判定、工作区与受限文件工具、与 ReAct 的行为对照
audience: ai-coding
status: verified
examples:
  - examples/deepagent
snippets:
  - snippets/deepagent-subagents.java
---

# DeepAgent 指南

DeepAgent 在 ReActAgent 基础上叠加 **TaskLoop 任务循环**、**Workspace 工作区**与 SubAgent 委派能力，
适合「目标导向」的多步骤任务——交付物不是本次响应，而是工作区中持续维护的文件。
本页程序化装配使用工厂 `HarnessFactory.createDeepAgent(...)`，
服务化用库存 `JiuwenCoreAgentHandler` 直接托管。

## 适用场景 / 不适用场景

| | |
| --- | --- |
| ✅ 适用 | 目标导向任务：持续维护工作区交付物（文档/报告/代码），增量请求只更新受影响部分 |
| ✅ 适用 | 复杂多步骤任务：LLM 拆解任务、多轮工具调用，由完成判定 Rail 决定何时收尾 |
| ❌ 不适用 | 单次开放式问答——用 [ReActAgent](react-agent.md)（接入成本更低） |
| ❌ 不适用 | 流程确定、步骤可枚举的任务——用 [WorkflowAgent](workflow-agent.md)（确定性控制流） |

### 与 ReActAgent 的行为对照（同一请求两轮后的可观察差异）

| 对比项 | ReActAgent | DeepAgent |
| --- | --- | --- |
| 对准对象 | 当前请求 | 持续维护交付物的目标 |
| 本次交付 | HTTP 响应中的完整结果 | 工作区中的文件 + 响应中的完成说明 |
| 收到增量修改 | 结合会话上下文重新生成完整回答 | 读取已有文件，只更新受影响的事实并复查 |
| 可观察位置 | `/v1/query` 的 `result.content` | HTTP 简短结果 + 工作区目录 |

注：区别不在「有无上下文」——同一 `conversation_id` 下 ReActAgent 也能利用会话上下文；
区别在于交付物形态（本次响应 vs 工作区文件）。

## 最小完整示例

完整代码在 **[examples/deepagent/](../examples/deepagent/)**，按 `agent/`、`service/`、`resources/`
分层：`DeepAgentDefinition.java` / `WorkspaceFileTools.java` / `DeepAgentApplication.java` /
`DeepAgentRuntimeConfiguration.java` / `application.yml`。闭环能力：任务循环 → 受限文件工具维护交付物 → 完成判定 → 托管 + A2A 暴露。
可选 SubAgent 不修改完整骨架，按需将片段作为新增代码并入 Agent 定义：

| 工件 | 操作 | 目标位置 |
| --- | --- | --- |
| `deepagent-subagents.java` | 新增或合并 | `agent/` 中的 SubAgent 配置代码；按当前发布件替换工厂名称和参数 |

核心接线摘录：

```java
@Bean(destroyMethod = "close")
DeepAgent notesDeepAgent(/* LLM 与工作区配置注入 */) {
    TaskCompletionRail completionRail = new TaskCompletionRail(
            "持续维护工作区交付物……；当前请求如下：\n{query}",   // {query} 会被当前请求替换
            "ARTIFACTS_READY", 1, false, 3, 300.0, List.of());
    DeepAgentConfig config = DeepAgentConfig.builder()
            .systemPrompt("...").maxIterations(8)
            .enableTaskLoop(true).completionTimeout(300.0)
            .workspacePath(root.toString()).language("cn").restrictToWorkDir(true)
            .tools(WorkspaceFileTools.create(root))     // 受限文件工具（读/写/列）
            .rails(List.of(completionRail))
            .model(Map.of("model", modelName, "temperature", 0.1, "top_p", 0.8))
            .backend(Map.of("provider", "OpenAI", "api_key", apiKey,
                    "api_base", apiBase, "verify_ssl", true, "timeout", 120L))
            .build();
    Workspace workspace = Workspace.builder()
            .rootPath(root.toString()).language("cn").build();
    DeepAgent agent = HarnessFactory.createDeepAgent(card, config, workspace);
    agent.ensureInitialized();
    return agent;
}

@Bean
AgentHandler deepHandler(DeepAgent notesDeepAgent) {
    return new JiuwenCoreAgentHandler(notesDeepAgent);
}
```

启动后获得：REST `POST /v1/query`、A2A skill `maintain_artifacts`，全部由框架提供。

## 能力点逐个展开

### 创建：HarnessFactory 工厂

`HarnessFactory.createDeepAgent(card, config, workspace)` 一次完成内部装配：Workspace 解析与初始化、
默认 Rail 注入（`SecurityRail`；开启 TaskLoop/TaskPlanning 时追加 `TaskCompletionRail`/
`TaskPlanningRail`）、`addGeneralPurposeAgent(true)` 时注入通用子代理、工具实例注册。
只调用 `new DeepAgent(...)` 不会获得工厂的完整默认装配。本页使用工厂后调用 `agent.ensureInitialized()`；
DeepAgent 持有工作区资源，Bean 声明 `destroyMethod = "close"` 随容器释放。
HarnessConfig 的配置转换、工厂创建及当前装配边界见 [HarnessConfig 指南](harness-config.md)。

### 任务循环与完成判定（TaskCompletionRail）

TaskLoop 让 Agent 围绕「任务是否完成」多轮迭代而非一轮即返。`TaskCompletionRail` 是完成判定器：

- **指令模板**：第一个参数为任务指令，`{query}` 占位符会被当前请求文本替换；
- **完成信号**：第二个参数为 completion promise——LLM 确认交付物就绪后发出该信号，循环才收尾；
- **护栏**：`maxRounds`（最大任务轮次）与 `Double timeoutSeconds`（秒）限制任务循环；
  当前发布构件提供 0/2/4/7 参构造，七参依次为任务指令、完成信号、确认次数、是否允许信号详情、
  最大轮次、超时秒数、`StopConditionEvaluator` 列表。末位可传 `List.of()`。

### Rail 与会话执行层次

普通 `AgentRail` 经 `DeepAgentConfig.rails(...)` 注册到内部 ReActAgent；
`DeepAgentRail` 继承 `AgentRail`，参与 Harness 外层 invoke/任务迭代，并桥接内部模型和工具事件。
也可在服务接流量前调用 `agent.registerRail(deepAgentRail).join()`。
外层轮后回调覆写 `afterTaskIteration(CallbackContext)`；完整签名与触发边界见 [Rail 指南](rails.md)。

回调通过 `AgentSessionApi` 读取会话，实际实现可能是 `DeepAgentSession`。
框架负责有效会话的环境、租户、状态提交和流收尾；应用沿既有 Runner/DeepAgent 入口执行并验证结果。
环境保持顶层浅拷贝语义，避免自行增加统一深拷贝、环境搬运或自定义流收尾补丁。

### 工作区与受限文件工具

- `workspacePath(...)` + `Workspace.builder().rootPath(path).language(language).build()` 声明工作区根目录；
  `restrictToWorkDir(true)` 约束框架自带文件操作不越界。
- 工作区链接在 Workspace 实例上通过 `linkTeam(String teamId, String targetPath)` 或
  `linkWorktree(String slug, String targetPath)` 创建，按用途选择入口并校验目标路径。
- **业务文件工具建议自行收口**：示例 `WorkspaceFileTools` 只放行工作区根目录下的 `.md` 文件，
  对标准化路径做 `startsWith(root)` 边界检查——与 `restrictToWorkDir` 构成「可写范围」双保险。
  工具本体仍是 `ToolCard` + `LocalFunction`，经 `DeepAgentConfig.tools(...)` 传入
  （区别于 ReActAgent 的两步注册，DeepAgent 的工具由工厂装配时注册）。

### SubAgent 委派（进程内）

主 Agent 可把子任务委派给**同进程**的 SubAgent 执行。声明即启用——
`DeepAgentConfig.subagents(...)` 传入 `SubAgentConfig` 列表。为避免把可选委派混入基础闭环，
完整可复制类见 [snippets/deepagent-subagents.java](../snippets/deepagent-subagents.java)，
在主配置中叠加：

```java
.subagents(DeepAgentSubagents.reviewer())
```

机制链（均由 `HarnessFactory.createDeepAgent` 装配，不要手工复刻）：

1. `subagents` 非空 → 自动注入 `SubagentRail`（`enableAsyncSubagent(true)` 时改注
   `SessionRail`，异步委派）；
2. Rail 向主 Agent 注册 `task_tool`：LLM 以子代理的 `agentCard.name`（大小写不敏感）
   指定委派对象；
3. 未声明的 name 抛 `IllegalArgumentException`（Unsupported subagent type）——能委派
   谁完全由声明清单决定；
4. 子代理经 `HarnessFactory` 实例化：`model` / `backend` / `promptMode` 缺省继承主
   Agent，工作区按 `SubAgentConfig.workspacePath` 或会话子目录解析；`executionMode`
   默认 `"ephemeral"`。

`addGeneralPurposeAgent(true)` 会在清单头部再注入一个通用子代理（继承主 Agent 的
systemPrompt / 工具 / rails 与模型配置），兜底未特化的子任务。

- **与 A2A 的分工**：SubAgent 是进程内委派，共享主 Agent 的模型配置与工作区；跨进程、
  跨服务的智能体互调走 [A2A](a2a.md)。本 SPEC 当前覆盖的内置声明式 SubAgent 机制由 DeepAgent 提供。
- **特化 SubAgent 工厂与正确/错误对照**见 [SubAgent 指南](subagents.md)；
  工厂 `createXxxAgent(...)` 返回的 DeepAgent 实例也可直接放入 `subagents(...)` 清单。

### 模型配置：单模型与多模型

`model(...)` 传请求侧参数（`model`/`temperature`/`top_p`），`backend(...)` 传客户端连接参数
（`provider`/`api_key`/`api_base`/`verify_ssl`/`timeout` 秒）。键名同时兼容 camelCase
（`topP`/`apiBase`/`verifySsl`）。

如果一个 DeepAgent 需要在不同请求中使用不同模型，可改用 `DeepAgentConfig.modelConfigs`：为每个模型添加一个 `ModelConfigEntry`，用 `modelId` 标识，并将一个条目标为默认模型。请求处理时在 `AgentCallbackContext` 设置 `dynamicModelId`，框架会按这个 ID 选择已注册模型；不设置时继续使用默认模型。单模型可使用 `model`/`backend` 配置。

运行期增删或更新模型时，通过 `ModelMgr`/`ResourceMgr` 的模型管理方法操作，并保持模型 ID 唯一。动态模型配置的完整入口面向 DeepAgent；其他 Agent 只有在接入同一模型解析链路后才能使用，不能仅凭配置字段就启用这项能力。

### 任务清单存储

开启 TaskPlanning 后，DeepAgent 用 `TodoStorage` 保存按 session 划分的任务清单。
`DeepAgentConfig.todoStorageType` 默认 `file`；生产多副本可选择 `kv` 或实现
`TodoStorageProvider`，通过 `TodoStorageFactory`/`ServiceLoader` 注册。Todo 只保存任务规划状态，
不能替代 Session、Checkpointer 或长期 Memory；扩展义务见[基础设施 SPI](../spi/infrastructure.md)。

## 配置项参考

- **spring.application.name**：本服务 A2A 卡片的 `name` 来源；调用方若通过 `remote-agents` 自动注入本 Agent，其 `name` 必须与该值相等。
- **openjiuwen.service.agent-id**：agent 路由标识。
- **openjiuwen.service.a2a.streaming**：A2A 侧流式开关。
- **openjiuwen.service.a2a.skills[]**：暴露给远端的 skill（`id` / `name` / `description` / `tags`）。
- **业务前缀（示例为 deep.\*）**：LLM 的 api-key / api-base / model-name 与 workspace-path，走环境变量占位。

## 坑位与排错

> ⚠️ **完成信号永远不发 → 撞 maxRounds/超时**：promise 字符串要在 system prompt 中明确告知 LLM
> 「何时、以何种形式发出」，否则任务循环以护栏收尾、表现为响应只说明中途状态。

> ⚠️ **工作区路径写相对目录**：相对路径随启动目录漂移。示例统一 `toAbsolutePath().normalize()`
> 后再传给 config 与工具；多实例部署时每个实例用独立工作区目录。

> ⚠️ **只 new、未完成装配**：不能把构造成功等同于默认 Rail、工具和资源均已就绪。
> 本页代码使用 `HarnessFactory.createDeepAgent(...)`；采用 HarnessConfig 时先转换配置，再通过工厂创建并验收。

> ⚠️ **A2A name 一致性**：A2A 卡片 `name` 取自 `spring.application.name`。调用方若通过
> `remote-agents` 自动注入本 Agent，其 `remote-agents[].name` 必须与该值相等（见 [a2a.md](a2a.md)）。

## 端到端校验

1. 启动示例（`DeepAgentApplication`），确认日志中 handler 注册成功。
2. 第一轮（创建交付物）：

```bash
curl -X POST http://localhost:18092/v1/query \
  -H 'Content-Type: application/json' \
  -d '{"message": "整理本周进展：完成登录；支付偶发超时待排查", "conversation_id": "c1", "stream": false}'
```

预期：`result.content` 简述创建了哪些文件；工作区目录（默认 `./data/deep-workspace/`）出现 `.md` 交付物。

3. 第二轮（同一 `conversation_id` 发增量修改，如「支付排查截止时间改为本周五」）：
   预期交付物**局部更新**且未变化内容保留（可用 `read_file` 工具语义对照文件内容）。
4. 完成判定建议写成单测（断言 promise 发出前循环不退出、maxRounds 兜底生效），
   避免靠人肉启动验证。
5. 对 invoke 和 stream 分别验证环境、租户、状态和流结束；连续执行两轮，确认下一轮仍能保存状态和正常结束。
6. 在任务循环及子 Agent 中触发中断，确认及时返回并从正确待决项恢复，前序副作用不重复。
7. 使用外层和内层 Rail 记录回调次数；显式使用 Workspace 链接时校验链接仍指向预期目标。

## API 锚点

- Agent：`com.openjiuwen.harness.deep_agent.DeepAgent`、`com.openjiuwen.harness.factory.HarnessFactory`、`com.openjiuwen.harness.schema.config.DeepAgentConfig`、`com.openjiuwen.harness.workspace.Workspace`
- 任务循环：`com.openjiuwen.harness.rails.TaskCompletionRail`（`{query}` 占位、promise、maxRounds/timeoutSeconds）
- 执行扩展：`com.openjiuwen.harness.rails.DeepAgentRail` / `CallbackContext`、`com.openjiuwen.harness.deep_agent.DeepAgentSession`
- 工具：`com.openjiuwen.core.foundation.tool.ToolCard` / `...tool.function.LocalFunction`（经 `DeepAgentConfig.tools(...)` 装配）
- 任务清单：`com.openjiuwen.harness.tools.TodoStorage` / `TodoStorageProvider` / `TodoStorageFactory`
- 动态模型：`com.openjiuwen.harness.schema.config.ModelConfigEntry`、`com.openjiuwen.core.singleagent.rail.AgentCallbackContext`、`com.openjiuwen.core.runner.resourcemanager.ModelMgr`、`ResourceMgr`
- 托管：`com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler`
- 完整示例：[../examples/deepagent/](../examples/deepagent/)（本工程自有）

## See also

- [ReAct Agent 指南](react-agent.md)：单轮推理循环 Agent（含与 DeepAgent 的行为对照表）
- [SubAgent 指南](subagents.md)：DeepAgent 创建与 SubAgent 体系的正确/错误对照
- [agent-core-java 接口文档](../api/agent-core-java.md)：DeepAgent 与 Harness API
- [HarnessConfig](harness-config.md)：用独立 YAML 显式构造 DeepAgent
- [examples/deepagent/](../examples/deepagent/)：本文引用的完整示例代码
