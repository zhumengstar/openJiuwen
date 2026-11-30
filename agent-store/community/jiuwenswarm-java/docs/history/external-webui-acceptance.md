# External WebUI acceptance record

Historical evidence from before the in-repository frontend migration. These
results do not certify the merged Runtime 0.1.4 tree. Current startup and gates
are documented in [`../webui-development.md`](../webui-development.md).

## Scope

This change integrates the external Python **v0.2.7** WebUI at
`2aa7fea7e55fbe1edaae0d468ef666b088c76fa9` with the Java Gateway and AgentServer.
The Java behavior migration baseline remains **0.2.5**; this is not a full
0.2.7 backend migration. Initial acceptance used Core **0.1.16**, Runtime
**0.1.3**, and JDK **21**. Delivery integration retains the target `develop`
branch's Core **0.1.17** requirement; the initial results below do not certify
that upgrade. No existing dependency JAR was replaced and no Core source was
copied into Swarm. The subsequent **2026-10-10 shared-branch acceptance** section
below supersedes the earlier Core blocker and manual-service state.

`frontend/web` now contains a versioned patch, digest manifest, reversible patch
tool and compatibility tests, not an independent frontend fork. See
[external-webui.md](external-webui.md) for installation, build and startup.

## Production corrections

- Runtime-owned internal tool IDs prevent a later session from replacing another
  session's file/command tools. Model-visible names and call IDs stay unchanged.
- Runtime prompt sections now reach Core's actual model request, rather than only
  a preview message list. Workspace bindings remain explicit.
- Rail/Core tool events share normalization and call-ID deduplication. A bounded,
  ordered sender preserves sequence order and a unique terminal result.
- Approval suspends before side effects; allow resumes the real tool, while reject
  supplies a failed ToolMessage. Resumed tool events reach the browser exactly once.
- Fresh startup no longer invents an empty model card from a provider-only default.
  JSON import, backend persistence and saved-default selection work without keys
  being supplied to Vite or returned to the browser.
- Session history has the 0.2.7 cursor contract. Newly created Core conversations
  restore user/assistant/tool history through public context APIs, including after
  runtime eviction; existing conversations do not receive the same prefix twice.
- History pagination does not own the Agent processing/stop-button lifecycle.
- Team snapshots distinguish live and durable state. Later turns retain completed
  tasks and member snapshots without re-executing old work. Normal mailbox closure
  no longer marks a completed member as cancelled.
- Code diff lists include the files expected by the 0.2.7 cards. Member changes and
  Leader verification use the same project directory.
- Free search distinguishes usable results, no results, rate limiting and network
  errors. Fetch redirects remain bounded and each destination is validated.
- Java-mode HTTP initialization reports unsupported login/application plugins
  truthfully. File access goes through Gateway path checks, never Vite filesystem
  middleware. Unknown model context capacity stays unknown.

## Deterministic evidence

Initial local gate, 2026-10-09 (Core 0.1.16):

| Check | Result |
|---|---|
| Full Maven `clean verify -Pintegration` | 2383 tests, 0 failures/errors, 1 explained optional skip |
| Changed executable Java lines, JaCoCo | 445 / 529 = 84.1% (aggregate changed-line metric, not every class) |
| External Chromium browser scenarios | 13 passed, plus process-restart recovery passed |
| Patch lifecycle | 4 passed, none skipped |
| Independent Node scripts | 5 passed |
| External TypeScript and Vite production build | Passed |
| Shell syntax and `git diff --check` | Passed |
| Linux release | `dist/jiuwenswarm-java-0.2.5-SNAPSHOT-linux-x86_64.tar.gz` generated |
| Packaged Server/Gateway/static UI startup | Passed on random loopback ports with session persistence |

The coverage figure comes from module JaCoCo XML and added/changed production
source lines; browser subprocess coverage is not added to that figure.

Tests use local fake model responses but the real production Core tool loop,
Gateway WebSocket routing and external Vite page. They do not infer success from
model prose.

The browser suite covers:

1. Importing two models on a fresh backend, switching the default and refreshing.
2. Actual file write/read, schema exposure, one execution per tool call, complete
   subsequent ToolMessages, ordered stream events, reasoning and history restore.
3. Truthful initialization APIs and rejection of unbound `/etc/passwd` access.
4. Creating/selecting a backend directory with spaces in its path.
5. Stopping a live stream before the fake model's final chunk.
6. Allowing and rejecting command approval, checked against disk and ToolMessages.
7. Search success, empty results, network error and rate limit through a local-only
   TLS proxy. No search traffic leaves that fixture.
