# Web file delivery

## Implemented contract

The default Agent registry and Code registry both expose `send_file_to_user`.
Team leaders and local members inherit the registry of their active work mode.
The legacy `swarm.send_file` provider now requires a bound `SwarmToolContext`;
it no longer returns an empty tool list.

The toolkit validates an entire batch against its immutable workspace binding.
It returns structured file descriptors with `status=prepared`, not a fabricated
out-of-band delivery acknowledgement. The request's stream mapper emits
`chat.file` after the successful tool result, deduplicating by tool-call ID.
Single-Agent history stores this event alongside tool events. Team transport
retains the parent session, member identity and file event in team history.
Existing WebUI attachment rendering and history restoration consume this protocol.

Gateway serves the resulting session-scoped URL via `/file-api/download`.
GET and HEAD revalidate the session project and reject private paths, symlinks
and files in other registered projects. HTML is downloaded as an attachment
with a sandbox Content Security Policy, not executed in the Gateway origin.
The endpoint retains the existing local-user/loopback WebUI security model;
a session ID is a routing/binding constraint, not an authentication credential.

## Deliberate boundaries

- WebUI only; external channel delivery returns `UNSUPPORTED_CHANNEL`.
- At most 16 files per invocation and 4 MiB per file, matching Gateway limits.
- Only existing regular files inside the bound project are deliverable.
  A member using an external worktree must first publish its artifact into the
  parent project; this change does not grant download access to arbitrary roots.
- Download links address the current project file, not an immutable snapshot.
  Moving/deleting the file makes old links unavailable. Later edits change the
  downloaded content. Unsupported storage or channel behavior is not reported
  as successful.
- No global per-session path cache: duplicate stream notifications are suppressed,
  but a later intentional delivery of an updated file is allowed.
- The former toolkit had no production construction sites and used placeholder
  push/history/download methods. Mutable request setters and implicit global
  workspace discovery were removed; routing now belongs to the server stream.
- This is an adapted Java WebUI capability, not a claim of complete Python
  file-delivery parity. The recorded 0.2.5 archive could not be fetched during
  this fix (TLS connection failure). The current external WebUI contract and
  existing Java migration were inspected; newer Python asset staging is not
  silently claimed as implemented.

## Verification

- `SendFileToolProviderTest`: actual registration/invocation, Unicode HTML,
  batch validation, malformed input, size/cancellation bounds, private paths,
  traversal, symlink escape and unsupported channels.
- `SendFileExecutionTest`: local fake model drives the real Core streaming
  loop in work and code modes; verifies declared schema, complete ToolMessage,
  one file event and persisted history after reopening the session store.
- `QueryChunkEventMapperTest`: Rail and Core result formats, duplicate
  notifications, errors and parent-session download URLs.
- `E2ARequestDispatcherTest`: file events survive session/sequence enrichment,
  reach the wire exactly once, retain subsequent text and persist to history.
- `AgentRuntimeLocalMemberTransportTest`: member file event forwarding uses
  the parent WebUI session rather than the member's internal conversation.
- `WebUiHttpHandlerTest`: real loopback GET/HEAD, safe attachment headers,
  session-store reload, cross-project rejection and symlink replacement.

No real model key or external file upload is needed for these tests.
Running services must be rebuilt and restarted before they expose the new tool.

### Browser acceptance (2026-10-12)

An isolated packaged Server/Gateway and the external Python-branch Vite page
passed ordinary Agent, Agent Code and Team Code leader delivery scenarios.
A local fake model drove the real tool loop. Chromium clicked the download
button, verified the Unicode filename and byte-for-byte HTML content, checked
HEAD, then refreshed and recovered the attachment from backend history.
Member-to-parent event routing is covered separately by the Java transport test;
this browser run does not claim a new multi-member collaboration acceptance.

Evidence for this run is under
`workspace/test-artifacts/file-delivery-20261012-8xqTdp`:
`result.json`, `events.json`, `model-requests.json`, downloaded HTML and
one screenshot per scenario. The isolated services were stopped afterwards.
That isolated run did not restart the user-facing 5174 stack.

The subsequent deployment rebuilt and restarted Server, Gateway and Vite on
18093/18999/5174 with the existing data directory and saved model configuration.
Real `deepseek-flash` requests passed Agent work, Agent Code and Team Code leader
delivery through the browser. Each scenario produced one `chat.file` event with
no `chat.error`; the Unicode HTML download matched the original bytes before
and after refresh. Evidence is under
`workspace/test-artifacts/file-delivery-live-20261012-9FYjuK`, including
`result.json`, `events.json`, `deployment.json` and screenshots. This acceptance
does not certify multi-member artifact publication from separate worktrees.

Final Java gate: `mvn -B -o verify -Pintegration` passed using JDK 21 and the
existing isolated Maven repository: 2,481 tests, no failures/errors, one existing
optional plugin-fixture skip. Resource-index verification and `git diff --check`
passed. The new toolkit's measured line coverage was 71/77 (92.2%); the provider
was 3/3. No Core/Runtime dependency version or local dependency JAR was changed.
