---
description: Repository rules for the JiuwenSwarm 0.2.5 Python-to-Java migration.
---

# AGENTS.md

This file applies to the entire `jiuwenswarm-java` repository. It defines
stable, verifiable rules for humans and coding agents that continue the
JiuwenSwarm Python `0.2.5` to Java migration.

Prefer source code, executable tests, and repository metadata over class names,
comments, memories, or apparent file coverage. If facts conflict, use this
order of authority:

1. system, tool, and current user instructions;
2. the nearest applicable `AGENTS.md`;
3. the root `pom.xml` and module POMs for build and dependency facts;
4. current source code, call sites, and tests for observable behavior.

Frontend changes must also follow
`jiuwenswarm-channel/web/frontend/AGENTS.md`. Any future nested `AGENTS.md`
adds rules for its subtree and does not replace this file unless it explicitly
says so.

## Mission and Compatibility Baseline

- The behavior baseline is the Python archive for branch `0.2.5`. The package
  reports the internal version `0.2.5.beta1`.
- The WebUI frontend is the Python `v0.2.7` source (baseline commit
  `2aa7fea7e55fbe1edaae0d468ef666b088c76fa9`) maintained directly in this
  repository at `jiuwenswarm-channel/web/frontend`; see its `JAVA-BACKEND.md`.
  The legacy `JIUWENSWARM_BACKEND` switch and the patch-tool workflow are
  removed: Java is the only backend mode, and `/api`, `/ws`, `/ws/git`, and
  `/file-api` go to Gateway. This UI integration does not change the Java
  behavior migration baseline.
- If `../jiuwenswarm-0.2.5` is absent, obtain the exact `0.2.5` archive from
  the canonical upstream and verify its digest before using it as a baseline.
  Do not substitute a moving upstream branch, an unverified
  checkout, or another developer's modified baseline.
- Read the project version and Java release from the root POM. Compatibility
  comparisons use `0.2.5`; do not mechanically convert `0.2.5.beta1` into a
  Maven version.
- The goal is equivalent observable behavior, protocols, lifecycle ownership,
  security boundaries, persistence, and failure semantics. It is not a
  line-by-line rewrite or a one-Python-file-to-one-Java-class exercise.
- The supported first-release strategy is hybrid. Static resources belong in
  the resource JAR. Approved Python and JavaScript skill runtimes remain
  controlled external processes. Do not duplicate a heavy Python ecosystem in
  Java unless the task explicitly changes the distribution strategy.
- `jiuwenswarm/extensions/clawee.py` is explicitly excluded from the current
  extension migration.
- `jiuwenswarm/symphony` is currently excluded. Do not expose empty Symphony
  search, graph, or retrieval tools as working capabilities. Reconsider the
  exclusion only after verifying the corresponding Java capability in the core
  repository and documenting an `adapted-java` or `hybrid-runtime` design.
- `agent/workspace/skills` is excluded from the Java resource JAR by owner
  decision and must not be restored into packaged resources.
- Read the supported platform from the Linux doctor
  script. Do not claim unverified Windows, macOS, HarmonyOS, or ARM64 support.

## Scope and Change Discipline

- Inspect `git status`, the current branch, and every intended target before
  editing. Existing tracked and untracked changes belong to the user unless
  proven otherwise.
- Do not clean, reset, overwrite, stage, commit, or include unrelated changes.
- Analysis, review, diagnosis, or planning does not authorize implementation,
  remote writes, deployment, or PR operations.
- Before migrating a capability, read its Python implementation, Python tests,
  callers, Java implementation, nearby Java tests, and matching migration
  entries. A same-named file alone is insufficient evidence.
- Prefer small, bounded changes. Record adjacent defects instead of expanding
  scope opportunistically.
- Never create the appearance of completion by deleting behavior, swallowing
  errors, returning empty success payloads, adding unconditional no-ops, or
  disabling tests.
- A stub must not be registered or advertised as an available capability.
  Return a stable unavailable/not-implemented error at the boundary instead.

## Repository Layout and Ownership

