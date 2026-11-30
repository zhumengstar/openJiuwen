---
title: Agent Rail 与工具中断拦截
description: 用 AgentRail 实现执行回调，用 BaseInterruptRail 或内建 AskUserTool/AskUserRail 建立工具审批与结构化追问
audience: ai-coding
status: verified
snippets:
  - snippets/custom-rail.java
  - snippets/tool-interrupt-rail.java
  - snippets/ask-user-interrupt.java
---

# Agent Rail 与工具中断拦截

Rail 是 core Agent 执行链上的横切回调，适合护栏、观测、重试、受控收尾和工具审批。普通回调继承 `AgentRail`；需要暂停并等待外部输入时继承 `BaseInterruptRail`。Rail 不是 Tool，也不是 runtime `AgentHandler`。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | 在模型或工具调用前后记录、校验、重试、引导或提前结束 |
| ✅ 适用 | 高风险工具执行前暂停，恢复后批准或拒绝本次调用 |
| ✅ 适用 | 信息不足时由模型调用 `ask_user`，暂停当前执行点并发出结构化追问 |
| ❌ 不适用 | 实现业务动作本身——应写 Tool |
| ❌ 不适用 | 改写 HTTP/A2A 协议——应写或复用 runtime adapter/handler |
| ❌ 不适用 | WorkflowAgent DAG 节点拦截——WorkflowAgent 不走 AgentRail 回调链 |

## 最小装配契约

普通护栏复制 [custom-rail.java](../snippets/custom-rail.java)；工具审批复制 [tool-interrupt-rail.java](../snippets/tool-interrupt-rail.java)；模型主动追问复制 [ask-user-interrupt.java](../snippets/ask-user-interrupt.java)。这些片段都是新增 Java 类，不是可独立启动的工程：

| 工件 | 操作 | 目标位置 |
| --- | --- | --- |
| `custom-rail.java` | 新增 | `agent/FinalAnswerGuardRail.java` |
| `tool-interrupt-rail.java` | 新增 | `agent/ConfirmToolExecutionRail.java` |
| `ask-user-interrupt.java` | 新增 | `agent/AskUserInterruptSupport.java`；再按下文分别注册 ToolCard 与执行体 |

注册入口按 Agent 类型区分：

```java
// ReActAgent / BaseAgent
reactAgent.registerRail(new FinalAnswerGuardRail(List.of("敏感词")));

// DeepAgent：在 HarnessFactory.createDeepAgent(...) 前声明初始 Rail
DeepAgentConfig config = DeepAgentConfig.builder()
        .rails(List.of(new ConfirmToolExecutionRail()))
        .build();
```

DeepAgent 本身不是 BaseAgent 子类，但提供 `registerRail(DeepAgentRail)`，返回
`CompletableFuture<Void>`。普通 `AgentRail` 经配置装配到内部 ReActAgent；
`DeepAgentRail` 则参与外层 Harness 回调，并桥接内部模型/工具事件。注册应在服务接流量前完成。

## 能力点逐个展开

### 1. AgentRail 回调面

当前发布构件的回调均返回 `void`：

- invoke：`beforeInvoke` / `afterInvoke`；
- 模型：`beforeModelCall` / `afterModelCall` / `onModelException`；
- 工具：`beforeToolCall` / `afterToolCall` / `onToolException`；
- 任务迭代声明：`beforeTaskIteration` / `afterTaskIteration`，实际触发取决于执行路径；
- 生命周期：`init` / `uninit`。

`AgentCallbackContext.getInputs()` 随事件类型变化；例如模型事件可转为 `ModelCallInputs`。
`InvokeInputs`、`ToolCallInputs` 使用无参构造和 setter；`query`、`toolCall`、`toolMsg`
等字段返回 `Object`，调用类型专用方法前先做 `instanceof` 判断。`ModelCallInputs.builder()`
仍可用，`tools` 为 `List<Object>`，不得假设所有元素都是同一工具类型。
`context.getSession()` 返回 `AgentSessionApi`，环境通过 `getEnvs().get(key)` 读取。
控制方法包括 `requestForceFinish(Map)`、`requestRetry(delaySeconds)` 与 `pushSteering(message)`。

如果只需监听一个事件，可直接用 `BaseAgent.registerCallback(event, callback, priority)` 注册
`AgentCallback`。它的 `handle(...)` 返回 `CompletionStage<Void>`；而 `AgentRail` 的高层 override 仍返回 `void`，框架会负责适配。实现自定义 Rail/Callback 时的职责与测试要求见[能力 Provider 与执行扩展 SPI](../spi/capabilities.md)。

