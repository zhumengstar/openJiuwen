# v0.1.3 不兼容变更说明

本文说明 agent-core-java 从 **0.1.16 升级至 0.1.17** 时的主要不兼容变更与迁移方式，供 agent-solution 下游应用及自定义扩展开发者参考。

适用对象：直接依赖 `com.openjiuwen:agent-core-java` 的 Java 应用、扩展库和插件开发者。本文列出已确认的主要不兼容点及其迁移方式，并非全部公开 API 的兼容性清单。

## 1. 升级影响概览

**0.1.17 包含源码和二进制不兼容变更。升级依赖后，需要按项目实际使用的 API 修改源码，并重新编译相关扩展库和插件。仅替换 Core JAR 可能导致类找不到、方法找不到或类/接口不匹配。**

| 如果项目使用了…… | 主要影响 | 迁移入口 |
| --- | --- | --- |
| `Session`、`AgentSessionApi`，或手动创建会话 | 会话接口重组，原构造方式失效 | 第 2 节 |
| 自定义 Rail、手动构造回调输入 | 输入字段与构造方式变化，部分回调签名变化 | 第 3 节 |
| 用户确认、工具中断、子 Agent 中断与恢复 | 请求字段、状态结构和回复归属变化 | 第 4 节 |
| `Model.invoke()` 或自定义模型客户端 | 参数顺序、返回类型和客户端包路径变化 | 第 5 节 |
| `AskUserTool`、`AskUserRequest`、`SkillUseRail`、Workspace 链接 | 类位置、构造参数或配置入口变化 | 第 6 节 |
| DeepAgent、流式执行或会话级沙箱 | 需要验证状态传递、流关闭和会话隔离 | 第 7 节 |

生产代码、测试代码、模型 stub，以及独立发布的扩展 JAR 都需要纳入迁移。

## 2. 会话接口迁移

以下会话类型均位于 `com.openjiuwen.core.session` 包。

### 2.1 方法参数：Session → AgentSessionApi

涉及位置：使用 `Session` 作为参数、返回值、泛型或 mock 类型的代码。

```java
// 0.1.16
import com.openjiuwen.core.session.Session;
void handle(Session session) { ... }

// 0.1.17
import com.openjiuwen.core.session.AgentSessionApi;
void handle(AgentSessionApi session) { ... }
```

`Session` 已移除。Agent 场景改用 `AgentSessionApi`。

### 2.2 会话创建：AgentSessionApi → AgentSession

涉及位置：`new AgentSessionApi(...)`、`AgentSessionApi.create(...)`，以及继承原会话类的代码。

```java
// 0.1.16
AgentSessionApi session = AgentSessionApi.create(id, envs, card);

// 0.1.17
AgentSession session = new AgentSession(id, envs, card);
```

`AgentSessionApi` 从具体类改为接口，`AgentSession` 是公开实现。业务方法仍可使用 `AgentSessionApi` 接收新实例；依赖具体实现方法的位置使用实际实现类型。

原来通过工厂参数指定流模式的代码，改为显式传入流管理器：

```java
// 0.1.16
AgentSessionApi session = AgentSessionApi.create(id, envs, card, List.of(StreamMode.OUTPUT));

// 0.1.17
AgentSession session = new AgentSession(id, envs, card,
        new StreamWriterManager(new StreamEmitter(), List.of(StreamMode.OUTPUT)),
        true, Map.of());
```

流相关类型位于 `com.openjiuwen.core.session.stream` 包。

### 2.3 当前会话读取：无参调用 → 带类型调用

涉及位置：将 `SessionContextHolder.getCurrentSession()` 赋给会话变量或传入业务方法的代码。

```java
// 0.1.16
Session session = SessionContextHolder.getCurrentSession();

// 0.1.17：已知当前线程绑定的是 Agent 会话
AgentSessionApi session = SessionContextHolder.getCurrentSession(AgentSessionApi.class);
```

无参版本的返回类型改为 `Object`。带类型版本在没有会话时返回 null，绑定类型不符时抛出类型转换异常。回调已有 session 参数时，直接使用该参数。

### 2.4 环境读取：getEnv(key) → getEnvs().get(key)

涉及位置：通过 `AgentSessionApi` 读取环境的代码及对应 mock。

```java
// 0.1.16：session 类型为 AgentSessionApi
Object value = session.getEnv(key);

// 0.1.17：session 类型为 AgentSessionApi
Object value = session.getEnvs().get(key);
```

