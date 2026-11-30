# JiuwenSwarm Java Technical Documentation

[中文](../zh/README.md) · [English](README.md)

These guides follow the structure “concepts and scenarios → usage → configuration and execution →
verification and troubleshooting.” They describe single-Agent, Swarm, and Code modes in the current
Java implementation, without treating all Python capabilities as migrated.

## Reading guide

| Document | Contents |
| --- | --- |
| [Single Agent mode](single-agent-mode.md) | Model configuration, streaming, prompts, tool loops, permissions, session recovery |
| [Swarm mode](swarm-mode.md) | Default templates, team creation, messaging, scheduling, completion, recovery |
| [Code mode](code-mode.md) | Project binding, Code Runtime, subagents, worktrees, Git, per-turn diffs |
| [WebUI development and startup](../webui-development.md) | Prerequisites, three-service startup, browser tests, packaging |
| [Team Code permissions and lifecycle](../team-code-permission-lifecycle.md) | Approval resumption, resource isolation, failure handling |
| [Team recovery](../team-resume-recovery.md) | Task graph recovery, member queues, recovery limits |
| [File delivery](../web-file-delivery.md) | `send_file_to_user`, attachment access, delivery boundaries |

## How the modes relate

Single Agent versus Swarm determines who executes the task. Work versus Code determines the working
environment. Code is not a third Agent type that excludes Swarm.

| Usage | Web session `mode` | `work_mode` | Description |
| --- | --- | --- | --- |
| Single-Agent general tasks | `agent` | `work` | One main Agent chats and calls tools |
| Team general tasks | `team` | `work` | A Leader and members collaborate |
| Single-Agent coding | `agent` | `code` | Code profile, project tools, Git views |
| Team coding | `team` | `code` | Team execution with the Code environment |

See [ModeMatrix](../../jiuwenswarm-common/src/main/java/com/openjiuwen/swarm/common/ModeMatrix.java)
for internal resolution. An internal alias or planning-mode enum does not prove that every channel
implements that entry point. These guides cover the four combinations above.

## Shared execution architecture

```text
Browser WebUI
  → Gateway: routing, model configuration, project/file access, Git subscriptions
  → AgentServer: session control, runtime selection, streaming events, team coordination
  → Agent Runtime: execution requests, cancellation, service runtime boundaries
  → Agent Core: models, Agents, tool loops, common rails, Team capabilities
```

Swarm connects these capabilities to templates, permissions, project directories, persistence, and
the UI protocol. A Swarm is not necessarily a multi-server deployment; default members can run within
one service process.

The frontend is maintained at `jiuwenswarm-channel/web/frontend`. No Python backend or legacy external
frontend patch workflow is required. Follow [WebUI development](../webui-development.md) for startup
and ports. Default loopback ports are Server `18093`, Gateway `18999`, and Vite `5174`.

Save and select a model before chatting in any mode. A successful connection test does not mean the
configuration was saved. Directory selection refers to the backend host; SSH forwarding does not make
a Mac or Windows browser's local folders server-side directories. Keep access on loopback or through
controlled forwarding; do not expose this directly as a public multi-tenant service.

## Sources and compatibility boundaries

These guides were written on **2026-10-13** against Java `dev-ljy` commit
`1b07b3432c75ce544936e09bcd20af655a319f3d`.
Its POM declares JDK 21, Core `0.1.17`, and Runtime `0.1.4`; the current POM remains authoritative.
For artifact availability and pinned source builds, see [WebUI development](../webui-development.md)
and [Core compatibility](../core-develop-compatibility.md). Do not overwrite same-version JARs in a
shared Maven cache.

The organization follows the [Python develop documentation](https://gitcode.com/openJiuwen/jiuwenswarm/tree/develop/docs).
The Python revision reviewed was `1ba578d922f6bbe4af06157e0b5eeb37678e9e5e`, primarily
`docs/zh/对话.md`, `AgentTeam.md`, `模式系统.md`, and `项目与会话管理.md`.

Keep three version boundaries distinct:

- The Java behavior migration baseline remains Python `0.2.5`, whose internal version is `0.2.5.beta1`.
- The in-repository frontend is based on Python `v0.2.7`, not all pages and backend features of the
  latest Python develop branch.
- The referenced Python develop revision uses three-part mode names such as `agent.work.normal`.
  Do not substitute these names directly into current Java Web requests.

Verification procedures describe reproducible checks; a documentation edit does not imply a fresh
live-model acceptance run. Historical results and the version currently running must be checked separately.