| Path | Responsibility | Boundary |
|---|---|---|
| `jiuwenswarm-resources` | Versioned configuration, templates, and migration metadata | No Java business logic; resource changes require migration updates |
| `jiuwenswarm-common` | Shared DTOs, E2A/schema, security, configuration, sessions, resources, external-runtime contracts, and extension SPI | Must not depend on Gateway, Agents, Extensions, or Server |
| `jiuwenswarm-gateway` | Channel lifecycle, Web/TUI/SSH/IM transports, routing, Cron, and Gateway hooks | Must not contain Agent inference implementations |
| `jiuwenswarm-agents` | Swarm assembly, prompts, rails, tools, memory, skills, and team adapters | Must not own Spring Server startup or Gateway transports |
| `jiuwenswarm-extensions` | Built-in extensions, AgentOS, YuanRong, and plugin runtime adapters | Preserve failure isolation and closable lifecycle |
| `jiuwenswarm-server` | AgentServer process, composition root, E2A dispatch, runtime coordination, and stream mapping | Compose lower layers; do not duplicate their reusable logic |
| `tests` | Cross-module compatibility, integration, system tests, and golden fixtures | Unit tests stay beside their production module |
| `scripts` | Linux doctor, runtime setup, build, and NFS operations, plus the independent Node bridge project (`package.json`, `bridge/*.js`, `test/`) | Not part of the Maven reactor; the Node project uses its own lockfile and Node 20+; tests must not request sudo or alter real NFS state |
| `jiuwenswarm-channel` | Desktop shell (`desktop`) and the in-repository `v0.2.7` WebUI frontend (`web/frontend`) | Desktop packages the frontend dist via `swarm.web.dist`; frontend rules live in `web/frontend/AGENTS.md`; Java is the only backend mode |

The root POM defines the actual reactor and dependency direction. Decide
ownership before adding a cross-module interface. Use a small port, SPI, or
runtime binding to inject host behavior; never introduce a dependency cycle.

When adding a module, document its responsibility, dependency direction, test
ownership, and distribution method, then update the root POM and README. Never
create a second module whose name differs only by a
misspelling, case, or punctuation. A misspelled `jiwenswarm-agents` tree has
existed in repository history, so audit non-reactor Java roots and duplicate
fully qualified class names before delivery.

## How to Assess Migration Status

`AGENTS.md` is not a status ledger. Do not add commit-specific counts or a list
of files claimed complete here. Such snapshots become stale quickly.

For every status claim:

1. capture the current Git SHA and branch;
2. search production code for placeholders, unsupported paths, reflection,
   unconditional empty results, and test-only bindings;
3. trace the capability from a real entry point through the composition root;
4. run behavior tests against the Python `0.2.5` contract;
5. report any active difference or missing runtime dependency.

An existing class, successful compilation, a mock-only test, or a method that
returns an empty collection does not prove migration. Be particularly careful
when auditing adapters, lifecycle managers, hooks, skills/SkillDev, sandbox,
teams/A2X, A2UI, observability, and broad Web/E2A RPC surfaces: these areas have
historically contained partial translations and placeholders.

Use only these status meanings:

- `migrated`: the real entry point is reachable and its required behavior tests
  pass;
- `adapted-java`: behavior is intentionally different for a documented Java or
  security reason, with compatibility tests for the public boundary;
- `hybrid-runtime`: the Java host safely manages a declared external runtime;
- `migrated-runtime-binding-required`: implementation is complete but hidden
  unless a real backend is bound and probed;
- `partial`: meaningful behavior exists, but the complete contract does not;
- `blocked-by-implementation`: a required implementation or upstream API is
  missing;
- `excluded`: deliberately outside scope with a recorded reason.

## Migration Workflow and Traceability

For each migration unit:

1. Record the Python source, Python tests, Java target module, baseline digest,
   callers, and prerequisite capabilities.
2. Extract input/output fields, configuration precedence, defaults, event names
   and ordering, persistence format, concurrency, timeouts, cancellation,
   resource cleanup, error codes, logging, and security constraints.
3. Select and document one migration handling category from the list above.
4. Design typed public contracts, ownership, and test seams before translating
   implementation. Do not reproduce Python global state, dynamic dictionaries,
   monkeypatching, or implicit reflection as Java architecture.
5. Add a failing compatibility test or golden fixture, implement the smallest
   real vertical slice, then cover errors, cancellation, restart, and cleanup.
6. In the handoff, list aligned behavior, intentional differences, remaining
   blockers, and the exact gates run.

