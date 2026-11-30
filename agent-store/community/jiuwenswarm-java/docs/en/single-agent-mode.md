# Single Agent Mode

[中文](../zh/single-agent-mode.md) · [English](single-agent-mode.md)

[Documentation index](README.md) · [Swarm mode](swarm-mode.md) · [Code mode](code-mode.md)

## I. Purpose and use cases

Single Agent mode uses one main Agent to maintain conversation context, call tools when needed, and
produce answers. It suits questions, research organization, file processing, and smaller automation tasks.
It is not a single model call: one user request can involve multiple model and tool invocations.

This guide focuses on `mode=agent`, `work_mode=work`. A single Agent can also use the Code environment,
which changes project tools, prompts, and execution constraints; see [Code mode](code-mode.md).

## II. Starting a task in the UI

1. Start Server, Gateway, and Vite using the [startup guide](../webui-development.md), then open WebUI.
2. Enter or import a model configuration, save it, and select the default model. The test button only
   checks connectivity; persistence is confirmed when the configuration remains after a refresh.
3. Create a task and choose Single Agent mode. Select a project directory on the backend host first
   if you need to work with existing files.
4. Keep the default approval-required policy. Start with a verifiable task such as reading or creating a file.
5. Observe incremental text, the reasoning panel, and tool results. Explicitly approve or reject approval cards.
6. Refresh or switch sessions and confirm that history, tool results, and the session's model selection recover.

Example without external network access:

> Create notes/hello.txt in the current project, write “hello”, then read it back and verify the content.
> Do not install dependencies or access files outside the workspace.

Check both tool events and actual files. An answer saying “done” is not sufficient evidence.

### Model and data configuration

Server and Gateway must use the same startup data directory. Models saved through WebUI are stored in
its `config/config.yaml`; the saved default takes precedence over environment fallbacks.
Without saved configuration, `LLM_API_KEY`, `LLM_API_BASE`, `LLM_MODEL_NAME`, and `LLM_PROVIDER` can
bootstrap the model. See the [root README](../../README.md) for configuration entry points.

Model selection affects the next runtime acquisition, and the model configuration revision participates
in cache identity. Do not overwrite a saved selection on restart. The browser receives masked keys;
keys must not enter session history or Vite build variables. Sampling uses provider defaults when no
parameters are specified. Different prompts, histories, and tool sets can produce different answers
even with the same model.

## III. Request and tool execution

```text
chat.send → Gateway ACK → AgentServer validates the session and selects a runtime
  → Inject turn context → Core sends a model request
  → Model selects a tool → Validate arguments and permissions → Execute
  → Send the next model request with the matching ToolMessage
  → Stream the answer → Persist the terminal outcome and history
```

The `chat.send` ACK means the request was accepted, not that the model succeeded or the task finished.
Session creation, queries, and history reads should remain available without a configured model;
chat execution checks the model and runtime. Active generation is constrained per session.
User stop requests enter the cancellation chain through `chat.interrupt`.

### Prompts and runtimes

`SwarmAgentConfiguration` and `SwarmAgentFactory` assemble the production path through Agent Runtime
into Core; Gateway does not directly perform Agent inference. Stable prompts define identity, working
behavior, and response rules. Dynamic context supplies the model, mode, language, channel, current
date/time, runtime environment, and workspace for each turn.

Production rails cover runtime prompts, response rules, streaming events, system operations, skills,
security, permissions, and configured user Hooks. They participate around model and tool calls rather
than merely appearing in configuration. The current Work assembly disables Core `enableTaskPlanning`
and does not supply Code's Explore/Plan subagents by default. This does not establish parity with all
autonomous planning behavior in the latest Python single-Agent implementation.

Runtime pool entries are distinguished by tenant, mode, project, workspace, model, and configuration/skill
revisions. Sessions use separate conversation IDs; sharing a runtime does not mean sharing history.
Internal tool resource IDs include an instance generation while model-visible names stay stable.
Closing one instance must not unregister another instance's tools.

### Tools and security boundaries