只有需要跨 `Model`、`Tool`、`Workflow` 统一事件过滤、重试、超时或 transform 时，才使用 `DecoratorFramework` / `AsyncCallbackFramework` 并在启动阶段设置全局 framework。单个 Agent 的回调不要通过全局 framework 实现。

### 2. DeepAgentRail 与外层任务回调

`com.openjiuwen.harness.rails.DeepAgentRail` 继承 `AgentRail`，保留
`priority()` / `getPriority()` 的兼容桥接。模型和工具事件可覆盖接收 `AgentCallbackContext`
的 hook，也可使用其 `CallbackContext` 兼容 hook；同一事件不要依赖两套 hook 重复执行。

DeepAgent 外层 `beforeInvoke/afterInvoke` 和任务迭代回调使用
`com.openjiuwen.harness.rails.CallbackContext`。任务循环完成一轮时调用
`afterTaskIteration(CallbackContext)`；不能仅因基类声明了 `beforeTaskIteration` 就假设所有
路径都会触发它。任务层扩展继承 `DeepAgentRail`。

solution 的 react-rails 还可以通过构造器或 Builder 注入 `CriteriaVerifier`、`ConvergenceEvaluator` 和 `SubAgentExecutor`。它们是验证、分支收敛和子目标执行策略，不通过 `registerRail(...)` 或 `ServiceLoader` 发现。

### 3. BaseInterruptRail 的三种决策

`resolveInterrupt(context, toolCall, resumeInput)` 返回 `InterruptDecision`：

- `interrupt(InterruptRequest)`：首次命中工具时暂停并携带提示/上下文；
- `approve()` / `approve(String newArgs)`：恢复后放行工具；后者替换工具参数 JSON 字符串；
- `reject(value)`：恢复后拒绝，并把替代结果送回执行链。

`ToolCall.getArguments()` 返回 JSON 字符串，不是 `Map`；若要读取字段，显式选用项目已有 JSON 库解析。
最小片段把原始字符串写入中断请求扩展字段。`InterruptRequest` 使用无参构造或
`new InterruptRequest(message, payloadSchema, autoConfirmKey)`，通过 `putExtraField(key, value)`
写入附加信息；请求 ID 使用扩展字段 `interrupt_id`。直接序列化时扩展字段展开在 JSON 顶层，
基础字段为 `message`、`payload_schema`、`auto_confirm_key`、`ui_options`。
REST/A2A 的外层投影另见 [Runtime API](../api/agent-runtime-java.md)。

需要定制回复解析时，覆盖 `getUserInput(AgentCallbackContext, ToolCall)` 并保留 `@Override`；
通常直接使用基类解析，再在 `resolveInterrupt` 中判断批准或拒绝即可。

#### 状态结构与回复归属

`ToolInterruptionState.interruptedTools` 为 `Map<String, ToolInterruptEntry>`，键是外层
`toolCallId`；每个 entry 的 `interruptRequests` 又是以 `interruptId` 为键的
`Map<String, InterruptRequest>`。按两个 ID 定位或遍历两层 Map，不能只处理第一个 value。
多层调用中两个 ID 可以不同。状态键常量使用 `InterruptConstants.INTERRUPTION_KEY` 和
`RESUME_USER_INPUT_KEY`。

框架用 `pendingRailIds` 记录各调用正在等待的 Rail，并保存已完成决策。正常流程交给
`BaseInterruptRail` 管理；自行构造测试状态或恢复适配器时，应保留两层 ID、待决 Rail 身份和
已完成决策。同一类 Rail 有多个实例时，覆盖 `railId()` 提供稳定且不同的身份。
自定义解析器必须区分按 ID 的回复与原始输入，缺少当前调用的答案时保持待决，不能把其他调用的
回复或业务 metadata 当成确认。checkpoint 持久化与恢复见 [中间件配置](middleware.md)。

片段只接受 `approve/yes` 或 `reject/no` 字符串，其他输入继续中断。多工具定向回复使用
`new InteractiveInput()` 后按 `toolCallId` 调用 `update(...)`；不要把任意 Map 当成严格路由的回复容器，
因为基类在 Map 缺少当前调用 ID 时会把整个 Map 作为原始输入交给自定义解析器。