Java-idiomatic internals are encouraged. Protocol conversion belongs in
dedicated adapters/codecs; business code must not scatter unchecked
`Map<String, Object>` casts.

## Protocol and Public Contracts

- E2A, WebSocket, ACP/A2A, persisted JSON/YAML, documented APIs, README
  examples, and frontend-consumed payloads are public contracts.
- Preserve field names, enum values, event types, error codes, ordering, and
  absent/null semantics. Prefer additive compatibility.
- Do not confuse or regenerate request, session, channel, stream, tool-call,
  team, member, task, or operation IDs.
- Stream sequence numbers must increase monotonically per request. A terminal
  event must occur exactly once.
- Unknown methods and unsupported modes return stable explicit errors; they do
  not silently fall back to a different mode.
- Public class names must match filenames. Search the full tree for old names,
  case conflicts, and duplicate FQCNs after any rename.

## Model Streaming, Prompting, and Tools

- Preserve genuine incremental reads. Never buffer a complete model or SSE
  response merely to simplify mapping.
- Test first chunk, normal completion, partial-output failure, cancellation,
  downstream close, and upstream disconnect.
- Backpressure, failure, and cancellation propagate through the entire chain.
  Every terminal path closes HTTP bodies, streams, futures, and connections.
- Preserve `llm_reasoning -> chat.reasoning -> reasoning history -> WebUI`.
  Do not merge reasoning into the answer or rely only on `<think>` parsing when
  a provider supplies structured reasoning.
- Preserve `tool_calls -> chat.tool_call` and
  `tool_output -> chat.tool_result`. The next model request must contain the
  complete assistant tool call and matching ToolMessage. Execute each stable
  call ID at most once.
- Use stable system prompts for Agent identity, task execution, and response
  rules. Inject model, mode, language, channel, current date/time, runtime, and
  workspace context before every model call.
- Test the order and merge rules for RuntimePrompt, ResponsePrompt,
  Filesystem, Skill, Security, and other rails.
- Use provider defaults for sampling unless Python behavior or explicit user
  configuration overrides them.
- Isolate provider-specific wire formats behind ModelClient adapters. An
  OpenAI-compatible endpoint does not imply complete Anthropic or vendor-native
  protocol support.
- Register tools through Provider/Registry contracts. Expose a schema only
  when a real backend is available in the current environment.
- Tool schema, validated arguments, execution, events, and ToolMessage must use
  the same stable tool ID.
- Validate unknown fields, duplicate call IDs, output limits, sensitive output,
  timeout, and cancellation.
- File tools stay within canonical workspace roots and reject symlink escape.
  Network tools validate SSRF targets and every redirect. Process tools pass an
  argument list and never concatenate a shell command.
- High-risk tools require permission and user approval before execution, then
  output redaction. Any hook, MCP server, or model rewrite of a tool name or
  arguments must repeat schema, path, and permission validation.

## Sessions, Runtime Ownership, and Recovery

- Session creation is idempotent. Validate IDs, canonical paths, and symlink
  containment.
- Replace metadata atomically and lock appended history across threads and
  processes. Do not share mutable unlocked JSON between processes.
- History must reconstruct text, reasoning, assistant tool calls, tool results,
  errors/cancelled partial output, and the conversation state required by the
  next turn.
- Allow at most one active generation per session. A single owner handles
  disconnect, interrupt, shutdown, task counts, and runtime bindings.
- Runtime creation uses single-flight semantics. Use typed leases and explicit
  lifecycle states; adapters must not maintain a second hidden runtime cache.
- Delayed cleanup, cold-start retries, and background futures must be tracked,
  cancellable, and drainable. Test them with an injected clock, not sleeps.
- Start failure and normal shutdown release resources in reverse creation
  order. Use bounded executors, bounded queues, named threads, and cooperative
  cancellation. Do not create raw business threads or unbounded cached pools.
- Timeouts participate in completion races. When either side completes,
  cancels, or disconnects, close the other side and complete only once.

## Hook, Rail, Skill, Sandbox, and Team Rules

- Rail before/after/error/stop order, context mutation, short-circuiting, and
  cleanup are compatibility contracts.
- Python `HooksConfig` maps to the Java consumer type `HooksConfig.Config`;
  `match(...)` belongs to the inner configuration type.
