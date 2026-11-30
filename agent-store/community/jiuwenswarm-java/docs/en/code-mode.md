# Code Work Mode

[中文](../zh/code-mode.md) · [English](code-mode.md)

[Documentation index](README.md) · [Single Agent mode](single-agent-mode.md) · [Swarm mode](swarm-mode.md)

## I. Purpose

Code mode is a working environment for reading, modifying, running, and checking code in a selected
project. It is independent of the Single Agent/Swarm choice:

| Web session parameters | Internal resolution | Usage |
| --- | --- | --- |
| `mode=agent`, `work_mode=code` | `code.normal` | Single-Agent coding |
| `mode=team`, `work_mode=code` | `code.team` | Collaborative coding by a Leader and members |

Internal mode names must not replace the composed Web session fields. The latest Python develop's
three-part names cannot be copied directly either; see the [mode overview](README.md).

Code mode does not grant Git hosting permissions or automatically create branches, commit, or push
on every turn. Editing and testing can begin in an ordinary directory; Git operations require a repository.

## II. Project selection and configuration

### The project directory is the execution boundary

WebUI can browse server directories, create folders, or select existing directories through
`path.list_directories`, `path.create_directory`, and `path.select_directory`.
In remote use, these are server folders, not folders on the browser's computer. A native directory
dialog also depends on the backend's desktop environment.

The selected session `project_dir` participates in runtime creation and cache identity. File tools,
command tools, and member execution must use this binding rather than a shared application default.
`session.rebind_project` is the controlled rebinding entry point; do not edit paths directly in history files.

Selecting a directory does not authorize access to the entire host. File tools still validate canonical
paths and symlinks, and backend policy controls commands. Full access does not remove privilege-escalation
or system-installation bans.

### Recommended workflow

1. Start all three services using the [startup guide](../webui-development.md), and save a working model.
2. Use a temporary or dedicated development project rather than modifying an important repository on the first test.
3. Select the Code environment and choose Single Agent or Swarm.
4. Keep approval enabled and request a small change with an explicit verification command.
5. Check tool calls, actual files, test exit codes, and diffs before deciding to commit.

Example:

> Read this project, add an edge-case test for the addition function, fix it, and run the existing tests.
> Do not install system software, commit, or push. Report which files changed.

## III. Code Runtime assembly

Server acquires distinct Code runtime entries by mode, project, workspace, model, and configuration
revision. Code assembly is more than adding “you are a programmer” to chat: it has dedicated system
prompts, rails, tools, and subagents.

`CodeAgentComponents` assembles:

- Code-mode, task-planning, context-processing, and plan/mode-switch interaction rails.
- Project and coding memory, controlled by the profile's memory setting.
- File, command, and team tools, plus profile-enabled Worktree, Web, and Todo tools.
- Explore and Plan subagents; the Code subagent is separately controlled by `react.subagents.code_agent`.

An LSP rail does not mean all language servers are installed and running. Planning approval rails do
not prove every Core interaction type is fully supported in WebUI. Verify the final model request schema,
bound services, and real execution results to determine tool availability.

A single Agent's subagent provides delegated execution, not a persistent Team. Use Swarm Code when
shared membership, mailboxes, and a task board are required.

## IV. Commands, approvals, and worktrees

### Running and debugging

`bash` uses the managed command runtime, whose working directory is bound to the project at creation.
Background services are managed with `process_status` and `process_stop`, not merely an unmanaged PID.
The runtime owns output limits, sensitive-data filtering, timeouts, cancellation, and process cleanup.
Dependency installation, network access, and scripts depend on backend approval policy and local prerequisites.

Under the default approval policy, one approval applies only to the current call. Later chat text cannot
substitute for an approval response. Team approvals must resume the original member call rather than
accidentally authorize another member. Linux command isolation depends on host support; failed diagnostics
must not be worked around by disabling security restrictions.

### Worktree lifecycle and current caveats

When enabled by the profile, `enter_worktree` and `exit_worktree` use Core's Worktree capability to
manage isolated directories. Entry creates/selects a worktree under the project's `.worktrees` directory
and binds its directory context. Exit keeps it by default; removal and discarding changes must be explicit.
Closing a runtime must not silently delete work products.

File tools can read the active `CwdContext`, but `ManagedCommandRuntime` fixes its process working
directory at construction. Therefore, `enter_worktree` does not guarantee that all already-created
command tools switch directories. Verify the actual command working directory, file location, and diff
ownership before relying on this combination. The existence of Worktree tools is not proof that every
execution path switches consistently.

Likewise, task queues do not automatically resolve multiple members writing the same file.
Assign distinct file scopes, or work in verified separate worktrees and integrate explicitly.