<a id="ask-user-interrupt"></a>
### 4. AskUserTool + AskUserRail：模型主动发起结构化追问

当前发布构件已经提供 `ask_user` 的工具和中断 Rail，**不要为通用追问重新实现一个
`BaseInterruptRail` 子类**：

```java
AskUserBinding askUser = AskUserInterruptSupport.attach(reactAgent, "cn");

// service/：与其他 ReAct 工具一样注册执行体
Runner.resourceMgr().addTool(askUser.tool(), List.of(askUser.agentId()), true);
```

`AskUserInterruptSupport` 的完整类见
[ask-user-interrupt.java](../snippets/ask-user-interrupt.java)。它使用当前发布构件中的：

- `com.openjiuwen.harness.tools.AskUserTool`：向模型暴露名称为 `ask_user` 的
  ToolCard；框架通过 ToolCard 提供 `questions` 输入契约；
- `com.openjiuwen.harness.rails.interrupt.AskUserRail`：首次工具调用生成
  内嵌类 `AskUserRail.AskUserRequest`，恢复后把人工答案作为该次工具调用的结果送回 Agent 继续推理；
- ReAct/BaseAgent 需要同时装配 `AskUserTool` 与 `AskUserRail`，并遵守 Tool 的两步注册：
  语义层把 ToolCard 加入 AbilityManager，runtime 层把执行体加入 ResourceMgr。

System prompt 只需说明业务触发条件，例如“缺少必要信息时调用 `ask_user`，不要自行猜测”；
不要再定义一个同名 `ask_user` Tool，也不要复制框架内部的 questions Schema。

DeepAgent 不使用上述 BaseAgent helper；配置 `AskUserRail` 后，其初始化会创建并注册
`AskUserTool(language, agentId)`，无需再重复配置同名工具：

```java
DeepAgentConfig config = DeepAgentConfig.builder()
        .rails(List.of(new AskUserRail()))
        .build();
```

#### 普通多轮澄清与中断追问如何选择

不要固定把任一方案标成无条件“推荐”。先判断调用方是要“下一轮重新推理”，还是要“保留当前待决执行点并恢复”。

| 目标 | 选择 |
| --- | --- |
| 本轮先返回一句自然语言问题，下一轮基于同一 `conversation_id` 重新推理 | 普通多轮澄清 |
| 保留当前待决工具调用，以结构化中断帧等待外部输入后从执行点继续 | `AskUserTool` + `AskUserRail` |
| core SDK 直连 Runner，调用方能够提交 `InteractiveInput` | 优先使用 AskUser 中断；可按 `toolCallId` 提交结构化回答 |
| 使用推荐 runtime 的公共 REST `/v1/query` | 两种方式都可闭环；恢复仍提交同一 `conversation_id` + 下一条 `message` |

> **`/v1/query` 不需要独立 `resume` 接口。** runtime 用 `conversation_id` 选择 Core
> Session。若该 Session 没有待决 `ToolInterruptionState`，本次 `message` 作为普通
> `UserMessage` 进入会话上下文；若存在待决工具中断，Core 将本次输入送入恢复路径，
> `BaseInterruptRail` / `AskUserRail` 可以消费原始字符串，原执行链从中断点继续。
> 不要求调用方先把字符串转换成 `InteractiveInput`。
>
> ⚠️ **边界**：同一 Session 的待决工具中断会优先消费下一条消息；若要放弃中断并开始新
> 问题，应结束或重置原 Session，而不是继续复用该 `conversation_id`。当一次中断包含多个
> 待决工具时，普通 String 会被应用到全部待决 `toolCallId`；若各工具需要不同回答，应由
> SDK 调用方提交结构化 `InteractiveInput`。当前公共 REST `QueryRequest` 没有公开
> `toolCallId → answer` 的结构化字段。

SDK 对单层工具中断可用 `new InteractiveInput()`，再调用 `update(toolCallId, answer)`。
只有明确希望所有待决项消费同一原始输入时才使用 `new InteractiveInput(rawAnswer)`。
同一次 `ask_user` 含多个问题时，使用 `AskUserRail.AskUserPayload` 的问题文本到答案映射；
普通字符串只回答其中第一个问题。`ToolCallInterruptRequest` 上的 questions 从
`getExtraFields().get("questions")` 读取。

## 配置项参考