- `HookResult` must preserve `decision`, `reason`, `modifiedInput`,
  `additionalContext`, and structured stdout. Never remove required fields to
  bypass compilation.
- Skill state changes are atomic, locked, path-safe, and versioned. An install,
  uninstall, evolution, or rollback increments a library revision and drains
  affected Agent runtimes.
- Downloaded skills require explicit action, source validation, archive limits,
  path/symlink checks, manifest validation, and approval before executable
  content can run.
- SkillDev uses a persistent, resumable state machine and a real event stream.
  Generated files remain isolated until validation and approval complete.
- Jiuwenbox's bundled Python service script has been removed from the packaged
  resources by owner decision (2026-10-19). Java still owns probe/start/stop,
  health, timeout, cancellation, policy binding, redaction, and process-tree
  cleanup; internal-mode startup returns a stable `JIUWENBOX_START_FAILED`
  error while the script is absent. Server startup must not download it
  implicitly.
- Team bindings and entity metadata preserve the Python-compatible persistence
  formats. Local and distributed Team runtimes have explicit owners and
  lifecycle states.
- Child/member permissions may remain equal or become stricter; they must never
  expand leader/parent permissions or inherit transient secrets.
- Distributed Team failures must not silently create a local replacement
  member after remote execution has begun.
- Do not use sudo, `systemctl`, or host database management commands to start or
  mutate PostgreSQL automatically. Probe it and return actionable diagnostics.

## Configuration, Security, and Sensitive Data

- Preserve Python configuration precedence, defaults, and hot/cold reload
  semantics unless an intentional difference is recorded.
- Preserve supported behavior for `JIUWENSWARM_DATA_DIR`, `JIUWENSWARM_ROOT`,
  `JIUWENSWARM_RUNTIME_DIR`, `JIUWENSWARM_NODE`, `JIUWENSWARM_PYTHON`, and
  existing `WA_*` variables. Read additional environment names from current
  code instead of inventing them.
- API keys, tokens, Authorization headers, private keys, and sensitive full
  paths must not appear in logs, exceptions, WebSocket responses, fixtures,
  Git remote URLs, or PR text. Public configuration returns only a mask or a
  configured/not-configured state.
- Normalize external paths, resolve real paths, and verify containment. Reject
  absolute paths, traversal, symlink escape, and unsafe archive entries.
- External processes may run only declared entries. Restrict environment,
  arguments, duration, output size, and process descendants.
- WebSocket authentication/Origin, SSH host keys/known_hosts, temporary-key
  TTLs, remote registry credentials, and sandbox policies use secure defaults.
  Disabling a check requires a separate explicit unsafe flag and a constrained
  environment.
- Default unit and integration tests do not access real cloud models, IM
  accounts, YuanRong, WhatsApp, registries, or user credentials.

## Dependencies, Core Repositories, and Hybrid Runtimes

- The root POM and its dependency management are authoritative for Java
  dependency versions. Do not assume that Agent Teams, a sandbox provider, or
  any transitive API is available merely because Python `_deps` or a Java
  source import mentions it.
- Agent Server translation must use the public interfaces from the sibling
  `../agent-runtime-java` repository on its `develop` branch. Read that
  repository's current POM, service SPI, implementation call sites, tests, and
  repository rules before changing a runtime-facing contract. Never recreate
  runtime DTOs or SPIs under a Swarm package.
- `agent-runtime.version` in the root POM is the default released baseline.
  Development against a newer `develop` commit must use
  `scripts/build-with-agent-runtime-linux.sh`, which installs a SHA-qualified
  local Maven version and passes that exact version into the Swarm reactor.
  Never install moving `develop` sources under an unqualified release version.
- Swarm ingress code may adapt WebSocket/E2A envelopes to
  `ServeOrchestrator`, `ServeRequest`, `QueryChunk`, and
  `QueryStreamObserver`. It must not bypass `ServeOrchestrator` to call a Core
  `Runner` directly. Runtime implementation features belong upstream unless a
  Swarm-specific adapter boundary is documented.
- Use released/pinned Maven coordinates. Do not copy core source into this
  repository and do not create a Java `_deps` snapshot. Python `_deps` exists
  only for behavior traceability.
- If a missing capability belongs to core, inspect the exact published API and
  `../core-java-repo`. Core changes use a separate repository, branch, tests,
  and PR; Swarm then consumes an explicit version.