8. Single-Agent Code changes, current/turn diff, refresh, undo and redo.
9. Code + Team member creation, task assignment, message-triggered execution,
   actual member file output, Leader reading that file, and sidebar restoration.
10. Process restart: saved model, team members/tasks and Code changes remain;
    the next actual model request contains restored tool-call history.

Java regressions additionally cover concurrent project tool isolation, runtime
replacement, slow-consumer cleanup, path/symlink rejection, HTTP redirects and
search classification. Patch tests cover wrong versions, repeated application,
modified targets, safe reversal, symlinks and paths containing spaces.

## Known boundaries

- Explicit online acceptance used the saved `deepseek-flash` model through the
  actual external WebUI. `write_file` and `read_file` succeeded; the temporary
  project's `online-proof.txt` contained `ONLINE_FILE_OK` on disk. Public search
  did **not** pass: DuckDuckGo's HTML endpoint returned an anti-bot challenge,
  correctly exposed as `success=false`, `SEARCH_BLOCKED`. No webpage-fetch result
  or model prose was counted as search success. See `online-final.json` and
  `online-final.png` in the evidence directory. Core's JavaScript landing-page
  default was corrected at the Swarm adapter boundary; no Core JAR change was made.

- The upstream frontend is pinned, not dependency-upgraded. Its installation
  reports 31 audit findings (4 low, 9 moderate, 18 high); the independent Node
  scripts project reports 4 (1 moderate, 3 high). These are not reported as resolved.
- Selected upstream contract groups `model-picker` and
  `input-area-permission-merge` also fail on the pristine pinned checkout.
  `model-reasoning` still has stale assertions; the pristine group additionally
  fails because Node tests lack `import.meta.env`. Baseline logs are retained.
  The adapted production TypeScript/Vite build and new browser acceptance are
  separate gates, not claims that every upstream test passes.
- Optional real model-plugin JAR discovery has an explained skip when that JAR
  is absent. Default local model execution uses the existing Java compatible client.
- ShellCheck is not installed; shell syntax checking runs. Linux packaging is
  tested; native Windows/macOS/Desktop GUI execution is not certified here.
- Independent per-member Git worktrees and every newer 0.2.7 page are not covered
  by this acceptance. Unsupported features remain hidden or explicitly unavailable.
- Gateway HTTP covers bound file browsing/read/preview/download and existing
  Markdown saves. It does not claim all upstream upload/rebuild/application-plugin
  endpoints. This is a loopback local-user service, not a public multi-tenant server.

## Local handoff

Final manual services are running on loopback: AgentServer **18093**, Gateway
**18999**, external Vite **5174**. Forward port 5174 through SSH/VS Code and open
`http://localhost:5174`. The original data directory and saved `deepseek-flash`
default were retained; the tests did not replace that default with fixture models.
Deterministic browser services use separate temporary data and have been stopped.

Evidence is retained under
`/home/jiayang/workspace/test-artifacts/external-webui-20261009/` in this environment.
The old bundled frontend was moved to the recoverable local backup
`/tmp/swarm-legacy-webui-backup-W7xyTr`; it is not included in the repository or
release. Temporary acceptance projects are retained for disk inspection.

## Subsequent search and delivery checks

The free-search fallback follow-up passed 2,398 Java tests (zero failures/errors,
one explained optional skip) and 15 browser scenarios plus process-restart
recovery with Core 0.1.16. A separate online Java search probe returned actual
results through Jina after direct DuckDuckGo failed; this is not a claim that the
earlier real-model browser search passed. See `free-search-fallback.md`.

Before delivery, `origin/develop` at `465f341` was integrated, retaining Core
0.1.17 and its KV-cache affinity support. The initial integrated Maven gate
could not resolve `com.openjiuwen:agent-core-java:0.1.17` from Maven Central.
The official Core `develop` source at
`64762258f1bccbdc2d3fcfc0f3206106949025f3` declares that version. Any local
source-build verification uses an isolated Maven repository and must not be
reported as verification of a published Central artifact.