Rail 通常由 Java 代码装配，没有统一 YAML。高风险工具名清单、关键词、阈值等可从应用配置读取后传给构造器；不要让 Rail 自己读取 Spring 环境。中断跨请求/跨进程恢复依赖 checkpointer，见 [中间件指南](middleware.md)。

## 坑位与排错

> ⚠️ **回调返回类型**：`AgentRail` 回调返回 `void`，覆写时保持相同签名。

> ⚠️ **混用外层与内层 Rail**：`DeepAgent.registerRail(...)` 接收 `DeepAgentRail`。
> 普通 `AgentRail` 用 `DeepAgentConfig.rails(...)` 配置到内部 ReActAgent；外层任务回调要使用正确的 `CallbackContext` 签名。

> ⚠️ **把 arguments 当 Map**：`toolCall.getArguments().get("x")` 无法编译；它返回字符串。

> ⚠️ **把中断只写在 Handler**：Handler 层 if-else 无法复用 Agent 的待决中断与恢复语义，应把工具级决策放到 BaseInterruptRail。

> ⚠️ **AskUser 类型与构造方式**：工具使用 `com.openjiuwen.harness.tools.AskUserTool`，
> 构造器为无参或 `(String language, String agentId)`；请求类型位于 `AskUserRail.AskUserRequest`。

## 端到端校验

1. 使用 `agent-core-java` 推荐版本对三个 Java snippet 执行 `mvn compile`。
2. 普通 Rail：构造一个终态 `AssistantMessage`，断言命中规则时 context 收到 force-finish 请求。
3. 中断 Rail：首次输入为空时保持中断；以 `approve/yes` 恢复后放行，`reject/no` 返回拒绝结果；
   缺失、不匹配或无法识别的回复继续等待。经 `beforeToolCall` 验证时，中断表现为 `ToolInterruptException`。
4. AskUser：断言 ToolCard 名称为 `ask_user`，首次调用得到携带 questions 的
   `AskUserRequest`，以字符串或 `AskUserPayload` 恢复后得到工具结果并继续推理。
5. 服务化场景启用 checkpointer：先触发 `type=interrupt`，再以同一
   `conversation_id` 和下一条 `message` 恢复，确认从待决工具调用继续且不会重新执行前序副作用；
   另校验换用新 `conversation_id` 不会误恢复原 Session。
6. 验证两个待决工具、同工具的多 Rail、子 Agent 中断、错误 ID、缺失答案和重复提交；
   断言回复只由对应待决项消费，已完成的审批和业务副作用不会因恢复而重复执行。
7. 分别记录 DeepAgent 外层 invoke/任务迭代和内部模型/工具事件的顺序、次数，防止重复注册。

## API 锚点

- `com.openjiuwen.core.singleagent.rail.AgentRail`
- `com.openjiuwen.core.singleagent.rail.AgentCallbackContext`
- `com.openjiuwen.core.singleagent.rail.ModelCallInputs`
- `com.openjiuwen.harness.rails.DeepAgentRail`
- `com.openjiuwen.harness.rails.CallbackContext`
- `com.openjiuwen.harness.rails.interrupt.BaseInterruptRail`
- `com.openjiuwen.harness.rails.interrupt.InterruptDecision`
- `com.openjiuwen.harness.tools.AskUserTool`
- `com.openjiuwen.harness.rails.interrupt.AskUserRail`
- `com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserPayload`
- `com.openjiuwen.core.singleagent.interrupt.InterruptRequest`
- `com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest`
- `com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState`
- `com.openjiuwen.core.singleagent.interrupt.ToolInterruptEntry`
- `com.openjiuwen.core.singleagent.interrupt.InterruptConstants`
- `com.openjiuwen.core.session.interaction.InteractiveInput`
- `com.openjiuwen.core.foundation.llm.schema.ToolCall`
- `com.openjiuwen.core.singleagent.rail.AgentCallback`
- `com.openjiuwen.core.singleagent.rail.AgentCallbackEvent`
- `com.openjiuwen.core.runner.callback.DecoratorFramework`
- `com.openjiuwen.core.runner.callback.AsyncCallbackFramework`
- `com.openjiuwen.agents.reactrails.verification.CriteriaVerifier`
- `com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator`
- `com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor`

## See also

- [Tool 定义与跨 Agent 类型注册](tools.md)
- [DeepAgent 指南](deepagent.md)
- [中间件配置](middleware.md)
- [agent-core-java 接口文档](../api/agent-core-java.md)
- [能力 Provider 与执行扩展 SPI](../spi/capabilities.md)
