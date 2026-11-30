# Team Code resume recovery

## Reproduction and causes

The 2026-10-12 live game acceptance resumed the same session after a provider
balance failure. Billing recovered, the generated game passed its checks, but
the Team turn still failed. Browser reconnection and task execution recovery are
different contracts; that run was not a cold-process restart test.

The captured events and execution paths identified these defects:

1. `TeamRunCoordinator.openRun` restored non-terminal tasks only from `idle`
   snapshots. Resuming a `failed` run silently dropped pending/blocked tasks.
   Separately, member execution errors were converted to task cancellation.
2. The local transport exposed its completion future before its cleanup
   callback necessarily ran. Dependent mailbox dispatch could reopen the same
   member scope while the old scope was still registered. Terminal observer
   signals could also precede the return of `streamQuery` and pool-lease release.
3. Initial tasks and reentrant mailbox work did not always share a registered
   per-member queue before execution began. The task-board scheduler could also
   enqueue an initial task a second time.
4. The inherited Core edit tool expected `path/old_text/new_text`, whereas the
   live request used `file_path/old_string/new_string`. Its exception terminated
   the member. The Stream Rail ignored the callback exception and emitted an
   empty result that downstream mapping treated as success.

These are application lifecycle and adapter failures, not evidence that several
agents were competing for an operating-system write permission.

## Implemented behavior

- Preserve the full task graph when opening the next user turn. Interrupted
  running/review/planning tasks and failed tasks become pending; completed and
  explicitly cancelled tasks keep their status and timestamps.
- Persist execution failures as `failed`, not `cancelled`. Dependency failures
  leave downstream tasks blocked. Failed tasks are not automatically retried
  repeatedly within the current turn: a new user turn is the retry boundary.
- The Python WebUI task status vocabulary lacks `failed`; live task events and
  restored task snapshots project it as `blocked`, retaining
  `execution_status=failed`. Model task queries and durable state retain the
  actual failure state.
- Release member scopes before publishing completion, including cancellation.
  Successful/failed stream completion waits for `streamQuery` to return.
- Register each member's queue slot before invoking a transport. Initial work,
  dynamic tasks and mailbox messages use that queue; different members may run
  concurrently. Initial task IDs are excluded from duplicate dynamic scheduling.
- Provide a workspace-bound `edit_file` with an explicit schema:
  `path`, `old_string`, `new_string`, optional `replace_all`. Paths remain
  workspace-relative. Invalid input, missing/ambiguous matches, oversized files
  and path escapes return structured errors. Writes use the existing atomic
  workspace writer. Empty replacement strings are valid.
- Tool exceptions emit a correlated, redacted failed result, never empty success.

## Safety and recovery limits

No approval is replayed, no failed record is deleted, and no task is marked
completed merely because a model claims success. `update_task` still cannot
force completion: the executing member must complete its work. An unsuccessful
invocation still prevents the current turn from being reported as successful;
a later successful mailbox response does not prove that the failed work ran.

Old snapshots may already contain incorrectly cancelled tasks or may have lost
tasks during an earlier resume. This patch cannot infer the user's intent from
such records. Do not reopen all cancelled tasks automatically or manufacture
missing tasks: reconstruct them explicitly from history with user authorization.

Pending approval cards do not survive process restart. Browser reconnection,
task graph recovery, and replay of a partially executed external command must
not be represented as equivalent forms of recovery.

## Regression coverage

- `TeamRunCoordinatorTest`: full failed-run graph restoration, preservation of
  completed/cancelled tasks and dependencies.
- `TeamDynamicExecutionChainTest`: idle/failed recovery through Core task
  reconstruction, claiming, completion and dependent-task release.
- `AgentRuntimeLocalMemberTransportTest`: immediate completion-dependent reentry,
  stream-return ordering, repeated approval, rejection and cancellation cleanup.
- `SwarmToolRegistryTest`: edit schema/execution alignment, invalid paths and
  arguments, ambiguous matches, replacement and deletion.
- `StreamToolFailureTest`: callback exceptions produce a failed correlated event
  without exposing credentials.
- `SwarmToolCallRoundTripTest`: a loopback fake model drives the real Core loop,
  receives an invalid-edit ToolMessage, corrects the request and edits the file;
  both call IDs are preserved in subsequent model requests.

These tests do not certify a new live-provider or browser acceptance run.
Use JDK 21 and the isolated verified Core repository described in
`core-develop-compatibility.md`; do not overwrite shared same-version JARs.

## Local verification (2026-10-12)

`mvn -B -o -Dmaven.repo.local=/tmp/swarm-core-09690c-i2eM0v/repository clean verify -Pintegration`
passed with JDK 21: 2472 tests, zero failures/errors and one optional plugin-JAR
fixture skip. Local build log: `/tmp/swarm-resume-fixes-final.log`.
`git diff --check` also passed.

JaCoCo unit-test reports cover 183 of 222 executable added/modified lines
(82.43%) across the seven production files touched by this recovery fix,
measured against HEAD. This diff also includes existing uncommitted changes;
the number is an aggregate, not a per-class or live-system coverage claim.

Services were not restarted or redeployed by this fix. A fresh live-provider
acceptance and a deliberate two-process restart test remain separate checks.
