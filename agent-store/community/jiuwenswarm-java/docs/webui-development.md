# In-repository WebUI development

The frontend now lives at `jiuwenswarm-channel/web/frontend`, following
`develop`. Desktop lives at `jiuwenswarm-channel/desktop`; the Node bridge
project lives in `scripts`. No external Python checkout, source patching,
`--python-root` argument or `JIUWENSWARM_BACKEND` switch is needed.

Java behavior still targets Python 0.2.5. Frontend compatibility targets the
v0.2.7 UI, not a complete 0.2.7 backend migration. Requirements are JDK 21,
Node 20+, Core 0.1.17 and Runtime 0.1.4 as declared by the root POM.

## Start and build

From the repository root:

```bash
npm ci --prefix jiuwenswarm-channel/web/frontend
mvn -B -pl jiuwenswarm-server -am package -DskipTests
bash scripts/run-webui-linux.sh --data-dir /path/to/java-data
# Optional backend bootstrap only: --api-config /path/to/apiconfig.json
```

Defaults are Server 18093, Gateway 18999 and Vite 5174, all on loopback.
Override with `--server-port`, `--gateway-port` and `--frontend-port`.
Forward 5174 over SSH/VS Code when using a remote host. Directory selection
refers to that backend host, not the browser computer.

Both Java services share the data directory and saved model configuration.
Environment/API-file settings are fallbacks, never replacements for saved
default selection. Vite does not receive model keys. An unconfigured backend
can start; use Settings to import, save and select a model afterwards.
Do not expose this local-user service as a public multi-tenant deployment.

`bash scripts/build-linux.sh` builds the in-repository frontend, runs Java
integration verification and packages the Linux distribution. Desktop defaults
to `../web/frontend/dist` relative to its module; ordinary Maven builds do not
invoke npm. Build the frontend first for a Desktop release. Native GUI execution
is a separate platform acceptance gate.

## Regression gates

```bash
mvn -B clean verify -Pintegration
npm ci --prefix scripts
npm test --prefix scripts
npm run test:java-backend --prefix jiuwenswarm-channel/web/frontend
npm run build --prefix jiuwenswarm-channel/web/frontend
npm ci --prefix tests/webui
(cd tests/webui && npx playwright install chromium)
bash tests/webui/run-browser-acceptance.sh
```

The browser runner uses isolated temporary data, a local fake model and a local
search proxy. It exercises real Core tool loops, approval, Agent/Team Code,
history and restart recovery. It retains evidence and stops only its own
processes. Ports 18394/18395/18193/19099/5274 must be free. It does not certify
real cloud/search availability. Do not replace disk/protocol assertions with
model prose. Historical external-UI evidence is retained under `docs/history`;
those old results do not certify the newly merged tree.

Known upstream Settings/reasoning test failures remain separate from these
gates; do not claim the entire upstream suite is green. No tests are disabled
to perform this layout migration.

## Dependency provenance for the 2026-10-12 merge

The integration retains `develop` at `a8a8e1a9db8730d7677dc4246bf6a64f48891f69`.
Core 0.1.17 was built from
`09690c0037673fc79577965fdc02e1cbb82809f7`; Runtime 0.1.4 was built from
`dd7dfebf40395edfb5b66cecc9fb388e884aa3c1`. Runtime's Central POM returned
404 during verification. These are pinned source builds in an isolated Maven
repository, not a claim that those artifacts are published on Central. Existing
release JARs and the sibling Runtime working branch were not overwritten.

To reproduce the Runtime dependency build in an isolated checkout at that SHA:

```bash
mvn -B -Dmaven.repo.local=/path/to/isolated-repository -DskipTests \
  -pl :agent-service-app,:agent-service-adapters-agentcore -am install
```

Dependency packaging skips Runtime's own tests. Swarm verification uses that
same isolated repository and its unchanged POM version, JDK 21 and
`mvn -B clean verify -Pintegration`. See `core-develop-compatibility.md` for
Core provenance; do not overwrite another environment's same-version cache.

## Merge verification (2026-10-12)

- Swarm `clean verify -Pintegration`: 2,481 tests, zero failures/errors,
  one existing optional plugin-fixture skip, using the pinned dependencies above.
- In-repository frontend production build and Java backend contract: passed.
- Browser suite: 16 scenarios passed, followed by process-restart recovery.
  Includes model import/default/persistence, real Core tool loop, Agent/Team
  Code edits/diffs, approval resume, persisted members/tasks and search states.
- Packaged Server/Gateway plus this frontend's `dist`: startup, static page,
  session creation and disk persistence passed on independent loopback ports.
- Node bridge: 5 passed. Team history/member merge: 2 + 2 passed; Code diff:
  13 passed; tool event normalization: 6 passed.
- Resource index (270 entries), shell syntax, and diff checks against
  `origin/develop`: passed. ShellCheck is not installed.

The additional `test:model-picker` group is **10/13**, not green: one assertion
still expects the removed limited-time free-model entry, and two DOM cases
lack `MutationObserver`. Frontend business sources, tests and package manifest
are byte-identical to `origin/develop` for that run. These inherited failures
were not disabled or concealed. Inherited whitespace warnings relative to the
old `dev-ljy` parent are unchanged; the PR diff against `develop` is clean.

Local evidence: `/tmp/swarm-merge-develop-verify-final.log`,
`/tmp/swarm-merge-browser.log`, `/tmp/swarm-webui-acceptance-LDDta3`, and
`/tmp/swarm-packaged-smoke-O2d0Hj`. Fixtures used no real model credentials or
external search. The existing user-facing 5174 stack was not restarted by this
merge; this acceptance used temporary data and separate ports.
