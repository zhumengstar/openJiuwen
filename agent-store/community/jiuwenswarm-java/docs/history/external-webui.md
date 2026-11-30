# External Python WebUI with the Java backend

Historical record, superseded by the in-repository frontend migration.
Do not use the commands below for current startup; see
[`../webui-development.md`](../webui-development.md).

Java behavior remains based on Python **0.2.5**. Shared frontend source and
Java adaptations are maintained together on the official Swarm repository's
**jiuwenswarm-java** branch. The initial integrated source is based on
`483f2be45172712c6650000538bfc879dc5091c0`, whose frontend matches **v0.2.7**
commit `2aa7fea7e55fbe1edaae0d468ef666b088c76fa9`. This is not a full backend
migration to 0.2.7. The Java backend stays in this separate repository.
Current POM requirements are Core **0.1.17**, Runtime **0.1.3** and JDK **21**.
See [core-develop-compatibility.md](core-develop-compatibility.md) for the
verified Core source and isolated local build procedure.

## Start

```bash
git clone --branch jiuwenswarm-java --single-branch \
  https://gitcode.com/openJiuwen/jiuwenswarm.git /path/to/python-repo
node frontend/web/prepare-webui.mjs check --python-root /path/to/python-repo
npm ci --prefix /path/to/python-repo/jiuwenswarm/channels/web/frontend
mvn -B -pl jiuwenswarm-server -am package -DskipTests
bash scripts/run-webui-linux.sh --python-root /path/to/python-repo \
  --data-dir /path/to/java-data --server-port 18093 --gateway-port 18999 --frontend-port 5174
```

Server, Gateway and Vite start in order, with readiness checks. All listen on
loopback. Forward the Vite port with SSH/VS Code for remote browsers. Directory
selection means a directory on the backend host, not the browser computer.
The separate TUI/control listener uses an ephemeral port unless `GATEWAY_PORT`
is set; `--gateway-port` above controls the browser HTTP/WebSocket listener.

Models may be configured after startup in Settings → Models. Optional
`--api-config FILE` or `LLM_*` variables bootstrap both Java processes with a
shared data directory. Saved default selection is authoritative. API keys are
not Vite build variables and model-list responses contain masked secrets.

## Patch lifecycle

For the integrated branch, `prepare-webui.mjs` checks the versioned
`java-backend.json` contract and required adapter entry files. It does not
apply patches, create patch state, pin a moving branch HEAD, or overwrite local
edits. Source changes and their tests belong to the official Swarm branch.
The contract declares compatibility, not trust or test success; review sources
and run browser acceptance before consuming a new revision. Unknown contracts,
missing adapter files and symlinked source entries fail explicitly.

The following legacy workflow is only for an unintegrated v0.2.7 checkout:

`check/apply/status/revert --python-root PATH` verify the pinned Git commit and
SHA-256 of affected files. Repeated apply is harmless. Original files and
digests are recorded under the external checkout's Git directory. Revert
refuses later user edits; paths with symbolic links and other source revisions
are rejected. Supporting another version requires a new validated patch.

Set `JIUWENSWARM_BACKEND=java` when running or building the external Vite app.
Without the switch, upstream Python behavior remains unchanged. In Java mode
Vite's direct filesystem middleware and Python predev/prebuild generation are
disabled; `/ws`, `/ws/git`, `/api` and `/file-api` go to Java. No Python backend
is needed. Do not expose the local-user Gateway publicly as a multi-user server.

## Build and tests

Ordinary Java builds do not require an external Python checkout.
Use JDK 21 and Maven 3.9.16 (set `MAVEN_CMD` when it is not the default `mvn`).
`scripts/build-linux.sh --python-root PATH` builds and packages the patched
external dist. Desktop packaging takes `-Dswarm.web.dist=/path/to/external/dist`.

```bash
node --test frontend/web/compat-tests/patch-tool.test.mjs
node --test frontend/web/compat-tests/prepare-webui.test.mjs
npm run test:java-backend --prefix /path/to/python-repo/jiuwenswarm/channels/web/frontend
npm ci --prefix frontend/web/compat-tests
npx --prefix frontend/web/compat-tests playwright install chromium
mvn -B clean verify -Pintegration
bash frontend/web/compat-tests/run-browser-acceptance.sh --python-root /path/to/python-repo
```

The browser suite expects an isolated Server/Gateway/external Vite instance,
`WEBUI_TEST_URL` (default localhost:5274), and `WEBUI_TEST_ROOT` (temporary data
and projects). `compat-tests/fake-model.mjs` provides a local streaming model on
18394. Test credentials are fake. Real models/search need separate online
acceptance. Page rendering or model prose alone does not prove tool execution:
assert events, ToolMessages, persistent history, and actual files.