- Before changing core, read its current `AGENTS.md` and POM. It currently
  targets JDK 17, while this repository targets the release declared in its own
  root POM. Re-verify both facts instead of relying on this sentence alone.
- Never rely on an unpublished JAR silently overwriting the same version in
  `~/.m2`. For local integration, use an isolated Maven repository or an
  immutable SHA-qualified Maven version, and record the upstream SHA, artifact
  version, and build JDK.
- Maven, Gradle, npm, or pip must not download dependencies during plugin or
  Agent request execution. Installation scripts and manifests own external
  runtime setup; heavy skill dependencies are installed explicitly by skill ID
  or component.
- Use `npm ci`. Do not rewrite a lockfile with an unrelated npm version unless
  dependency work is explicitly in scope.

## Java and Coding Standards

- Build and runtime require the Java release declared in the root POM. The
  current project policy is release 21; Java 17-style source is preferred where
  practical, but a Java 17 runtime is not supported.
- Frontend and Node bridge work require Node 20+. Hybrid Python runtimes require
  Python 3.11-3.13.
- Prefer the Maven Wrapper when present; otherwise use Maven 3.9.16 through
  `MAVEN_CMD` or PATH. Verify its active JDK with `"${MAVEN_CMD:-mvn}" -version`;
  do not rely only on `java -version`. This checkout currently has no wrapper.
- Use UTF-8, four spaces, no tabs or trailing whitespace, and no lines longer
  than 120 narrow characters. Imports are explicit, grouped, and sorted;
  wildcard imports are forbidden.
- Use SLF4J with `private static final` loggers. Reuse shared Jackson
  `ObjectMapper` and HTTP clients; do not create one per call.
- Do not add Lombok to new code by default. Public/protected APIs need complete
  Javadoc. Exceptions match the abstraction level and preserve causes. Do not
  catch `Throwable`, `Exception`, or `RuntimeException` directly.
- Return empty containers instead of `null`; use `Optional` for genuinely
  absent scalar values. Do not hide unchecked conversions behind broad
  suppressions.

Before modifying Java production or test code, read
`.claude/skills/coding-standard-full/SKILL.md` completely. Then load the full
baseline categories in this order:

`G.FMT -> G.NAM -> G.DCL -> G.MET -> G.CTL -> G.EXP -> G.ERR -> G.CMT -> G.OTH`

Load applicable scenario groups as well:

- object lifecycle: `G.OBJ`;
- collections/generics: `G.COL -> G.PRM -> G.TYP`;
- concurrency: `G.CON -> G.TYP -> SEC_EXT`;
- logging: `G.LOG`;
- files/paths: `G.FIO -> G.PRM -> G.TYP`;
- serialization: `G.SER`;
- external input, secrets, or process execution:
  `G.SEC -> G.EDV -> G.FIO -> G.OTH -> SEC_EXT`.

If scope expands, read the newly applicable categories before editing further.

## Testing and Verification

- All Java tests use JUnit 5. Prefer AssertJ, Mockito, Awaitility, and
  `@TempDir`. Do not add JUnit 4 or use `Thread.sleep` for synchronization.
- Map Python fixtures/conftest to fixture classes, `@BeforeEach`, and
  `@TempDir`; parametrize to `@ParameterizedTest`/`@MethodSource`; monkeypatch
  to injected environment, clock, filesystem, or transport; async mocks to
  deterministically completed or failed futures.
- Map `pytest.raises` to AssertJ exception assertions. Use assumptions with an
  actionable reason for environmental skips; use `@Disabled` only for
  permanently unavailable behavior.
- Untagged tests are fast unit tests. `compatibility` tests cover Python `0.2.5`
  behavior and run by default. `integration`, `system-test`, and `slow` run only
  through their explicit profiles/groups.
- Put single-class tests in the owning module. Put cross-module protocols, real
  external JAR loading, loopback SSH, full WebUI flows, and golden fixtures in
  `tests`.
- Compatibility tests compare external behavior, not Python implementation
  details. Record unavailable behavior accurately instead of adding a large
  disabled suite.
- New or modified production code should reach at least 80% line coverage.
  Getter/constructor-only tests do not satisfy the intent of this gate.

Common gates:

