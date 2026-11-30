# Swarm Mode

[中文](../zh/swarm-mode.md) · [English](swarm-mode.md)

[Documentation index](README.md) · [Single Agent mode](single-agent-mode.md) · [Code mode](code-mode.md)

## I. Purpose and responsibilities

Swarm mode lets a Leader organize members to divide work, communicate, execute, and summarize results.
It suits multi-step tasks that can be decomposed. Simple questions usually do not need a team;
additional members also increase model calls, context, and coordination costs.

Use `mode=team`, `work_mode=work` for general tasks, or `mode=team`, `work_mode=code` for collaborative
coding. “Swarm” primarily means multi-Agent collaboration here, not necessarily multiple machines or
a separate operating-system process for each member.

| Layer | Current responsibility |
| --- | --- |
| Agent Core | Generic TeamBackend, TeamTools, tasks, and mailboxes |
| Agent Runtime | Member execution requests, streaming, cancellation, and service lifecycle |
| Swarm | Templates, session binding, Core adaptation, scheduling, member execution, recovery, WebUI protocol |

Creating a Core TeamBackend alone does not make members execute. Swarm's `TeamRunCoordinator` and
member transports connect tasks and messages to actual Agent execution.

## II. Default templates and team creation

### Automatic creation on the first turn

After creating a Swarm session, send a task directly; manually creating a team first is unnecessary.
When execution first needs a team, `TeamControlService` selects the default template for an unbound
session, creates the entity, and persists the binding. Existing bindings are reused instead of creating
a new team every turn.

The default is the first configured team template. The repository configuration supplies
`modes.team.jiuwen_team`, with `spawn_mode: inprocess` and `enable_swarmflow: false` by default.
These settings do not mean all Python SwarmFlow or remote deployment features are enabled.
See the [resource configuration](../../jiuwenswarm-resources/src/main/resources/config.yaml).

Seeing only the Leader initially can be normal: a dynamic team gains members only when the model
actually invokes member-creation tools. A roster written in an answer is not the sidebar's data source.

### How `team_mode` is derived

`team_mode` is the template's team-building policy, not the session's `mode=team`.
The current [TeamModeResolver](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/harness/team/TeamModeResolver.java)
uses these rules:

| Template condition | Effective policy |
| --- | --- |
| Explicit `default`, `hybrid`, or `predefined` | Use that value; reject other values |
| Unspecified, with ordinary predefined AI members | Derive `hybrid` |
| Unspecified, with no predefined members or only human/bridge seats | Derive `default` |

Only explicit `team_mode: predefined` locks the roster. Do not describe the current default as
“all teams use fixed predefined membership,” or change configuration based solely on an older discussion.
If dynamic member creation is required, check that a fixed-roster template was not selected accidentally.

## III. Tools and collaborative execution

The current Swarm Team adapter exposes these seven operations to the model. Actual availability
remains subject to roles, bindings, and permissions.

| Tool | Responsibility |
| --- | --- |
| `build_team` | Confirm the session's team, not create another team detached from its binding |
| `spawn_teammate` | Create a member under the team policy |
| `list_members` | Query members and their states |
| `create_task` | Create tasks and dependencies |
| `update_task` | Update tasks; forced completion cannot conceal unfinished execution |
| `view_task` | Query task information |
| `send_message` | Unicast or broadcast, connecting member startup and mailbox wakeup |

Other Team tools in Core are not necessarily exposed as Swarm model tools. Operations such as claiming
tasks can also happen inside the coordinator. A model-generated tool list alone proves neither a missing
capability nor successful execution.

### How a team task progresses

1. The Leader receives the goal, assigns responsibilities, and creates or reuses members.
2. Tasks enter the board; tasks whose dependencies are satisfied can be queued and claimed.
3. `send_message` delivers mailbox messages, starting unstarted members or waking executable members.
4. Initial work, dynamic tasks, and mailbox messages share a per-member queue. One member executes
   sequentially; different members can execute concurrently.
5. Members run real model/tool loops and report results. Task completion unlocks dependent tasks.
6. Reports wake the Leader for acceptance and summary; the coordinator also checks the task board
   and member execution outcomes.