`getEnv()` 仍存在于 `AgentSession`，但不属于新版 `AgentSessionApi`。同样，`getInner()`、`dumpState()` 等实现专用方法不能直接通过接口调用；需要这些能力时，应识别实际会话类型。DeepAgent 回调可能收到 `DeepAgentSession`，不能统一强转为 `AgentSession`。

环境写入通过具体实现的配置入口完成，例如 `AgentSession.getInner().config().setEnvs(...)` 或 `DeepAgentSession.setEnvs(...)`。`getEnvs()` 返回顶层浅拷贝，顶层 put/remove 不回写真实环境；该语义未变化。

### 2.5 智能体信息：String 返回值 → Object 返回值

涉及位置：调用原会话类的 `getAgentId()`、`getAgentName()`、`getAgentDescription()` 并接收返回值的代码。

```java
// 0.1.16：session 类型为 AgentSessionApi
String agentId = session.getAgentId();

// 0.1.17：session 类型为 AgentSession
Object agentId = session.getAgentId();
```

这三个方法位于新版具体实现 `AgentSession`，返回类型为 `Object`。业务需要字符串时，按约定处理 null 和类型转换。

## 3. Rail 与回调输入迁移

### 3.1 输入构造与字段类型变化

以下输入类型位于 `com.openjiuwen.core.singleagent.rail` 包。

**InvokeInputs 构造：builder / 全参构造 → 无参构造与 setter。**

```java
// 0.1.16
InvokeInputs inputs = InvokeInputs.builder().query(query).build();

// 0.1.17
InvokeInputs inputs = new InvokeInputs();
inputs.setQuery(query);
```

**InvokeInputs 输入读取：query 与 queryPayload → 统一使用 Object query。**

| 0.1.16 | 0.1.17 | 调整位置 |
| --- | --- | --- |
| `String query = inputs.getQuery()` | `Object query = inputs.getQuery()` | 文本处理前判断 `query instanceof String` |
| `inputs.getQueryPayload()` | `inputs.getQuery()` | 恢复输入判断改为 `inputs.getQuery() instanceof InteractiveInput` |
| `inputs.setQueryPayload(value)` | `inputs.setQuery(value)` | 写入恢复输入的位置 |

**ToolCallInputs 构造：builder / 全参构造 → 无参构造与 setter。**

```java
// 0.1.16
ToolCallInputs inputs = new ToolCallInputs(call, name, args, result, message);

// 0.1.17
ToolCallInputs inputs = new ToolCallInputs();
inputs.setToolCall(call);
inputs.setToolName(name);
inputs.setToolArgs(args);
inputs.setToolResult(result);
inputs.setToolMsg(message);
```

**ToolCallInputs 字段：ToolCall / ToolMessage → Object。**

```java
// 0.1.16
String callId = inputs.getToolCall().getId();

// 0.1.17
if (inputs.getToolCall() instanceof ToolCall call) {
    String callId = call.getId();
}
```

`getToolMsg()` 同样返回 `Object`，需要使用消息专用方法时先判断实际类型。

**ModelCallInputs 工具列表：`List<ToolInfo>` → `List<Object>`。**

涉及位置：`getTools()` 的赋值、遍历、工具名称读取和过滤。元素为 `ToolInfo` 时先做类型判断；支持其他工具表示的代码应保留对应处理。`ModelCallInputs.builder()` 仍可使用。

**AgentCallbackContext 会话：Session → AgentSessionApi。**

涉及位置：`context.getSession()` 的接收变量、传参和实现专用方法调用，按第 2 节调整。

### 3.2 中断 Rail 覆盖方法变化

`com.openjiuwen.harness.rails.interrupt.BaseInterruptRail` 的覆盖方法由：

```java
protected Object getUserInput(AgentCallbackContext context, String toolCallId)
```

改为：

```java
protected Object getUserInput(AgentCallbackContext context, ToolCall toolCall)
```

自定义实现要更新签名，并保留 `@Override`，避免旧方法成为未被调用的普通方法。没有特殊回复解析要求时，可以直接使用基类实现。

`DeepAgentRail` 仍存在，并保留 `priority()` 与 `getPriority()` 的兼容桥接。升级不要求统一改成 `AgentRail`；自定义 Rail 应按其作用的执行层次检查回调顺序和次数。

## 4. 中断请求与恢复迁移

### 4.1 请求扩展字段改为 extraFields

以下请求类型位于 `com.openjiuwen.core.singleagent.interrupt` 包。

