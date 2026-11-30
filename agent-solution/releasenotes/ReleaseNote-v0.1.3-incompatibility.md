# v0.1.3 Incompatibility Notes

This document describes the main incompatible changes and migration options when upgrading agent-core-java from **0.1.16 to 0.1.17**, for developers of downstream agent-solution applications and custom extensions.

Audience: Java application, extension library, and plugin developers who directly depend on `com.openjiuwen:agent-core-java`. This document describes confirmed major incompatibilities and their migration options; it is not an exhaustive compatibility inventory of public APIs.

## 1. Upgrade Impact Overview

**0.1.17 includes source and binary incompatible changes. After upgrading the dependency, update the APIs your project uses and recompile related extension libraries and plugins. Replacing only the Core JAR may cause missing-class, missing-method, or class/interface mismatch errors.**

| If your project uses… | Main impact | Migration guidance |
| --- | --- | --- |
| `Session`, `AgentSessionApi`, or manually created sessions | Session interfaces are reorganized; previous construction methods no longer work | Section 2 |
| Custom Rails or manually constructed callback inputs | Input fields, construction methods, and some callback signatures change | Section 3 |
| User confirmation, tool interrupts, or subagent interrupts and resumption | Request fields, state structure, and reply ownership change | Section 4 |
| `Model.invoke()` or custom model clients | Parameter order, return types, and client package paths change | Section 5 |
| `AskUserTool`, `AskUserRequest`, `SkillUseRail`, or Workspace links | Class locations, constructor parameters, or configuration APIs change | Section 6 |
| DeepAgent, streaming execution, or session-scoped sandboxes | Check state propagation, stream closure, and session isolation | Section 7 |

Include production code, test code, model stubs, and separately published extension JARs in the migration.

## 2. Session API Migration

The session types below are in `com.openjiuwen.core.session`.

### 2.1 Method Parameters: Session → AgentSessionApi

Affected code: parameters, return values, generic types, or mocks that use `Session`.

```java
// 0.1.16
import com.openjiuwen.core.session.Session;
void handle(Session session) { ... }

// 0.1.17
import com.openjiuwen.core.session.AgentSessionApi;
void handle(AgentSessionApi session) { ... }
```

`Session` has been removed. Use `AgentSessionApi` for Agent scenarios.

### 2.2 Session Construction: AgentSessionApi → AgentSession

Affected code: `new AgentSessionApi(...)`, `AgentSessionApi.create(...)`, and subclasses of the previous session class.

```java
// 0.1.16
AgentSessionApi session = AgentSessionApi.create(id, envs, card);

// 0.1.17
AgentSession session = new AgentSession(id, envs, card);
```

`AgentSessionApi` changes from a concrete class to an interface; `AgentSession` is its public implementation. Business methods can still accept new instances through `AgentSessionApi`. Use the actual implementation type where implementation-specific methods are required.

Code that specified stream modes through factory arguments must now pass a stream manager explicitly:

```java
// 0.1.16
AgentSessionApi session = AgentSessionApi.create(id, envs, card, List.of(StreamMode.OUTPUT));

// 0.1.17
AgentSession session = new AgentSession(id, envs, card,
        new StreamWriterManager(new StreamEmitter(), List.of(StreamMode.OUTPUT)),
        true, Map.of());
```

Stream types are in `com.openjiuwen.core.session.stream`.

### 2.3 Reading the Current Session: No-Argument Call → Typed Call

Affected code: assigning `SessionContextHolder.getCurrentSession()` to a session variable or passing it to a business method.

```java
// 0.1.16
Session session = SessionContextHolder.getCurrentSession();

// 0.1.17: the current thread is known to hold an Agent session
AgentSessionApi session = SessionContextHolder.getCurrentSession(AgentSessionApi.class);
```

The no-argument method now returns `Object`. The typed method returns null when no session is bound and throws a class-cast exception if the bound type does not match. Use the session parameter directly when a callback already provides one.