```bash
scripts/doctor-linux.sh
"${MAVEN_CMD:-mvn}" -version
"${MAVEN_CMD:-mvn}" -B test
"${MAVEN_CMD:-mvn}" -B clean verify -Pintegration

npm --prefix scripts ci
npm --prefix scripts test

npm --prefix jiuwenswarm-channel/web/frontend ci
npm --prefix jiuwenswarm-channel/web/frontend run build
npm --prefix jiuwenswarm-channel/web/frontend run test:java-backend
# Java is the only frontend backend mode; the JIUWENSWARM_BACKEND switch is gone.
# test:settings-panel currently has pre-existing upstream failures; verify
# against a clean HEAD run before attributing new failures.

bash -n scripts/*.sh scripts/nfs/*.sh
git diff --check
git status --short
```

Run ShellCheck when available. Run `system-test` and `slow` only when the task
requires them. Shared protocol, session, concurrency, tool, extension, Team, or
Server composition changes require integration tests. Release changes also
require executable-JAR startup and resource installation tests in both
development classpath and packaged-JAR modes.

If a gate fails, fix it or report the exact blocker. Do not claim completion,
commit, or push while concealing a failed gate. The final report lists commands
actually run, results, skips, and checks unavailable in the environment.

## Resource and Script Rules

- Resource installation rejects absolute paths, traversal, and symlink escape;
  preserves documented merge/overwrite semantics; and never overwrites an
  existing user `.env`.
- Extract built-in skills to the user data directory before Node/Python
  execution. Never give an external runtime a JAR-internal URL.
- Linux operational scripts validate parameters, remain idempotent, and state
  sudo prerequisites explicitly. Tests must not mount/unmount real NFS or
  request sudo.
- Keep `run_gateway_acp.sh` blocked until a real Java ACP main entry point is
  implemented and tested.

## Multiple Environments and Git Delivery

- Start new work from the current remote base selected by the user. Record its
  SHA and the Python baseline digest. Do not assume a long-lived development
  branch is current or exclusively owned.
- Prefer one capability owner, branch, and PR. Land shared DTOs, SPIs,
  configuration schemas, and event protocols before dependent branches.
- Before using a shared branch such as `dev-ljy`, fetch it, compare divergence,
  inspect the worktree, and confirm that another environment is not writing it.
- Never force-push, use force-with-lease, or push directly to `main`. Do not
  approve or merge a PR automatically.
- A remote write requires an explicit current user request. Before executing
  it, report the local-to-remote branch, commit range/SHA, and PR target or API
  operation. Prior historical approval is not authorization for a new write.
- Fetch and integrate the latest target branch before delivery, then rerun the
  gates on the integrated tree. Resolve conflicts by behavior contract, not by
  blindly selecting ours/theirs.
- Give each environment its own `JIUWENSWARM_DATA_DIR`, ports, runtime
  directory, and, when needed, Maven local repository. Check port ownership;
  never kill an unidentified process.
- Do not commit `.env`, API configuration, runtime data, `node_modules`, venvs,
  caches, `target`, `dist`, IDE files, or a local Maven repository. Credentials
  never belong in fixtures.
- Before delivery, use `git ls-files` and path audits to find misspelled
  modules, case conflicts, trailing-space paths, duplicate FQCNs, and filename
  versus public-class mismatches.
- Configure Git identity at repository or command scope; do not modify a
  developer machine's global identity.

## Definition of Done

A migration unit may be marked `migrated` only when all applicable conditions
are true:

- Python source, callers, and behavior contracts are traceable, and intentional
  differences/exclusions are justified.
- The Java path is reachable from a real composition root, not isolated by a
  misspelled directory, missing registration, or test-only wiring.
- Normal, error, timeout, cancellation, reconnect/restart, and shutdown behavior
  is covered in proportion to risk.
- Protocol, history, configuration, persistence, and security boundaries have
  compatibility or integration evidence.
- A missing real backend is not advertised as an available empty capability.
- The change introduces no unconditional stub/no-op, silent empty success,
  leaked thread/stream/process, or sensitive logging.
- README/examples and test documentation agree with the implementation.
- Applicable Maven, Node, frontend, shell, coverage, packaging, and diff gates
  pass.
- The worktree contains only intended changes, and delivery notes list all
  remaining partial or blocked capabilities.

Otherwise use the precise non-complete status that matches reality.