| 0.1.16 | 0.1.17 |
| --- | --- |
| `InterruptRequest.builder()` | 无参构造，或 `new InterruptRequest(message, payloadSchema, autoConfirmKey)` |
| `getContext()` / `setContext(...)` | `getExtraFields()` / `putExtraField(...)` / `getExtraFields().putAll(...)` |
| `setInterruptId(id)` / `getInterruptId()` | `putExtraField("interrupt_id", id)` / `getExtraFields().get("interrupt_id")` |
| `ToolCallInterruptRequest.getQuestions()` | 从 `getExtraFields().get("questions")` 读取 |

```java
// 0.1.16
InterruptRequest request = InterruptRequest.builder()
        .message("请确认是否继续")
        .context(Map.of("businessKey", businessKey))
        .build();
request.setInterruptId(interruptId);

// 0.1.17
InterruptRequest request = new InterruptRequest("请确认是否继续", Map.of(), "");
request.putExtraField("businessKey", businessKey);
request.putExtraField("interrupt_id", interruptId);
```

**直接序列化中断对象的项目需要同步检查接收端。** 新版扩展字段展开到 JSON 顶层，`payload_schema`、`auto_confirm_key` 等基础字段使用下划线命名。旧版读取 `context.xxx` 或依赖原字段名称的代码需要调整。

### 4.2 中断状态从列表改为两层 Map

```text
0.1.16
interruptedTools: List<ToolInterruptEntry>
  └─ request: InterruptRequest

0.1.17
interruptedTools: Map<toolCallId, ToolInterruptEntry>
  └─ interruptRequests: Map<interruptId, InterruptRequest>
```

旧代码：

```java
state.getInterruptedTools().get(0).getRequest();
```

新代码按 ID 定位：

```java
ToolInterruptEntry entry = state.getInterruptedTools().get(toolCallId);
InterruptRequest request = entry == null ? null : entry.getInterruptRequests().get(interruptId);
```

需要处理全部中断时，应遍历两层 Map。不要把列表的“第一个元素”直接替换为 Map 的“第一个 value”，否则可能漏掉其他中断。多层调用中 `toolCallId` 与 `interruptId` 可以不同。

手动创建状态或测试夹具时，构造方式同步调整：

| 0.1.16 | 0.1.17 |
| --- | --- |
| `ToolInterruptEntry.builder().toolCall(call).request(request).build()` | `new ToolInterruptEntry()`，再调用 `setToolCall(call)`、`setInterruptRequests(Map.of(interruptId, request))` |
| `ToolInterruptionState.builder().interruptedTools(List.of(entry)).build()` | `new ToolInterruptionState()`，再调用 `setInterruptedTools(Map.of(toolCallId, entry))` |

### 4.3 常量位置与回复归属变化

| 旧常量 | 新常量 | 字符串值 |
| --- | --- | --- |
| `ToolInterruptionState.INTERRUPTION_KEY` | `InterruptConstants.INTERRUPTION_KEY` | `__react_agent_interruption__`，不变 |
| `ToolInterruptionState.RESUME_USER_INPUT_KEY` | `InterruptConstants.RESUME_USER_INPUT_KEY` | `_resume_user_input`，不变 |

新版状态通过 `pendingRailIds` 记录等待回复的 Rail。正常中断流程应由 `BaseInterruptRail` / `InterruptRailSupport` 管理；自行构造恢复状态时，需要保留工具调用 ID、请求 ID 和对应 Rail 身份。

自定义回复解析逻辑必须区分“按调用 ID 提交的回复”和“原始输入”。没有当前调用的回复时，不应把其他调用的回复或业务 metadata 当作确认结果。应验证错误 ID、重复回复和多层中断恢复不会重复执行业务动作。

### 4.4 存量中断状态需要升级策略

中断状态存储键虽然不变，内部对象结构已经变化。旧 checkpoint 中的挂起任务不能直接视为可在新版续接。

上线前应选择并验证存量处理方式：让旧会话在旧实例完成、显式转换存量状态，或让未完成请求按业务规则重新发起。回滚时同样需要考虑新版状态能否被旧实例读取，避免丢失业务进度和幂等关联。

## 5. 模型调用迁移

### 5.1 模型客户端包路径变化

```text
com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient
→ com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient
```

自定义模型客户端及测试模型需要更新 import，并重新编译。使用该包下其他客户端或工厂类的项目，也应核对相应类型的新位置。

### 5.2 Model.invoke：长参数调用 → options 调用

