# Team Code permissions and runtime resource ownership

## Failure mechanisms

- A pooled Core handler inherited process-wide `Runner.stop()`. Retiring one
  entry therefore removed tools belonging to unrelated, still-live entries.
- Local Team transport treated an interrupt as cancellation and did not handle
  the Core `permission.awaiting` event. Pending Bash calls could survive into a
  later ordinary turn, whose text was then mistaken for an approval answer.
- Core's synchronous approval-resume path emits tool results through a separate
  rail bridge. Single-Agent handling subscribed to it, but Team handling did
  not, so successful commands could have no result event in the browser.
- A later command can require another approval during the same resumed turn.
  The bridge previously omitted tool-call details and `permission.awaiting`.
  In addition, the pinned Core synchronous stream-resume wrapper replaces the
  session with its pre-invocation snapshot, discarding the new interruption.
  This is distinct from two members competing for filesystem write permissions.

## Repeated approval compatibility

`HistoryAwareCoreAgentHandler` routes `InteractiveInput` through Core's public
invoke boundary instead of the affected synchronous stream-resume wrapper.
This preserves the latest interruption state without reflection, copying Core
implementation, or replacing a dependency JAR. Returned interaction schemas
remain typed Runtime interrupts so pool cleanup can locate suspended sessions.
Normal requests retain their streaming path. Resume tool calls, updates, results
and permission events use the request-owned Rail bridge; the final invoke result
is still delivered. This compatibility path does not claim token-by-token model
streaming after approval: that remains dependent on Core's resume implementation.

Each new pending call requires a fresh card. A one-time approval never becomes a
member-wide or command-wide grant. Cancellation and rejection apply to the current
card, and an earlier answer cannot approve a later command.

## Completion and actionable failures

- A successful Leader summary alone cannot complete the team. After work settles,
  completion checks both the task board and invocation outcomes. Blocked, pending
  or running tasks and unsuccessful invocations produce `TEAM_INCOMPLETE`, not a
  successful run. The coordinator also rejects explicit completion over unfinished
  tasks or unsuccessful members. Listener cleanup after genuine completion remains
  distinct from user cancellation.
- Transport failures retain their error code and add a bounded exception type and
  sanitized message to the correlated member event/history. Credentials, network
  locations, absolute paths and control characters are removed from these details.
- Runtime prompts explain that Swarm file tools require workspace-relative paths:
  `game.js`, `tests/logic.test.js`, and `.` for listing the root. Absolute paths,
  traversal and symbolic-link escapes remain prohibited. Missing-file errors give
  an actionable listing hint rather than encouraging another sandbox path.
- A non-repository Git command keeps its failing exit code and returns
  `GIT_NOT_INITIALIZED`. A selected folder need not be a repository for file editing
  or testing. Git initialization requires user authorization; no user project is
  implicitly initialized or searched through its ancestors.

## Ownership and permission contract

`PooledCoreRunnerLifecycle` uses Agent Runtime's public hosted lifecycle API.
Immutable hosted declarations bind each lazily created entry, but only one
coordinator starts and stops the process Runner. Pool replacement and entry
eviction close the owned DeepAgent instead of stopping process resources. Each
production AgentCard ID also includes an instance generation, because Core rails
register resources under that ID. Public tool names and conversation IDs do not
change. No Core or Runtime dependency source is copied or modified.

Team permission interruptions remain part of the original active Team turn.
The WebUI receives `chat.ask_user_question` with a single-use `card_id`, the
member identity and the exact pending Core tool call IDs. An explicit `chat.send`
answer consumes that card only in the owning session and connection. The server
returns `runtime.accepted`; execution resumes through `ServeOrchestrator` with
`runtime.remoteToolResults`, after the preceding task lease has been released.
Duplicate, stale, malformed and cross-session answers cannot authorize execution.
All pending call IDs from one interrupted attempt are collected before a card is
published. Resumed rail results use the existing request-owned `ResumedToolEvents`
bridge, scoped to the member conversation and removed when that attempt returns.
They pass through the same event mapper and Team history path as normal results.

Default permission mode still asks. Full access follows saved backend policy;
it does not bypass unconditional privilege-escalation and system-install bans.
Ordinary chat text is neither an approval nor a rejection. Approval expiry is ten
minutes. Cancellation, disconnect and shutdown invalidate waiting cards and clear
pending Core state, including after a task lease has been released. The bounded
resumption executor belongs to the local Team transport.