A queued message does not mean execution is complete, and a successful `spawn_teammate` does not mean
a file has been delivered. With unresolved dependencies, failed members, or unfinished tasks, a positive
Leader summary cannot turn the run into success; the corresponding paths return `TEAM_INCOMPLETE`.

The Leader and members inherit explicit project and permission bindings. Members cannot expand their
parent's permissions. Concurrent writes in a shared project still need task partitioning or worktree
isolation; queues do not automatically merge edits to the same file across members.

## IV. UI state, persistence, and recovery

### Distinct query contracts

| Interface | Purpose |
| --- | --- |
| `team.templates.list` / `team.bindings.list` | Query templates and existing bindings |
| `team.binding.create` / `team.session.bind` | Explicitly create bindings and associate sessions |
| `team.snapshot` | Authoritative sidebar snapshot of all members, tasks, and team state |
| `team.members.get` | Preserve human-seat query semantics; not the all-member sidebar API |
| `team.history.get` | Team events and history |
| `team.mq.publish` / `team.external_event` / `team.human.message` | Messages, external events, human-member input |

`team.snapshot` includes `members`, `tasks`, `state`, and `skill_revision`.
Member data from an active runtime is marked `members_source=live`; persisted recovery is marked `db`.
The UI must merge events and snapshots without allowing late history to overwrite newer member or task state.

Dedicated stores maintain bindings, team entities, and per-session run snapshots. Chat prose must not
substitute for persistence. Skill revision snapshots identify the skill version used by members;
they do not guarantee arbitrary in-flight skill replacement.

### Completion, failure, and cancellation are different

- Cleaning up mailbox listeners after normal completion must not mark completed members cancelled.
- Execution failures remain `failed`; tasks affected by dependency failures stay blocked.
- When the UI task vocabulary lacks `failed`, display `blocked` while retaining `execution_status=failed`.
- The next user turn restores the task graph: interrupted execution and failed tasks can return to pending,
  while completed and explicitly cancelled tasks retain their states.
- Failures are not retried endlessly within the same turn; the next user turn is the recovery boundary.

Browser reconnection, task graph restoration after service restart, and replaying an external command
are different contracts. Do not promise resumption of an interrupted model stream or automatically replay
a side-effecting command whose outcome is unknown. Approval cards do not automatically survive process
restart, and tasks lost by an older version cannot be invented. See
[recovery details](../team-resume-recovery.md) and [approval resumption](../team-code-permission-lifecycle.md).

## V. Usage and acceptance example

Create a Swarm task in a temporary project and ask:

> Create two members to write a short note to a.txt and b.txt respectively.
> Create an acceptance task depending on both tasks, read both files, and generate summary.txt.
> Do not overwrite each other's files. Summarize only after all checks pass.

Verify in this order:

1. The model request contains Team tools, and the UI shows actual tool calls.
2. `team.snapshot` contains new members and real tasks/dependencies, not a fixed “Task for Team Leader.”
3. Each member has execution events, and the files exist in the selected project.
4. Acceptance starts after its prerequisites complete, and its result matches the files.
5. Members and tasks recover after refresh or session switching. Test process-restart recovery separately;
   refreshing the browser is not a substitute.

Remote members, A2A, and human seats need their own routing, authentication, and runtime prerequisites.
Passing default local team tests does not certify real multi-machine failure recovery, all Python team
organization features, or SwarmFlow.

## VI. Source and test navigation

- [Team control and first-turn binding](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/team/TeamControlService.java).
- [Model tools](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/TeamToolProvider.java)
  and [Core adapter](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/team/CoreTeamToolsAdapter.java).
- [Run coordinator](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/harness/team/runtime/TeamRunCoordinator.java)
  and [sidebar snapshots](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/team/TeamHistoryService.java).
- [Dynamic execution-chain tests](../../jiuwenswarm-server/src/test/java/com/openjiuwen/swarm/server/team/TeamDynamicExecutionChainTest.java).
- [Production Bean assembly tests](../../tests/src/test/java/com/openjiuwen/swarm/tests/TeamRuntimeProductionContextIT.java)
  and [Team Code approval tests](../../tests/src/test/java/com/openjiuwen/swarm/tests/TeamCodePermissionIT.java).

See [WebUI development](../webui-development.md) for full gates. When sidebar members are missing,
inspect `team.snapshot` and events first, rather than substituting the human-filtered `team.members.get` result.