涉及位置：直接调用 `Model.invoke()`、覆盖模型方法、配置模型 stub 的代码。

```java
// 0.1.16：同步返回 AssistantMessage
AssistantMessage answer = model.invoke(messages, tools, temperature, topP,
        modelName, maxTokens, stop, outputParser, timeoutSeconds, kwargs);

// 0.1.17：使用 ModelInvokeOptions，返回 CompletionStage<AssistantMessage>
CompletionStage<AssistantMessage> result = model.invoke(messages,
        ModelInvokeOptions.builder()
                .tools(tools)
                .temperature(temperature)
                .topP(topP)
                .model(modelName)
                .maxTokens(maxTokens)
                .stop(stop)
                .outputParser(outputParser)
                .timeout(timeoutSeconds)
                .extraFields(kwargs)
                .build());
```

`ModelInvokeOptions` 位于 `com.openjiuwen.core.foundation.llm` 包；timeout 单位为秒，控制调用的空闲等待，不代表整个调用的总时限。新版 options 重载的 `messages` 类型为 `List<BaseMessage>`。

返回值从同步消息改为异步结果。异步业务继续组合 `CompletionStage`；同步边界需要限时等待，并处理失败、中断和取消。自定义模型覆盖方法和 stub 应对准实际调用的新签名。

### 5.3 保留同步长参数调用时：调整参数顺序与类型

新版仍保留同步长参数重载，签名变化如下：

```java
// 0.1.16
AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP,
        String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
        Float timeout, Map<String, Object> kwargs)

// 0.1.17
AssistantMessage invoke(List<? extends BaseMessage> messages, List<?> tools,
        Float temperature, Float topP, Integer maxTokens, String stop, String model,
        BaseOutputParser outputParser, Float timeout, Map<String, Object> kwargs)
```

`model` 从第 5 个参数移到第 7 个参数，`messages` 与 `tools` 改为列表类型。含多个 null 的调用也要逐项核对，避免参数错位；可按第 5.2 节改用具名 options。

## 6. Harness 类位置与 Workspace 配置迁移

| 0.1.16 | 0.1.17 |
| --- | --- |
| `com.openjiuwen.core.singleagent.interrupt.AskUserRequest` | `com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest` |
| `com.openjiuwen.harness.rails.interrupt.AskUserTool` | `com.openjiuwen.harness.tools.AskUserTool` |
| `new AskUserTool("cn")` | `new AskUserTool("cn", agentId)`；也支持无参构造 |
| `com.openjiuwen.harness.rails.SkillUseRail` | `com.openjiuwen.harness.rails.skills.SkillUseRail` |
| `Workspace.builder().links(...)` | builder 不再提供 `links` 配置 |

如果原来只传空链接 Map，移除 `.links(Map.of())`：

```java
// 0.1.16
Workspace workspace = Workspace.builder()
        .rootPath(workspacePath).language("zh-CN").links(Map.of()).build();

// 0.1.17
Workspace workspace = Workspace.builder()
        .rootPath(workspacePath)
        .language("zh-CN")
        .build();
```

如果原来配置了实际链接，应按链接用途改用 `linkTeam(teamId, targetPath)`、`linkWorktree(slug, targetPath)` 等接口，保留原有链接行为。

## 7. 运行行为相关指导

### 7.1 DeepAgent 与流式执行

使用选定的 Runner 或 DeepAgent 调用入口，验证传入会话的环境、租户信息和状态可在内层执行中访问，并在结束后正确保存状态、关闭流。中断请求应及时返回，后续回复能继续执行。

当前 develop 已修复 DeepAgent 会话传递、环境保留和 TaskLoop 结构化中断收尾问题。升级不要求应用为这些问题额外实现环境搬运或自定义事件处理器。

`getEnvs()` 的顶层浅拷贝语义保持不变；不要为了升级将环境对象统一改成深拷贝，避免破坏本来需要共享的请求级对象。

### 7.2 会话级沙箱隔离

如果项目直接使用 `SysOperation`，并配置 SESSION 级沙箱隔离，应检查以下行为：

- `{session_id}` 从 `LoggingUtils.getSessionId()` 解析。自行绑定执行上下文时，要在实际执行线程上设置并恢复该值；只设置 `SessionContextHolder` 不足以确定隔离键。
- gateway client 会被操作实例缓存。不要让绑定了某个会话隔离键的客户端跨会话复用；可按会话或调用创建操作实例。
- 自行管理执行线程时，在 finally 中恢复原日志会话 ID，避免后续调用沿用错误上下文。