### 2.4 Reading Environments: getEnv(key) → getEnvs().get(key)

Affected code: environment reads through `AgentSessionApi` and the corresponding mocks.

```java
// 0.1.16: session is declared as AgentSessionApi
Object value = session.getEnv(key);

// 0.1.17: session is declared as AgentSessionApi
Object value = session.getEnvs().get(key);
```

`getEnv()` remains on `AgentSession`, but is no longer part of `AgentSessionApi`. Similarly, implementation-specific methods such as `getInner()` and `dumpState()` cannot be called directly through the interface. Identify the actual session type when these capabilities are needed. DeepAgent callbacks may receive `DeepAgentSession`; do not cast every session to `AgentSession`.

Write environments through the implementation's configuration API, such as `AgentSession.getInner().config().setEnvs(...)` or `DeepAgentSession.setEnvs(...)`. `getEnvs()` returns a shallow copy of the top-level map, so top-level put/remove operations do not update the actual environment. This behavior is unchanged.

### 2.5 Agent Information: String Return Values → Object Return Values

Affected code: receiving return values from `getAgentId()`, `getAgentName()`, or `getAgentDescription()` on the previous session class.

```java
// 0.1.16: session is declared as AgentSessionApi
String agentId = session.getAgentId();

// 0.1.17: session is declared as AgentSession
Object agentId = session.getAgentId();
```

These three methods belong to the concrete `AgentSession` implementation and return `Object`. If the application needs a string, handle null and type conversion according to its contract.

## 3. Rail and Callback Input Migration

### 3.1 Input Construction and Field Type Changes

The input types below are in `com.openjiuwen.core.singleagent.rail`.

**InvokeInputs construction: builder / all-arguments constructor → no-argument constructor and setters.**

```java
// 0.1.16
InvokeInputs inputs = InvokeInputs.builder().query(query).build();

// 0.1.17
InvokeInputs inputs = new InvokeInputs();
inputs.setQuery(query);
```

**InvokeInputs reads: query and queryPayload → a single Object query.**

| 0.1.16 | 0.1.17 | Required adjustment |
| --- | --- | --- |
| `String query = inputs.getQuery()` | `Object query = inputs.getQuery()` | Check `query instanceof String` before processing text |
| `inputs.getQueryPayload()` | `inputs.getQuery()` | Detect resume input with `inputs.getQuery() instanceof InteractiveInput` |
| `inputs.setQueryPayload(value)` | `inputs.setQuery(value)` | Update code that sets resume input |

**ToolCallInputs construction: builder / all-arguments constructor → no-argument constructor and setters.**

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

**ToolCallInputs fields: ToolCall / ToolMessage → Object.**

```java
// 0.1.16
String callId = inputs.getToolCall().getId();

// 0.1.17
if (inputs.getToolCall() instanceof ToolCall call) {
    String callId = call.getId();
}
```

`getToolMsg()` also returns `Object`. Check the actual type before using message-specific methods.

**ModelCallInputs tool list: `List<ToolInfo>` → `List<Object>`.**

Affected code: assignments, iteration, tool-name reads, and filtering involving `getTools()`. Check the type before treating an element as `ToolInfo`; retain handling for other tool representations your code supports. `ModelCallInputs.builder()` remains available.

**AgentCallbackContext session: Session → AgentSessionApi.**

Affected code: variables receiving `context.getSession()`, method arguments, and implementation-specific calls. Apply the changes in Section 2.

### 3.2 Interrupt Rail Override Signature

The override method in `com.openjiuwen.harness.rails.interrupt.BaseInterruptRail` changes from:

```java
protected Object getUserInput(AgentCallbackContext context, String toolCallId)
```

to:

```java
protected Object getUserInput(AgentCallbackContext context, ToolCall toolCall)
```

Update custom implementations and retain `@Override` so an old signature cannot silently become an unused method. Use the base implementation directly if no custom reply parsing is needed.

