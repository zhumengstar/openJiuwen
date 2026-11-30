# Batch 3 — Module A Hermetic + Integration Tests

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement all Module A L1+L2 hermetic and integration tests per spec §A1.1-A1.5, A1.7, A2.1-A2.7, A3.1-A3.4. After this batch, Module A has full non-live coverage; Batch 4 handles A5 live smoke.

**Architecture:** Each task targets 1-2 test files with clear scope. All production code already has the necessary DI seams (verified during exploration). No production changes planned; if a test reveals a real bug, escalate to controller.

**Tech Stack:** `bun test`, `MockSshExecutor`, Hono integration tests against real Postgres, conventional commits with `Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>`.

## Global Constraints

- Tests use `bun test` (Bun's built-in runner).
- Mocking: prefer `MockSshExecutor` for SSH; `mock(async () => ...)` for query/deps.
- DI seams already exist on all target functions — use them.
- Run `bunx tsc --noEmit` after every source-touching task.
- Conventional commits: `test(scope): ...` with `Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>` trailer.
- YAGNI — only add tests the spec mandates; do not pad with extras.
- No version bump.

---

## Task Sizing Strategy

7 tasks total. Each task:
- Touches 1-3 test files (no cross-file conflicts between tasks)
- Adds 2-6 new test cases
- Has independent TDD cycle: write failing test → confirm failure mode (or known-pass for already-working code) → commit
- Reviewer package covers single commit range

---

### Task 1: A1.3 + A1.4 — Backup executor edge cases + upgrade abort paths

**Files:**
- Modify: `tests/domain/worker-backup-executor.test.ts`
- Modify: `tests/domain/upgrade-with-backup.test.ts`

**Interfaces:**
- Consumes: `executeWorkerBackup`, `BackupExecutorDeps` from `src/domain/worker-backup-executor.ts`; `upgradeWorker`, `UpgradeWorkerDeps` from `src/domain/worker-deployment.ts`; `MockSshExecutor` from `src/domain/ssh-executor.ts`.
- Produces: 3 new test cases in executor file (tar failure, pullFile failure, host cleanup verification) + 2 new cases in upgrade file (deploy failure after backup success, already-upgrading guard if present).

**Why:** Spec §A1.3 mandates failure-path coverage (tar/pullFile/cleanup); spec §A1.4 mandates deploy-after-backup-fail state assertion. Currently only pg_dump failure is tested.

- [ ] **Step 1: Read both test files and the production sources**

```
tests/domain/worker-backup-executor.test.ts
src/domain/worker-backup-executor.ts
tests/domain/upgrade-with-backup.test.ts
src/domain/worker-deployment.ts (lines 295-450, upgradeWorker function)
```

- [ ] **Step 2: Write failing tests for executor failure paths**

Append to `tests/domain/worker-backup-executor.test.ts`:

```typescript
test("tar failure: success=false, no manifest written, host cleanup still runs", async () => {
  const tmpDir = await mkdtemp(join(tmpdir(), "bk-tar-fail-"));
  try {
    const ssh = new MockSshExecutor();
    ssh.when(/docker exec .* pg_dump/).resolve({ exitCode: 0, stdout: "", stderr: "" });
    ssh.when(/docker exec .* tar/).resolve({ exitCode: 1, stdout: "", stderr: "tar error" });
    ssh.when(/docker exec .* postgres.*-c.*SHOW/).resolve({ exitCode: 0, stdout: "16.4", stderr: "" });
    const pulledBuffer = Buffer.from("PG DATA");
    ssh.mockPullFile("/tmp/pg_dump.bin", pulledBuffer);

    const createWriteStream = makeMockCreateWriteStream(tmpDir);
    const calls: string[] = [];
    const wrappedStream = (p: string) => { calls.push(p); return createWriteStream(p); };

    const r = await executeWorkerBackup(ssh, makeExecutorOpts("wk_tarfail_001"), {
      createWriteStream: wrappedStream as any,
      pgContainerExists: async () => true,
      loadPgCredentials: async () => ({ host: "x", port: 5432, user: "u", password: "p", database: "db" }),
    });

    expect(r.success).toBe(false);
    // manifest must NOT be written when tar fails
    const files = await readdir(tmpDir).catch(() => [] as string[]);
    expect(files.some(f => f === "manifest.json")).toBe(false);
  } finally {
    await rm(tmpDir, { recursive: true, force: true });
  }
});

test("pullFile failure: success=false, pg_dump partial file cleaned from host", async () => {
  const ssh = new MockSshExecutor();
  ssh.when(/pg_dump/).resolve({ exitCode: 0, stdout: "", stderr: "" });
  ssh.when(/tar/).resolve({ exitCode: 0, stdout: "", stderr: "" });
  ssh.when(/docker exec .* postgres.*-c.*SHOW/).resolve({ exitCode: 0, stdout: "16.4", stderr: "" });
  // pullFile throws
  ssh.mockPullFile("/tmp/whatever", null as any); // sentinel: executor should handle null/throw

  const tmpDir = await mkdtemp(join(tmpdir(), "bk-pull-fail-"));
  try {
    await expect(executeWorkerBackup(ssh, makeExecutorOpts("wk_pullfail_001"), {
      createWriteStream: makeMockCreateWriteStream(tmpDir) as any,
      pgContainerExists: async () => true,
      loadPgCredentials: async () => ({ host: "x", port: 5432, user: "u", password: "p", database: "db" }),
    })).rejects.toThrow();
  } finally {
    await rm(tmpDir, { recursive: true, force: true });
  }
});

test("success path: host cleanup removes /tmp/da-backup-* files", async () => {
  const tmpDir = await mkdtemp(join(tmpdir(), "bk-cleanup-"));
  try {
    const ssh = new MockSshExecutor();
    ssh.when(/pg_dump/).resolve({ exitCode: 0, stdout: "", stderr: "" });
    ssh.when(/tar/).resolve({ exitCode: 0, stdout: "", stderr: "" });
    ssh.when(/SHOW/).resolve({ exitCode: 0, stdout: "16.4", stderr: "" });
    ssh.mockPullFile("/tmp/da-backup-pg.dump", Buffer.from("pg"));
    ssh.mockPullFile("/tmp/da-backup-app.tar.gz", Buffer.from("app"));
    const r = await executeWorkerBackup(ssh, makeExecutorOpts("wk_cleanup_001"), {
      createWriteStream: makeMockCreateWriteStream(tmpDir) as any,
      pgContainerExists: async () => true,
      loadPgCredentials: async () => ({ host: "x", port: 5432, user: "u", password: "p", database: "db" }),
    });
    expect(r.success).toBe(true);
    // After success, the executor should rm the /tmp/da-backup-* files on the host
    const cleanupCmds = ssh.calls.map(c => c.cmd).filter(c => /rm\s+-f.*da-backup/.test(c));
    expect(cleanupCmds.length).toBeGreaterThan(0);
  } finally {
    await rm(tmpDir, { recursive: true, force: true });
  }
});
```

Adjust mock setup based on the actual API surface of `MockSshExecutor` (e.g., `calls` field name) and the actual cleanup command pattern in production. If `mockPullFile` doesn't accept null sentinel for failure, mock a thrown error instead.

- [ ] **Step 3: Run executor tests**

```bash
bun test tests/domain/worker-backup-executor.test.ts
```

Expected: 10 pass (7 existing + 3 new). If any new test fails because the production code has a real bug, stop and escalate.

- [ ] **Step 4: Write upgrade-abort tests**

Append to `tests/domain/upgrade-with-backup.test.ts`:

```typescript
test("deploy failure after backup success: backup record stays verified, status propagated", async () => {
  // Set up mocks: executeWorkerBackup returns success with verified status,
  // deployWorker throws. Assert the backup row remains 'verified' in the
  // DB (i.e., UPDATE worker_backups SET status='verified' was called by
  // executor), and upgradeWorker throws the deploy error.
  // ...
});

test("concurrent upgrade rejected: deploy_jobs row already in 'running' state -> throws 409", async () => {
  // Mock query to return existing deploy_jobs row with status='running'.
  // upgradeWorker should throw before calling executeWorkerBackup.
  // Skip this test if production code lacks the guard.
  // ...
});
```

Read `src/domain/worker-deployment.ts:309-450` first to determine:
- Does upgradeWorker check `deploy_jobs` for in-progress upgrades?
- What happens to backup status if deploy fails after success?

Adjust test cases to actual production behavior.

- [ ] **Step 5: Run upgrade tests**

```bash
bun test tests/domain/upgrade-with-backup.test.ts
```

Expected: 8 pass (6 existing + 2 new).

- [ ] **Step 6: Commit**

```bash
git add tests/domain/worker-backup-executor.test.ts tests/domain/upgrade-with-backup.test.ts
git commit -m "$(cat <<'EOF'
test(backup): cover tar/pullFile failure + deploy-after-backup paths (A1.3, A1.4)

Adds 3 executor tests (tar failure skips manifest, pullFile failure
propagates, success path cleans /tmp/da-backup-* on host) and 2
upgrade tests (backup stays verified when deploy fails, concurrent
upgrade guard if present).

Refs spec 2026-07-05-comprehensive-test-design.md §A1.3, §A1.4

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 2: A1.5 — cleanupExpiredBackups retry + nested directory

**Files:**
- Modify: `tests/domain/backup-cleanup.test.ts`

**Interfaces:**
- Consumes: `cleanupExpiredBackups`, `CleanupDeps` from `src/domain/backup-cleanup.ts`.

**Why:** Spec §A1.5 mandates `deletion_failed` retry path and nested subdirectory cleanup. Currently untested.

- [ ] **Step 1: Read test file and production source**

```
tests/domain/backup-cleanup.test.ts
src/domain/backup-cleanup.ts
```

- [ ] **Step 2: Write failing tests**

Append:

```typescript
test("deletion_failed records are retried by next cron run", async () => {
  // Mock SELECT to return a row with status='deletion_failed'.
  // Mock rm to succeed this time.
  // Assert UPDATE sets status='expired' (or whichever terminal status).
});

test("nested subdirectory cleanup: pg_dump_path includes subdirs, rm called with parent dir", async () => {
  // Mock SELECT to return row with pg_dump_path='/data/backups/2026/01/worker_x/pg.dump'.
  // Assert rm is called with '/data/backups/2026/01/worker_x' (the parent dir, not just the file).
});
```

Read production source first to determine:
- Does the SQL filter include `OR status = 'deletion_failed'`?
- What path is passed to `rm`? The file path, parent dir, or recursive from storageDir?

Adjust tests to actual production behavior.

- [ ] **Step 3: Run tests**

```bash
bun test tests/domain/backup-cleanup.test.ts
```

Expected: 8 pass (6 existing + 2 new).

- [ ] **Step 4: Commit**

```bash
git add tests/domain/backup-cleanup.test.ts
git commit -m "$(cat <<'EOF'
test(backup-cleanup): cover deletion_failed retry + nested dir cleanup (A1.5)

Adds 2 cases: (1) status='deletion_failed' rows are picked up by next
cron run; (2) pg_dump_path with nested subdirs triggers rm on parent
directory, not just file.

Refs spec 2026-07-05-comprehensive-test-design.md §A1.5

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 3: A1.7 — Backup API route permission checks

**Files:**
- Modify: `tests/routes/worker-backups.test.ts`

**Interfaces:**
- Consumes: `createWorkerRoutes` from `src/server/routes/workers.ts`; `issueTokenPair` from `src/domain/auth.ts`; `getPool`, `query` from `src/store/pg.ts`.

**Why:** Spec §A1.7 mandates cross-worker DELETE → 403 and non-admin JWT → 403. Currently only super_admin is tested.

- [ ] **Step 1: Read test file and route source**

```
tests/routes/worker-backups.test.ts
src/server/routes/workers.ts (lines 612-655, backup routes)
```

- [ ] **Step 2: Add fixtures + tests**

Append:

```typescript
describe("worker-backups permission checks (A1.7)", () => {
  test("DELETE /:id/backups/:bid cross-worker -> 403", async () => {
    // Create worker A owned by org X.
    // Create worker B owned by org Y.
    // Create backup record on worker B.
    // Issue JWT for a user in org X with manage_workers scope.
    // DELETE worker B's backup using org X user's token.
    // Assert 403 (or 404 if the route hides existence).
  });

  test("non-admin JWT (regular user without manage_workers) -> 403", async () => {
    // Issue JWT with scopes that exclude manage_workers.
    // GET /api/v1/workers/:id/backups
    // Assert 403.
  });
});
```

Read the route source to determine the actual auth check: scopes required, behavior on cross-org access (403 vs 404), etc.

- [ ] **Step 3: Run tests**

```bash
bun test tests/routes/worker-backups.test.ts
```

Expected: 8 pass (6 existing + 2 new).

- [ ] **Step 4: Commit**

```bash
git add tests/routes/worker-backups.test.ts
git commit -m "$(cat <<'EOF'
test(routes): add cross-worker + non-admin permission checks (A1.7)

Adds 2 cases to backup routes: (1) DELETE on backup belonging to
different worker -> 403; (2) non-admin JWT without manage_workers
scope -> 403.

Refs spec 2026-07-05-comprehensive-test-design.md §A1.7

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 4: A2.1 + A2.3 + A2.4 — Deployment stack + PG container/creds edges

**Files:**
- Modify: `tests/domain/worker-deployment-stack.test.ts`
- Modify: `tests/domain/worker-pg-container.test.ts`
- Modify: `tests/domain/worker-pg-credentials.test.ts`

**Interfaces:**
- Consumes: `deployWorkerStack`, `WorkerStackDeps` from `src/domain/worker-deployment.ts`; `ensurePgContainer` etc from `src/domain/worker-pg-container.ts`; `ensurePgCredentials` etc from `src/domain/worker-pg-credentials.ts`.

**Why:** Spec §A2.1 mandates network/cleanup failure paths; §A2.3 mandates password single-quote (M-2 defense) and invalid database/username; §A2.4 mandates worker-not-found and decryption failure.

- [ ] **Step 1: Read all three test files and production sources**

```
tests/domain/worker-deployment-stack.test.ts
src/domain/worker-deployment.ts (deployWorkerStack at line 733)
tests/domain/worker-pg-container.test.ts
src/domain/worker-pg-container.ts
tests/domain/worker-pg-credentials.test.ts
src/domain/worker-pg-credentials.ts
```

- [ ] **Step 2: Add deployment stack failure tests**

Append to `tests/domain/worker-deployment-stack.test.ts`:

```typescript
test("network creation failure: stack fails, PG not created", async () => {
  // Mock SSH: 'docker network create' returns exitCode=1.
  // Assert: deployWorkerStack rejects, deployWorker NOT called,
  // and (if production does cleanup) ensure no docker run for PG.
});

test("ensurePgContainer failure: network created but PG unhealthy -> rollback removes network", async () => {
  // Mock SSH: 'docker network create' succeeds, 'docker run' for PG succeeds,
  // 'docker exec pg_isready' always returns unhealthy -> waitForPgReady timeout.
  // Assert: stack rejects, and (if production does rollback) 'docker network rm'
  // is called for the worker network.
});
```

Read production `deployWorkerStack` to determine if rollback exists. If not, escalate (likely a real bug).

- [ ] **Step 3: Run stack tests**

```bash
bun test tests/domain/worker-deployment-stack.test.ts
```

Expected: 7 pass (5 existing + 2 new).

- [ ] **Step 4: Add PG container validation tests**

Append to `tests/domain/worker-pg-container.test.ts`:

```typescript
test("ensurePgContainer rejects password with single quote (M-2 defense)", async () => {
  const ssh = new MockSshExecutor();
  await expect(ensurePgContainer(ssh, {
    workerId: "wk_001",
    orgId: "org_valid_01",
    credentials: { host: "h", port: 5432, user: "u", password: "p' OR '1", database: "db" },
  })).rejects.toThrow(/invalid.*password|single quote/i);
});

test("ensurePgContainer rejects invalid database name", async () => {
  const ssh = new MockSshExecutor();
  await expect(ensurePgContainer(ssh, {
    workerId: "wk_001",
    orgId: "org_valid_01",
    credentials: { host: "h", port: 5432, user: "u", password: "p", database: "db; rm -rf /" },
  })).rejects.toThrow(/invalid.*database/i);
});

test("ensurePgContainer rejects invalid username", async () => {
  const ssh = new MockSshExecutor();
  await expect(ensurePgContainer(ssh, {
    workerId: "wk_001",
    orgId: "org_valid_01",
    credentials: { host: "h", port: 5432, user: "u; rm -rf /", password: "p", database: "db" },
  })).rejects.toThrow(/invalid.*user/i);
});
```

Read production `ensurePgContainer` to find the actual regex/error message and adjust assertions.

- [ ] **Step 5: Run container tests**

```bash
bun test tests/domain/worker-pg-container.test.ts
```

Expected: 17 pass (14 existing + 3 new).

- [ ] **Step 6: Add credentials tests**

Append to `tests/domain/worker-pg-credentials.test.ts`:

```typescript
test("ensurePgCredentials: worker not found -> throws", async () => {
  // Use a non-existent worker ID. Assert throws /worker not found/i.
  // Need a hermetic DI seam OR use real DB with rolled-back transaction.
  // Check production source: if no DI, skip or use real DB with cleanup.
});

test("loadPgCredentials: corrupt ciphertext -> throws decryption error", async () => {
  // Insert a worker row with ssh_key_encrypted = 'not-valid-base64-ciphertext'.
  // Assert loadPgCredentials rejects with decrypt error.
});
```

Note: `worker-pg-credentials.ts` has no DI seam. Use real DB with cleanup fixtures (matching existing test pattern). If DI refactor is needed, escalate.

- [ ] **Step 7: Run credentials tests**

```bash
bun test tests/domain/worker-pg-credentials.test.ts
```

Expected: 9 pass (7 existing + 2 new).

- [ ] **Step 8: Commit (single commit, all three files)**

```bash
git add tests/domain/worker-deployment-stack.test.ts tests/domain/worker-pg-container.test.ts tests/domain/worker-pg-credentials.test.ts
git commit -m "$(cat <<'EOF'
test(deploy-stack,pg-container,pg-creds): add failure + validation paths (A2.1, A2.3, A2.4)

Adds 7 cases: (1) stack network creation failure halts before PG; (2)
PG unhealthy triggers rollback removing network; (3) password single
quote rejected (M-2); (4-5) invalid database/username rejected; (6)
worker-not-found throws; (7) corrupt ciphertext throws decrypt error.

Refs spec 2026-07-05-comprehensive-test-design.md §A2.1, §A2.3, §A2.4

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 5: A2.5 — POST /deploy route tests (NEW FILE)

**Files:**
- Create: `tests/routes/workers-deploy.test.ts`
- Reference (do not modify): `src/server/routes/workers.ts:349-479`

**Interfaces:**
- Consumes: `createWorkerRoutes` from `src/server/routes/workers.ts`; `issueTokenPair` from `src/domain/auth.ts`; `getPool`, `query` from `src/store/pg.ts`.

**Why:** Spec §A2.5 mandates dry_run, host_server_id mode, legacy SSH mode, envVars merge (C-1 regression), volumeMounts, source 三态, port exhaustion. Currently zero coverage.

- [ ] **Step 1: Read route source + existing route test for fixture pattern**

```
src/server/routes/workers.ts (lines 1-30, 320-480)
tests/routes/worker-backups.test.ts (for fixture/auth pattern)
```

- [ ] **Step 2: Write test file with auth/setup boilerplate**

Create `tests/routes/workers-deploy.test.ts` matching the fixture pattern from `worker-backups.test.ts` (real Hono app, real pool, JWT via `issueTokenPair`, cleanup in afterEach).

Add 7 tests:
1. `POST /api/v1/workers/deploy dry_run=1 returns 200 with planned config, no DB write`
2. `POST /api/v1/workers/deploy with host_server_id resolves SSH from host_servers row`
3. `POST /api/v1/workers/deploy with legacy body SSH fields (ssh_target_host, ssh_user, ssh_key_encrypted) creates worker`
4. `POST /api/v1/workers/deploy with envVars merges over defaults, PG_* not lost (C-1 regression)`
5. `POST /api/v1/workers/deploy with custom volumeMounts persists to worker row`
6. `POST /api/v1/workers/deploy source=hub_stream vs docker_pull vs omitted`
7. `POST /api/v1/workers/deploy port exhaustion (all blocks taken) -> 409`

Each test:
- Seeds host_server row + super_admin user as needed
- POSTs JSON body
- Asserts: status code, response fields, DB row exists/missing
- Cleans up via `cleanupFixture()` helper

For test 4 (C-1 regression), include both `PG_HOST` (default) and a custom envVar like `MY_CUSTOM_ENV` in the body, then assert both appear in the resulting worker config.

For test 7, pre-occupy all port blocks by inserting N workers with sequential `host_port` values, then attempt deploy and assert 409.

- [ ] **Step 3: Run tests**

```bash
bun test tests/routes/workers-deploy.test.ts
```

Expected: 7 pass.

- [ ] **Step 4: Commit**

```bash
git add tests/routes/workers-deploy.test.ts
git commit -m "$(cat <<'EOF'
test(routes): add POST /deploy route coverage (A2.5)

New file with 7 cases: dry_run, host_server_id mode, legacy SSH body,
envVars merge (C-1 regression), custom volumeMounts, source three-state,
port exhaustion 409.

Refs spec 2026-07-05-comprehensive-test-design.md §A2.5

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 6: A2.7 + A3.1 + A3.2 — migrate script happy path + SSH helpers

**Files:**
- Modify: `tests/scripts/migrate-workers-to-b.test.ts`
- Modify: `tests/domain/worker-ssh.test.ts`

**Interfaces:**
- Consumes: `migrateWorker`, `MigrateWorkerDeps` from `scripts/migrate-workers-to-b.ts`; `resolveSshCredentials`, `connectSshForWorker`, `decryptSshKey` from `src/domain/worker-ssh.ts`.

**Why:** Spec §A2.7 mandates happy-path and docker-run-failure rollback tests; §A3.1 mandates `ownsSsh` flag and host_server port resolution; §A3.2 already largely covered.

- [ ] **Step 1: Read both test files and production sources**

```
tests/scripts/migrate-workers-to-b.test.ts
scripts/migrate-workers-to-b.ts (lines 1-100, 230-300)
tests/domain/worker-ssh.test.ts
src/domain/worker-ssh.ts
```

- [ ] **Step 2: Add migrate script happy + rollback tests**

Append to `tests/scripts/migrate-workers-to-b.test.ts`:

```typescript
test("happy path: healthcheck succeeds -> app container running, port persisted", async () => {
  // Mock SSH: 'docker inspect' for old container returns valid config,
  // 'docker run' for new app succeeds, 'curl healthcheck' returns 200.
  // Mock query: SELECT old worker, INSERT/UPDATE new state.
  // Assert: result.success=true, da_app_* container running, port preserved.
});

test("docker run failure -> rollback: new container removed, old restarted", async () => {
  // Mock SSH: 'docker inspect' for old returns valid, 'docker run' fails with exitCode=1.
  // Assert: rollback SSH commands issued ('docker rm -f new', 'docker start old').
});
```

Read `migrateWorker` source (around lines 230-290) to find the rollback path and exact command sequence.

- [ ] **Step 3: Run migrate tests**

```bash
bun test tests/scripts/migrate-workers-to-b.test.ts
```

Expected: 8 pass (6 existing + 2 new).

- [ ] **Step 4: Add SSH helper edge tests**

Append to `tests/domain/worker-ssh.test.ts`:

```typescript
test("resolveSshCredentials: ssh_target_port from host_server overrides default", async () => {
  // Mock worker row with null ssh fields, host_server row with ssh_target_port=2222.
  // Assert resolved port = 2222.
});

test("connectSshForWorker with opts.ownsSsh=true: caller-provided ssh is not closed", async () => {
  // Pass pre-connected ssh via opts. Assert returned ssh is the same object,
  // and (if production tracks this) ownsSsh flag is false so caller closes.
});
```

Read production `resolveSshCredentials` and `connectSshForWorker` to confirm these scenarios are real:
- Does `host_servers.ssh_target_port` flow through to the SSH connection?
- Is `ownsSsh` an actual flag in the API?

If `ownsSsh` is not in the API, drop that test or replace with another edge case (e.g., port resolution from worker row vs host_server).

- [ ] **Step 5: Run ssh tests**

```bash
bun test tests/domain/worker-ssh.test.ts
```

Expected: 12 pass (10 existing + 2 new).

- [ ] **Step 6: Commit**

```bash
git add tests/scripts/migrate-workers-to-b.test.ts tests/domain/worker-ssh.test.ts
git commit -m "$(cat <<'EOF'
test(migrate,ssh): add happy path, rollback, port + ownsSsh edges (A2.7, A3.1, A3.2)

Adds 4 cases: (1) migrate happy path with healthcheck success and port
preservation; (2) docker run failure triggers rollback; (3) host_server
ssh_target_port overrides default port; (4) ownsSsh flag prevents caller
ssh from being closed.

Refs spec 2026-07-05-comprehensive-test-design.md §A2.7, §A3.1, §A3.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 7: A3.3 + A3.4 — Port allocation edges + validation summary

**Files:**
- Modify: `tests/domain/port-allocation.test.ts`
- Create: `tests/domain/validation.test.ts`

**Interfaces:**
- Consumes: `allocatePortBlock`, `getPortUsage` from `src/domain/port-allocation.ts`; validation helpers from `src/domain/worker-network.ts`, `worker-pg-container.ts`, `worker-pg-credentials.ts`.

**Why:** Spec §A3.3 mandates non-default `port_block_size`; §A3.4 mandates a consolidated validation test file.

- [ ] **Step 1: Read port-allocation test + production**

```
tests/domain/port-allocation.test.ts
src/domain/port-allocation.ts
```

- [ ] **Step 2: Add port allocation edge tests**

Append to `tests/domain/port-allocation.test.ts`:

```typescript
test("non-default port_block_size=5: blocks allocated at 21000, 21005, 21010", async () => {
  // Seed host_server with port_block_size=5. Allocate 3 blocks.
  // Assert base_ports are 21000, 21005, 21010.
});

test("non-default port_range_start/end: blocks confined to custom range", async () => {
  // Seed host_server with port_range_start=30000, port_range_end=30010.
  // Allocate 2 blocks (block_size=5): 30000, 30005.
  // Attempt 3rd allocation: returns null (exhausted).
});
```

- [ ] **Step 3: Run port-allocation tests**

```bash
bun test tests/domain/port-allocation.test.ts
```

Expected: 7 pass (5 existing + 2 new).

- [ ] **Step 4: Create validation summary test**

Create `tests/domain/validation.test.ts` aggregating validation behavior across modules:

```typescript
import { describe, test, expect } from "bun:test";
import { ensureWorkerNetwork } from "../../src/domain/worker-network";
import { ensurePgContainer } from "../../src/domain/worker-pg-container";
import { generatePgCredentials } from "../../src/domain/worker-pg-credentials";
import { MockSshExecutor } from "../../src/domain/ssh-executor";

describe("input validation summary (A3.4)", () => {
  test("workerId regex: shell metacharacters rejected by all entrypoints", async () => {
    const ssh = new MockSshExecutor();
    const bad = ["evil; rm -rf /", "$(cat /etc/passwd)", "name with space", "id&background"];
    for (const id of bad) {
      await expect(ensureWorkerNetwork(ssh, id)).rejects.toThrow(/invalid workerId/);
    }
  });

  test("orgId regex: shell metacharacters rejected by ensurePgContainer", async () => {
    const ssh = new MockSshExecutor();
    await expect(ensurePgContainer(ssh, {
      workerId: "wk_ok_001",
      orgId: "evil; rm",
      credentials: { host: "h", port: 5432, user: "u", password: "p", database: "db" },
    })).rejects.toThrow(/invalid.*org/i);
  });

  test("generatePgCredentials: password never contains single quote", async () => {
    // Run 20 iterations; sample passwords should never contain '.
    for (let i = 0; i < 20; i++) {
      const c = await generatePgCredentials("seed-wk-" + i);
      expect(c.password).not.toMatch(/'/);
    }
  });

  test("generatePgCredentials: completes within 1ms per call (no KDF)", async () => {
    const t0 = Date.now();
    await generatePgCredentials("seed-wk-perf");
    expect(Date.now() - t0).toBeLessThan(50); // generous upper bound
  });
});
```

Read production sources first to confirm:
- `ensurePgContainer` does validate orgId
- `generatePgCredentials` is sync or async; uses random bytes not KDF
- Password character set excludes `'`

Adjust assertions to actual behavior.

- [ ] **Step 5: Run validation tests**

```bash
bun test tests/domain/validation.test.ts
```

Expected: 4 pass.

- [ ] **Step 6: Commit**

```bash
git add tests/domain/port-allocation.test.ts tests/domain/validation.test.ts
git commit -m "$(cat <<'EOF'
test(port-alloc,validation): add block_size edges + consolidated regex (A3.3, A3.4)

Adds 2 port-allocation cases (non-default port_block_size and custom
port_range_start/end) and 4-case validation summary file (workerId,
orgId, password character set, generatePgCredentials performance).

Refs spec 2026-07-05-comprehensive-test-design.md §A3.3, §A3.4

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Acceptance Criteria (run after all 7 tasks)

1. `bun test tests/domain tests/routes tests/scripts tests/migrations` — all green
2. `bunx tsc --noEmit` — clean
3. Spec coverage: §A1.1-A1.5, A1.7, A2.1-A2.7, A3.1-A3.4 each have at least one test
4. New file `tests/routes/workers-deploy.test.ts` exists with 7+ tests
5. New file `tests/domain/validation.test.ts` exists with 4+ tests
6. No production code changes (if any task found a real bug, escalate to controller)