## V. Git, diffs, undo, and redo

UI Git operations go through Gateway, not direct Vite access to local files.

| Channel | Interface | Responsibility |
| --- | --- | --- |
| `/ws` | `project.git.status`, `probe`, `init` | Repository status, detection, explicit initialization |
| `/ws` | `project.git.switch_branch`, `create_branch` | Switch or create branches |
| `/ws` | `project.git.commit`, `push` | Explicit commit and push |
| `/ws` | `project.git.diff_status`, `turn_diff_list`, `turn_diff` | Current and per-turn changes |
| `/ws/git` | `project.git.diff_watch`, `diff_files_watch`, `diff_detail_watch` | Subscribe to summary, file list, and details |
| `/ws/git` | `project.git.diff_unwatch` | Unsubscribe |
| `/ws/git` | `project.git.discard_turn_changes`, `redo_turn_changes` | Undo or redo a specified turn's changes |

Shortened method names in each row retain the `project.git.` prefix.
Subscriptions belong to their WebSocket and are cleaned up on disconnect; notifications require
deduplication and debouncing. `ProjectDiffService` manages per-turn diffs, which are distinct from the
current workspace diff against Git. Before undo, check the relationship between current files and the
selected turn; this is not an unconditional overwrite of subsequent user edits.

An ordinary directory can still be edited before Git initialization, but Git operations should report
`GIT_NOT_INITIALIZED`. The system does not implicitly initialize a user project or search parent
directories for another repository just to run a Git command. Push also needs host-side Git credentials,
remote permissions, and networking; RPC support does not supply these automatically.

## VI. Swarm Code and recovery

Swarm Code uses the [Swarm execution chain](swarm-mode.md): the Leader creates members and tasks,
members consume mailboxes and tasks, and reports trigger acceptance and summary. Members use the Code
environment and must identify the project or worktree that owns their artifacts.

A reliable collaborative delivery requires:

1. Consistent project ownership for the Leader and members, or explicit individual worktree paths.
2. Actual member file writes and checks, with tool results rather than only plans.
3. Leader access to member artifacts and verification in the correct directory.
4. UI diffs for the directory actually changed, and a sidebar reflecting real members and tasks.
5. Attachment-tool delivery, not a server absolute path presented as a browser download link.

Refresh and session switching restore metadata, history, team snapshots, and persisted change information;
they do not mean a running child process has been recovered. See [Team recovery](../team-resume-recovery.md)
for failed-task handling. Stopping generation, undoing file changes, and terminating a background service
are separate operations, not substitutes for one another.

## VII. Troubleshooting and verification

| Symptom | Checks |
| --- | --- |
| Files appear in the default directory | Session project binding, runtime cache key, actual tool workspace |
| Bash denied or interrupted | Approval card, error code, timeout, isolation prerequisites; do not first assume competing writers |
| Files changed but diff is empty | Git repository status, correct project/worktree, established subscription |
| Only the Leader runs | Creation/messaging calls, mailbox execution, satisfied task dependencies |
| Model says done but tasks are blocked | Member failures, unresolved dependencies, missing acceptance; inspect states and tool results |
| Worktree file and command results differ | File context versus managed-command working directory |

Use a temporary Git repository to test “select project → edit through chat → run tests → inspect diff →
switch sessions and restore.” Add two members, dependency-based acceptance, failure recovery, and
successive approvals for Swarm tests. Never replace disk, exit-code, or protocol assertions with model claims.

Source and test entry points:

- [Code assembly](../../jiuwenswarm-server/src/main/java/com/openjiuwen/swarm/server/agent/CodeAgentComponents.java).
- [Worktree tools](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/WorktreeToolProvider.java)
  and [command runtime](../../jiuwenswarm-agents/src/main/java/com/openjiuwen/swarm/agents/tools/ManagedCommandRuntime.java).
- [Project and Git RPCs](../../jiuwenswarm-gateway/src/main/java/com/openjiuwen/swarm/gateway/channel_manager/web/WebHandlers.java)
  and [Git subscriptions](../../jiuwenswarm-gateway/src/main/java/com/openjiuwen/swarm/gateway/channel_manager/web/GitWebSocketService.java).
- [Per-turn changes](../../jiuwenswarm-common/src/main/java/com/openjiuwen/swarm/common/project/ProjectDiffService.java).
- [Command project lifecycle tests](../../tests/src/test/java/com/openjiuwen/swarm/tests/CommandProjectLifecycleIT.java)
  and [Swarm Code approval tests](../../tests/src/test/java/com/openjiuwen/swarm/tests/TeamCodePermissionIT.java).
- [Browser acceptance suite](../../tests/webui); see [WebUI development](../webui-development.md) for commands.