Providers and the registry register tools. Only capabilities with real bindings should appear in the
model request schema. Basic capabilities include workspace file operations, managed commands,
search/fetch, and file delivery. Browser, Cron, MCP, and external skills also require their respective
services, dependencies, and configuration; a Provider class alone does not prove availability.

- File arguments are workspace-relative; traversal and symlink escapes are rejected.
- Managed commands have time and output limits, cancellation, background process status, and shutdown.
- Backend policy determines approval requirements for dependency installation, network access, and scripts.
- Full access is not root access and does not remove hard bans on `sudo` or system-level installation.
- Search failures must be errors, not failure text wrapped as success. Anti-bot restrictions or quotas
  can still cause external failures.
- Deliver HTML and other artifacts through `send_file_to_user`; see [file delivery](../web-file-delivery.md).

## IV. Streaming events, history, and recovery

| Event | Purpose | Verification |
| --- | --- | --- |
| `chat.delta` / `chat.final` | Incremental answer and terminal event | First chunk precedes completion; no duplicate final |
| `chat.reasoning` | Reasoning content | Separate from the answer, preserved in the panel and history |
| `chat.tool_call` / `chat.tool_result` | Tool arguments and execution result | Matching call IDs and truthful failure status |
| `context.usage` | Context usage | Estimate if provider usage is absent; do not invent unknown capacity |
| `chat.ask_user` | User interaction | Approval applies only to the corresponding pending call |

`QueryChunkEventMapper` converts Core/rail output into UI events. It supports both
`tool_calls/tool_output` and rail tool events, merging duplicate information for the same call.
Streaming output, stored history, and the next model request's ToolMessage must retain the same call relationship.

Session files live under `agent/sessions/<session-id>/` in the startup data directory, mainly
`metadata.json` and `history.jsonl`. Metadata is replaced atomically and history access uses file locks.
Creation uses `create_token` for idempotency, persisting its digest rather than the raw token.
The first chat after restart reconstructs context from persisted history; history must not be injected
again when it is already resident in memory.

Restoring history is not resuming an interrupted model HTTP stream or automatically replaying commands
with side effects. Cold-restart recovery of pending approvals is not fully guaranteed; ask again rather
than automatically approving. Approval resumption uses Core's invoke boundary for compatibility and
still forwards tool events, but does not promise the same token-by-token model streaming as ordinary requests.

## V. Troubleshooting

| Symptom | First checks |
| --- | --- |
| Configuration keeps loading | Gateway `/ws`, Vite proxy, and service readiness before model parameters |
| Connection test passes but model disappears after refresh | Successful save and a shared Server/Gateway data directory |
| Answer claims a file was written but it is missing | Session `project_dir`, actual tool result, artifact ownership |
| Tool seems successful but no result event appears | Running package version, rail-to-mapper path, approval-resume events |
| Unknown context capacity | Model capacity configuration and usage events; estimates cannot determine provider limits |
| Bash permission denied | Approval card and command policy; do not disable path validation |

## VI. Source and test navigation

- [Production assembly](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/config/SwarmAgentConfiguration.java)
  and [Agent factory](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/agent/SwarmAgentFactory.java).
- [Request dispatch](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/e2a/E2ARequestDispatcher.java)
  and [event mapping](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/e2a/QueryChunkEventMapper.java).
- [Tool registry](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/SwarmToolRegistry.java)
  and [session store](../../jiuwenswarm-common/src/main/java/com/openjiuwen/swarm/common/session/FileSessionStore.java).
- [Real Core tool-loop tests](../../jiuwenswarm-server/src/test/java/com/openjiuwen/swarm/server/agent/SwarmToolCallRoundTripTest.java)
  check schemas, execution counts, subsequent ToolMessages, and isolation.
- [Outgoing prompt tests](../../jiuwenswarm-server/src/test/java/com/openjiuwen/swarm/server/agent/prompt/RuntimePromptRequestTest.java)
  and [Web chat integration tests](../../tests/src/test/java/com/openjiuwen/swarm/tests/WebUiTextChatIT.java).

Run Java integration and browser tests using the [regression gates](../webui-development.md).
Local fake-model tests do not prove live provider availability; online acceptance separately checks
model access, credit, and networking.