This adapter handles permission interruptions only. Unsupported interactions fail
explicitly; they are not silently approved. Process restart does not resurrect
approval cards or automatically rerun their commands.

## Regression coverage

- `PooledCoreRunnerLifecycleTest`: shared startup, per-entry close, idempotent
  process shutdown and invalid binding.
- `SwarmToolCallRoundTripTest`: real Core file tool execution survives another
  Runtime handler's eviction and continues in the correct project.
- `PooledAgentHandlerTest`: cancellation can find an interrupted handler after
  its active task lease has been released.
- `AgentRuntimeLocalMemberTransportTest` and `E2ARequestDispatcherTest`: permission
  cards, exact call-ID resumption, one-shot answers, rejection and cancellation.
- `TeamCodePermissionIT`: a loopback model drives actual Code rails, Runtime,
  Team transport and managed Bash. Two successive approvals each produce exactly
  one project write; the second card is pending before the second command executes;
  rejection produces none; full access executes without an approval card. The
  next model request includes the matching ToolMessage, and the Team event sink
  receives the matching success or rejection result exactly once.
- `TeamDynamicExecutionChainTest` and `TeamRunCoordinatorTest`: a successful Leader
  cannot hide a failed member or a blocked integration task; genuine parallel work,
  dependency unlocking, recovery and completion cleanup remain covered.
- `TeamFailureDiagnosticTest`, `SwarmToolRegistryTest` and
  `RuntimePromptRequestTest`: bounded/redacted diagnostics, relative-path hints,
  non-repository Git failure without automatic initialization, and outgoing prompt
  guidance.
- `frontend/web/compat-tests/webui.spec.mjs`: the real shared WebUI approves a
  Team Code command through Gateway, receives `runtime.accepted`, removes the
  approval card and receives one final event plus the actual tool result. The
  test also checks the resulting file in the temporary project.

Run with JDK 21 and the verified isolated Maven repository documented in
`core-develop-compatibility.md`:

```bash
mvn -B -Dmaven.repo.local=/path/to/verified/repository clean verify -Pintegration
```

No cloud model or user project is used by these regression tests.

## Local verification (2026-10-10)

- `clean verify -Pintegration` with JDK 21, Core `0.1.17` at the pinned SHA in
  `core-develop-compatibility.md`, and Runtime `0.1.3`: 2455 tests, no failures or
  errors, one optional plugin-loader test skipped because its example plugin JAR
  was not installed.
- All 16 shared-WebUI browser cases passed against loopback fixtures, including
  expanding the Team permission card to inspect the command before approving it.
  The subsequent full-stack restart also restored Team members/tasks, project
  output, model selection and the single-Agent tool conversation context.
- Key lifecycle/approval classes have 85.7%-95.0% JaCoCo line coverage.
- Shared-WebUI preparation contract: five tests passed. Startup scripts passed
  `bash -n`; the working diff passed `git diff --check`.

These are deterministic local checks, not a new live-provider certification.
For manual verification, start a fresh Team Code task in the existing project.
An old approval card cannot survive a service restart; normal persisted history
is retained. Expand the permission card to inspect command details before using
the one-time approval action.

## Follow-up verification (2026-10-12)

- Final `clean verify -Pintegration` passed using JDK 21, the same pinned Core
  `0.1.17` / Runtime `0.1.3`, and the verified isolated Maven repository.
  Reports contain 2465 tests, zero failures/errors and one optional plugin-JAR
  fixture skip. Build log: `/tmp/swarm-team-fixes-final.log` (local artifact).
- The real Core approval regression verifies two approvals, approval followed by
  rejection, first-call rejection, exact ToolMessages, final answer delivery,
  one-time disk writes and the no-card full-access path. Transport unit tests
  additionally verify cancellation while the second card is pending.
- JaCoCo line coverage: failure diagnostics 100%; history/resume handler 95.2%;
  coordinator 88.1%; conversation service and local transport 87.5% each.
  Executable changed lines in tracked production Java files versus HEAD have
  85.6% coverage; that scope also includes pre-existing uncommitted changes.
- `git diff --check` passed. No user game files or Git repository were modified,
  no dependency JAR was replaced, and no live model was called by these checks.
- This follow-up did not restart services, rerun browser acceptance, commit,
  push or create a PR. The running WebUI stack still needs an explicit deployment
  and a fresh manual retry before claiming the user's game task is complete.