The isolated source build succeeded with JDK 21 (Core release target 17; its
tests were not run). Swarm's integrated `clean verify -Pintegration` then failed
to compile `ConfigSpecs.java:389`: that Core commit's `DeepAgentSpec` does not
expose `setEnableKvCacheAffinity(boolean)`, required by the target branch.
The user explicitly authorized committing and submitting `dev-ljy -> develop`
for review before this dependency blocker is resolved. This is a blocked review
handoff, not a passing release gate or authorization to merge the PR. The
previously verified Core 0.1.16 manual services remain available. A matching
official Core artifact/source revision and a full integrated gate rerun are
required before claiming the upgrade passes or switching the manual services
to it. Do not remove the affinity functionality or overwrite an existing
dependency JAR merely to make the build pass.

## 2026-10-10 shared-branch acceptance

The WebUI adaptations now live directly in the local checkout of official
Swarm branch `jiuwenswarm-java`, based on
`483f2be45172712c6650000538bfc879dc5091c0`. Java source remains in the separate
Swarm Java repository. `prepare-webui.mjs` recognizes the integrated contract
without rewriting source; the exact-commit legacy patch remains supported.
These changes are local and have not been committed or pushed by this task.

Core was built from official `develop` commit
`09690c0037673fc79577965fdc02e1cbb82809f7` into a **new isolated** repository.
The source includes the missing KV-cache interfaces. Consumers now use the
`modelclients` package and `isEnableKvCacheAffinity` builder method. Core's own
tests were skipped during dependency packaging; this verifies Swarm against
that source build, not an independently published Maven Central release.

Measured results:

- Swarm `clean verify -Pintegration`: **2,446 tests, 0 failures, 0 errors,
  1 skip**. The skip is the optional plugin-loader test looking for a real
  plugin JAR in the shared `~/.m2` repository; isolated dependencies were not
  installed there to silence it. The OpenAI plugin example separately builds.
- Legacy patch plus integrated-source tooling: **9 tests passed**, including
  repeat operation, future commits/local edits, wrong contract, missing sources,
  symlinks and paths with spaces.
- Shared frontend `test:java-backend`: **3 tests passed**. Checks real Vite
  Java/Python configuration, preflight behavior and model import formats.
- Shared frontend Java-mode `npm run build`: passed; bundle-size warnings remain.
- Browser/Core-loop acceptance: **15 passed** against the integrated checkout,
  followed by a passing full-process restart/history recovery check. It covers
  import/default/persistence, reasoning/streaming, stop, approvals, project
  file tools, Agent/Team Code diffs, member execution and structured search states.
- Additional upstream suites: model selection **8/8**, team history **2/2**,
  member merge **2/2**, Code diff binding **13/13**, tool normalization **6/6**.
- Shell syntax and both repositories' `git diff --check`: passed.
  ShellCheck is not installed. Real model/search/Ascend tests were not run.

The entire upstream frontend test collection is **not green**:

- Settings suite: **60/63**. Three existing assertions disagree with upstream
  ASR fields, multimodal controls and retained browser locale keys. All three
  reproduce against unmodified upstream business sources.
- Model reasoning suite: **11/16**. Five DOM-control assertions fail. The
  unmodified baseline first fails its test setup because esbuild lacks a Vite
  environment; supplying only `import.meta.env = {}` in a temporary test
  harness reproduces the same five failures without altering business code.
- The new model-import action's layout assertion was updated and now passes.
  No upstream failing test was disabled or represented as passing. Broader
  Settings/reasoning test maintenance remains separate follow-up work.

Local evidence (temporary paths are not deployment configuration):

- Core cache/build logs: `/tmp/swarm-core-09690c-i2eM0v/`;
  `swarm-verify-final.log` is the passing full gate.
- Core JAR SHA-256:
  `acfc86650d1e7b691779139c1c4ad94ef674cc93979bab4f54e60a570c500cc8`.
- Browser run: `/tmp/swarm-integrated-browser.log`;
  disk assertions/restart screenshots: `/tmp/swarm-webui-acceptance-t9lkLw/`.
- Frontend build: `/tmp/swarm-native-webui-build.log`;
  extra suite results: `/tmp/swarm-shared-ui-regression-final.log`.
- Baseline comparisons: `/tmp/swarm-upstream-settings-baseline.log` and
  `/tmp/swarm-upstream-reasoning-env-baseline.log`.

Manual services now use the new Core build and integrated frontend checkout
`workspace/jiuwenswarm-webui`, on loopback ports **18093 / 18999 / 5174**.
Existing Java data and saved model selection are retained. Source checks do
not auto-fetch, commit, push or overwrite local frontend edits.