`DeepAgentRail` remains available, including the compatibility bridge between `priority()` and `getPriority()`. Upgrading does not require replacing every instance with `AgentRail`. Check callback order and invocation counts for the execution layer each custom Rail targets.

## 4. Interrupt Request and Resumption Migration

### 4.1 Request Extension Fields Move to extraFields

The request types below are in `com.openjiuwen.core.singleagent.interrupt`.

| 0.1.16 | 0.1.17 |
| --- | --- |
| `InterruptRequest.builder()` | No-argument constructor, or `new InterruptRequest(message, payloadSchema, autoConfirmKey)` |
| `getContext()` / `setContext(...)` | `getExtraFields()` / `putExtraField(...)` / `getExtraFields().putAll(...)` |
| `setInterruptId(id)` / `getInterruptId()` | `putExtraField("interrupt_id", id)` / `getExtraFields().get("interrupt_id")` |
| `ToolCallInterruptRequest.getQuestions()` | Read `getExtraFields().get("questions")` |

```java
// 0.1.16
InterruptRequest request = InterruptRequest.builder()
        .message("Confirm whether to continue")
        .context(Map.of("businessKey", businessKey))
        .build();
request.setInterruptId(interruptId);

// 0.1.17
InterruptRequest request = new InterruptRequest("Confirm whether to continue", Map.of(), "");
request.putExtraField("businessKey", businessKey);
request.putExtraField("interrupt_id", interruptId);
```

**Projects that serialize interrupt objects directly must also update consumers.** Extension fields now appear at the top level of the JSON object. Base fields such as `payload_schema` and `auto_confirm_key` use snake_case names. Update code that reads `context.xxx` or depends on the previous field names.

### 4.2 Interrupt State: List → Two Levels of Maps

```text
0.1.16
interruptedTools: List<ToolInterruptEntry>
  └─ request: InterruptRequest

0.1.17
interruptedTools: Map<toolCallId, ToolInterruptEntry>
  └─ interruptRequests: Map<interruptId, InterruptRequest>
```

Previous code:

```java
state.getInterruptedTools().get(0).getRequest();
```

New code looks up entries by ID:

```java
ToolInterruptEntry entry = state.getInterruptedTools().get(toolCallId);
InterruptRequest request = entry == null ? null : entry.getInterruptRequests().get(interruptId);
```

Traverse both maps when handling all interrupts. Replacing the first list element with the first map value may omit other interrupts. `toolCallId` and `interruptId` can differ in nested calls.

Update construction when manually creating state or test fixtures:

| 0.1.16 | 0.1.17 |
| --- | --- |
| `ToolInterruptEntry.builder().toolCall(call).request(request).build()` | `new ToolInterruptEntry()`, followed by `setToolCall(call)` and `setInterruptRequests(Map.of(interruptId, request))` |
| `ToolInterruptionState.builder().interruptedTools(List.of(entry)).build()` | `new ToolInterruptionState()`, followed by `setInterruptedTools(Map.of(toolCallId, entry))` |

### 4.3 Constant Locations and Reply Ownership

| Previous constant | New constant | String value |
| --- | --- | --- |
| `ToolInterruptionState.INTERRUPTION_KEY` | `InterruptConstants.INTERRUPTION_KEY` | `__react_agent_interruption__`, unchanged |
| `ToolInterruptionState.RESUME_USER_INPUT_KEY` | `InterruptConstants.RESUME_USER_INPUT_KEY` | `_resume_user_input`, unchanged |

State now uses `pendingRailIds` to identify the Rail awaiting a reply. Let `BaseInterruptRail` / `InterruptRailSupport` manage normal interrupt flows. When constructing resume state yourself, retain the tool-call ID, interrupt-request ID, and corresponding Rail identity.

Custom reply parsing must distinguish replies submitted by call ID from raw input. When there is no reply for the current call, do not treat another call's reply or business metadata as confirmation. Check that incorrect IDs, duplicate replies, and nested interrupt resumption do not repeat business actions.

### 4.4 Existing Interrupt State Requires an Upgrade Strategy