The acceptance runner owns only the processes it starts and retains its temporary
data for inspection. Ports 18394/18395/18193/19099/5274 must be free. Stop any older
acceptance instance explicitly first. Do not rebuild or reverse patches while
these processes are running. Restart Vite after patch application; a transient
configuration removal during revert/apply can invalidate its hot-reload cache.

The search fixture requires `openssl` and JDK `keytool`. It creates a temporary
TLS certificate, truststore and hosts file, used only by its Java child processes.
Its local proxy never opens an external connection. Success, no results, rate
limiting and network failure exercise the real search tool and Core loop rather
than replacing WebSocket events. After browser tests, the runner restarts Java
and Vite and checks saved model selection, team tasks/members, Code diffs and
the actual next model request's restored tool history.

Explicit online acceptance (uses the saved model, creates a temporary project
and a visible test session; may incur model charges):

```bash
RUN_ONLINE_ACCEPTANCE=1 WEBUI_TEST_URL=http://127.0.0.1:5174 \
  node frontend/web/compat-tests/online-smoke.mjs
```

The online report distinguishes disk-verified file execution from the actual
free-search tool status. A failed public search is not counted as a pass.

## Compatibility decisions

- Upstream 0.2.7 uses `models.replace_all`; retain it, add JSON import and a
  truthful Java vendor/reasoning catalog instead of restoring the legacy panel.
- `/api/capabilities` identifies Java-supported modes/features. Account login
  is disabled/logged-out; application plugins are empty, not Java host plugins.
- `team.snapshot` supplies all sidebar members. Persisted `members_source=db`
  is accepted with upstream's stale-response guard. `team.members.get` remains
  human-seat-only.
- Internal tool IDs are per runtime generation; public tool names/call IDs
  remain stable. Runtime cleanup only unregisters its own tools.
- Normalize/deduplicate Rail and Core tool events before display and history.
  Reasoning and context usage remain separate; unknown capacity is not invented.
- Restore persisted tool/user/assistant messages through Core's public context
  API only when that runtime conversation is empty. Keep the persisted prefix
  available on every ingress request so cache eviction and model/workspace
  changes cannot silently discard it; Core handles the current turn separately.
- Retain terminal team tasks and previous member snapshots across later turns.
  Only idle recovery resumes pending tasks; historical completed work is not rerun.
- Failed free search is a structured failure, not a successful text result.
  Webpage fetch success does not count as search success.
  DuckDuckGo uses the HTML endpoint (`FREE_SEARCH_DDG_URL` override), then
  `https://r.jina.ai/http://duckduckgo.com/html/` (Reader), then Bing only when
  `FREE_SEARCH_BING_ENABLED=true`. Each provider is attempted once; the first
  usable result stops fallback. Disabling `FREE_SEARCH_DDG_ENABLED` also disables
  its Jina fallback. Existing Java defaults remain DDG enabled and Bing disabled.
  The Reader fallback sends the search query to Jina as well as DuckDuckGo; it
  does not require `JINA_API_KEY` and is not the paid Jina DeepSearch API. Its
  upstream target is fixed, independent of the direct DDG endpoint override.
  Jina navigation/image links are filtered, DDG redirects decoded and result
  URLs deduplicated. All requests reuse Java's bounded, redirect-validated HTTP
  transport. `FREE_SEARCH_PROXY_URL` takes precedence over the
  HTTP(S) proxy environment for search, with `NO_PROXY` retained. Anti-bot pages
  produce `SEARCH_BLOCKED`. Unlike Python's insecure default, Java keeps TLS
  verification enabled; `FREE_SEARCH_SSL_VERIFY=false` does not disable it.
  Results retain `success/data/error` and additionally report `engine` on success
  and ordered `attempts` (`engine`, `status`, `http_status`; zero means no response).
  Aggregate failure prioritizes rate limit, challenge, network/config errors,
  unparseable pages, then confirmed no-results; inspect attempts for mixed failures.
  Diagnostics omit raw response bodies, query strings and exception messages.
  Deterministic coverage: `WebToolProviderTest` and `FreeSearchFallbackTest`.

The legacy frontend copy has been removed. This repository stores the contract
consumer, legacy patch package and cross-stack tests. The maintained UI
adaptations, application and built dist remain in the official branch checkout.

See [external-webui-acceptance.md](external-webui-acceptance.md) for measured
acceptance coverage, evidence locations and remaining boundaries.