The interrupt storage key is unchanged but its internal object structure has changed. Do not assume that suspended tasks in old checkpoints can resume on the new version.

Before rollout, choose and validate how to handle existing state: let old sessions finish on old instances, explicitly convert stored state, or restart unfinished requests according to business rules. Rollback must also account for whether old instances can read state written by the new version, preserving business progress and idempotency associations.

## 5. Model Invocation Migration

### 5.1 Model Client Package Path

```text
com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient
→ com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient
```

Update imports and recompile custom model clients and test models. Projects using other clients or factories in this package should also check their new locations.

### 5.2 Model.invoke: Positional Arguments → Options

Affected code: direct `Model.invoke()` calls, model method overrides, and model stubs.

```java
// 0.1.16: returns AssistantMessage synchronously
AssistantMessage answer = model.invoke(messages, tools, temperature, topP,
        modelName, maxTokens, stop, outputParser, timeoutSeconds, kwargs);

// 0.1.17: uses ModelInvokeOptions and returns CompletionStage<AssistantMessage>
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

`ModelInvokeOptions` is in `com.openjiuwen.core.foundation.llm`. The timeout is in seconds and controls idle waiting, not the total invocation duration. The options overload takes `List<BaseMessage>` as `messages`.

The return value changes from a synchronous message to an asynchronous result. Continue composing `CompletionStage` in asynchronous code. Synchronous boundaries need bounded waits and must handle failures, interruption, and cancellation. Update custom model overrides and stubs to match the signature actually called.

### 5.3 Retaining Synchronous Positional Calls: Parameter Order and Types

A synchronous positional overload remains, with the following signature changes:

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

`model` moves from parameter 5 to parameter 7; `messages` and `tools` become list types. Check calls containing multiple null arguments individually to avoid misplaced values, or use named options as shown in Section 5.2.

## 6. Harness Class Locations and Workspace Configuration

| 0.1.16 | 0.1.17 |
| --- | --- |
| `com.openjiuwen.core.singleagent.interrupt.AskUserRequest` | `com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest` |
| `com.openjiuwen.harness.rails.interrupt.AskUserTool` | `com.openjiuwen.harness.tools.AskUserTool` |
| `new AskUserTool("cn")` | `new AskUserTool("cn", agentId)`; a no-argument constructor is also available |
| `com.openjiuwen.harness.rails.SkillUseRail` | `com.openjiuwen.harness.rails.skills.SkillUseRail` |
| `Workspace.builder().links(...)` | The builder no longer provides `links` configuration |

If the old call only supplied an empty link map, remove `.links(Map.of())`:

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

If actual links were configured, use APIs such as `linkTeam(teamId, targetPath)` or `linkWorktree(slug, targetPath)` according to their purpose, preserving existing link behavior.

## 7. Runtime Behavior Guidance

### 7.1 DeepAgent and Streaming Execution

With your chosen Runner or DeepAgent entry point, check that the supplied session's environments, tenant information, and state are accessible during inner execution, and that execution saves state and closes streams on completion. Interrupt requests should return promptly and resume when a reply arrives.

Current develop fixes DeepAgent session propagation, environment preservation, and TaskLoop round completion for structured interrupts. Upgrading does not require applications to add environment transfer or custom event handlers for these issues.

The top-level shallow-copy behavior of `getEnvs()` is unchanged. Do not replace environments with deep copies solely for this upgrade, as this may break request objects that need to be shared.

### 7.2 Session-Scoped Sandbox Isolation

If your project directly uses `SysOperation` with SESSION-scoped sandbox isolation:

- `{session_id}` is resolved from `LoggingUtils.getSessionId()`. When binding execution context yourself, set and restore this value on the actual execution thread. Setting only `SessionContextHolder` does not determine the isolation key.
- The operation instance caches its gateway client. Do not reuse a client bound to one session's isolation key across sessions; create operation instances per session or per call.
- When managing execution threads yourself, restore the previous logging session ID in finally so subsequent calls do not inherit the wrong context.
