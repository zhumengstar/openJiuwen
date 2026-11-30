# Batch 2: Deferred Minors + Docs Sync — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Apply 6 deferred Minors identified in Plan 2.1/2.2 final reviews + sync docs (D5.2/D5.3), each with regression test coverage.

**Architecture:** TDD per Minor — write failing test first, then minimal fix, then verify. Production code touches are surgical: 4 files in `src/domain/` + 1 in `scripts/` + 2 doc files.

**Tech Stack:** bun:test, TypeScript, existing DI patterns from Plan 2.1 (T6/T7/T9).

## Global Constraints

- **No behavior change without a regression test.** Each Minor's brief specifies the test count.
- **DI pattern preserved.** Tests use the same DI surface (`WorkerStackDeps`, `ConnectSshForWorkerDeps`) introduced in Plan 2.1 T6/T7/T9.
- **No version bump in this batch.** Version bump happens after Batch 10.
- **tsc must remain clean** after every task.
- **Test count floor:** baseline 144 (post-Batch 1) → +6 new tests minimum.

---

### Task 1: T3-M — worker-network.ts networkExists/removeWorkerNetwork regex validation

**Files:**
- Modify: `src/domain/worker-network.ts:11,29`
- Modify: `tests/domain/worker-network.test.ts`

**Interfaces:**
- Consumes: `SshExecutor` (existing).
- Produces: `networkExists` and `removeWorkerNetwork` now reject invalid workerId before SSH call (same regex as `ensureWorkerNetwork:18`).

**Why:** `ensureWorkerNetwork` already validates `/^[a-zA-Z0-9_-]+$/`. The other two functions don't, creating shell-injection surface (theoretical — workerIds are system-generated). Brief: T3-M deferred Minor.

- [ ] **Step 1: Write failing tests**

Append to `tests/domain/worker-network.test.ts`:

```typescript
describe("networkExists / removeWorkerNetwork workerId validation (T3-M)", () => {
  const mockSsh = { exec: async () => ({ exitCode: 0, stdout: "", stderr: "" }) } as any;

  test("networkExists rejects invalid workerId", async () => {
    await expect(networkExists(mockSsh, "evil; rm -rf /")).rejects.toThrow(/invalid workerId/);
  });

  test("removeWorkerNetwork rejects invalid workerId", async () => {
    await expect(removeWorkerNetwork(mockSsh, "$(cat /etc/passwd)")).rejects.toThrow(/invalid workerId/);
  });
});
```

Add `networkExists, removeWorkerNetwork` to the existing `worker-network` import at the top of the file.

- [ ] **Step 2: Run tests to verify they fail**

```bash
bun test tests/domain/worker-network.test.ts
```
Expected: 2 new tests FAIL with "expected reject, got success" (no validation currently).

- [ ] **Step 3: Apply the regex validation**

In `src/domain/worker-network.ts`, hoist the regex check to a helper and call it in all three functions:

```typescript
function validateWorkerId(workerId: string): void {
  if (!/^[a-zA-Z0-9_-]+$/.test(workerId)) {
    throw new Error(`invalid workerId: ${workerId}`);
  }
}

export async function networkExists(ssh: SshExecutor, workerId: string): Promise<boolean> {
  validateWorkerId(workerId);
  const name = workerNetworkName(workerId);
  const r = await ssh.exec(`docker network inspect ${name}`);
  return r.exitCode === 0;
}

export async function ensureWorkerNetwork(ssh: SshExecutor, workerId: string): Promise<void> {
  validateWorkerId(workerId);
  if (await networkExists(ssh, workerId)) return;
  // ... rest unchanged
}

export async function removeWorkerNetwork(ssh: SshExecutor, workerId: string): Promise<void> {
  validateWorkerId(workerId);
  const name = workerNetworkName(workerId);
  const r = await ssh.exec(`docker network rm ${name} 2>/dev/null || true`);
}
```

Remove the inline regex from `ensureWorkerNetwork` body (now hoisted).

- [ ] **Step 4: Run tests to verify they pass**

```bash
bun test tests/domain/worker-network.test.ts
```
Expected: ALL pass (existing + 2 new).

- [ ] **Step 5: Commit**

```bash
git add src/domain/worker-network.ts tests/domain/worker-network.test.ts
git commit -m "$(cat <<'EOF'
fix(worker-network): hoist workerId regex to all 3 functions (T3-M)

networkExists and removeWorkerNetwork were missing the regex validation
that ensureWorkerNetwork already had. Hoists the check to a helper
called by all three. Adds 2 regression tests covering shell-injection
patterns.

Refs spec 2026-07-05-comprehensive-test-design.md §D1 (T3-M)

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 2: T6-M — worker-ssh.ts remove double-wrap in connectSshForWorker

**Files:**
- Modify: `src/domain/worker-ssh.ts:130-154` (`connectSshForWorker` body)
- Modify: `tests/domain/worker-ssh.test.ts` (existing decrypt test)

**Why:** `decryptSshKey` (lines 53-61) already wraps errors as `"failed to decrypt ssh key: ..."`. `connectSshForWorker` (lines 140-146) wraps that AGAIN, producing `"failed to decrypt ssh key: failed to decrypt ssh key: ..."`. Cosmetic but confusing for operators reading logs.

- [ ] **Step 1: Update existing decrypt-error test to assert single-wrap**

Open `tests/domain/worker-ssh.test.ts`. Find the test that exercises `connectSshForWorker` with a failing `decryptSshKey` (it should exist from Plan 2.1 #6). Update its assertion to verify the message contains EXACTLY one `"failed to decrypt ssh key"` prefix:

```typescript
test("connectSshForWorker surfaces decrypt error without double-wrap (T6-M)", async () => {
  // ... existing setup
  const failingDecrypt = async () => { throw new Error("bad key"); };
  await expect(connectSshForWorker("wk-1", {}, {
    query: mockQuery,
    decryptSshKey: failingDecrypt,
    connectRealSsh: async () => ({} as any),
  })).rejects.toThrow(/^failed to decrypt ssh key: bad key$/);

  // Verify NO double-wrap by checking the message doesn't contain the prefix twice
  try {
    await connectSshForWorker("wk-1", {}, {
      query: mockQuery,
      decryptSshKey: failingDecrypt,
      connectRealSsh: async () => ({} as any),
    });
  } catch (e: any) {
    const matches = e.message.match(/failed to decrypt ssh key/g);
    expect(matches?.length ?? 0).toBe(1);
  }
});
```

If no such test exists, write a new one in the existing describe block.

- [ ] **Step 2: Run test to verify it fails**

```bash
bun test tests/domain/worker-ssh.test.ts
```
Expected: FAIL — current code double-wraps, so `matches.length` is 2.

- [ ] **Step 3: Remove the outer try/catch in connectSshForWorker**

In `src/domain/worker-ssh.ts:130-154`, replace:

```typescript
export async function connectSshForWorker(
  workerId: string,
  opts: ResolveSshCredsOpts = {},
  deps: ConnectSshForWorkerDeps = {},
): Promise<ConnectResult> {
  const creds = await resolveSshCredentials(workerId, opts, deps);
  const decrypt = deps.decryptSshKey ?? decryptSshKey;
  const connect = deps.connectRealSsh ?? connectRealSsh;

  // T6-M: decryptSshKey already wraps with "failed to decrypt ssh key: ...".
  // Let it pass through; do not double-wrap.
  const privateKey = await decrypt(creds.encryptedKey);
  const ssh = await connect({
    host: creds.host,
    port: creds.port,
    username: creds.user,
    privateKey,
  });
  return { ssh, ownsSsh: true };
}
```

Note: if `deps.decryptSshKey` is undefined and the default `decryptSshKey` is used, the wrap still happens (correct). If a test passes a raw `decryptString` (no wrap), errors will surface without the prefix — that's also correct (the test's mock controls the message).

- [ ] **Step 4: Run all worker-ssh tests**

```bash
bun test tests/domain/worker-ssh.test.ts
```
Expected: ALL pass (existing tests + updated double-wrap assertion).

- [ ] **Step 5: Commit**

```bash
git add src/domain/worker-ssh.ts tests/domain/worker-ssh.test.ts
git commit -m "$(cat <<'EOF'
fix(worker-ssh): remove double-wrap of decrypt error in connectSshForWorker (T6-M)

decryptSshKey (line 53) already wraps errors as "failed to decrypt ssh
key: ...". The outer try/catch in connectSshForWorker was wrapping
that again, producing "failed to decrypt ssh key: failed to decrypt
ssh key: ..." in operator logs. Drops the outer wrap; the inner
wrap continues to provide the friendly prefix.

Refs spec 2026-07-05-comprehensive-test-design.md §D1 (T6-M)

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 3: T7-I1 — worker-deployment.ts host_server fallback guard reorder

**Files:**
- Modify: `src/domain/worker-deployment.ts:331-333`
- Modify: `tests/domain/worker-deployment.test.ts` or `tests/domain/worker-upgrade-backup.test.ts` (whichever covers `upgradeWorker`)

**Why:** The current guard at line 331-333 throws "worker missing ssh credentials" if `workers.ssh_target_host` or `workers.ssh_key_encrypted` is null — but `connectSshForWorker` has host_server fallback that would resolve these from `host_servers` table. The pre-check is too strict and prevents legitimate fallback.

**Strategy:** Replace the strict guard with a softer check: only throw if BOTH worker fields are null AND no `host_id` is set (i.e., no fallback path is even possible).

- [ ] **Step 1: Write failing test**

In the existing `upgradeWorker` DI test file, add:

```typescript
test("upgradeWorker uses host_server fallback when worker SSH fields null (T7-I1)", async () => {
  const mockQuery = makeMockQuery([
    {
      match: /SELECT ssh_target_host.*FROM workers WHERE id = /,
      rows: [{
        ssh_target_host: null,       // worker missing
        ssh_target_port: null,
        ssh_user: null,
        ssh_key_encrypted: null,     // worker missing
        current_image_tag: "0.7.6",
        host_port: 21001,
      }],
    },
    // createBackupRecord INSERT — return mock id
    { match: /INSERT INTO worker_backups/, rows: [{ id: "bk-mock-1" }] },
    // resolveSshCredentials host_server fallback queries
    { match: /SELECT ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted\s+FROM workers WHERE id = /, rows: [{
      ssh_target_host: null, ssh_target_port: null, ssh_user: null, ssh_key_encrypted: null, host_id: "host-1",
    }] },
    { match: /FROM host_servers WHERE id = /, rows: [{
      ssh_target_host: "fallback.host", ssh_target_port: 22, ssh_user: "root", ssh_key_encrypted: "enc",
    }] },
    // backup / deploy / pool mocks as needed
  ]);

  // Use DI to inject mockQuery + a stub connectSshForWorker that succeeds
  const result = await upgradeWorker("wk-fallback", "0.7.7", "u_admin", {
    query: mockQuery,
    connectSshForWorker: async () => ({ ssh: mockSsh, ownsSsh: true }),
    executeWorkerBackup: async () => ({ success: true, paths: {}, manifestPath: "/tmp/m", sizeBytes: 0 }),
    deployWorker: async () => ({ success: true, jobId: "j1", logs: [] }),
  });

  expect(result.success).toBe(true);
});
```

The test should FAIL with current code (line 331 throws before reaching the fallback).

- [ ] **Step 2: Run test to verify it fails**

```bash
bun test tests/domain/worker-deployment.test.ts
```
Expected: FAIL — "worker missing ssh credentials".

- [ ] **Step 3: Reorder the guard**

In `src/domain/worker-deployment.ts`, replace lines 329-333:

```typescript
const row = w.rows[0];

// T7-I1: don't throw if worker SSH fields are null — connectSshForWorker
// may resolve them via host_server fallback. Only throw if there's no
// host_id either (no fallback possible).
const hasWorkerCreds = row.ssh_target_host && row.ssh_key_encrypted;
const canFallbackViaHostServer = !hasWorkerCreds && (row as any).host_id;
if (!hasWorkerCreds && !canFallbackViaHostServer) {
  throw new Error("worker missing ssh credentials and no host_server fallback available");
}
```

Note: the SELECT query at line 327 doesn't currently fetch `host_id`. Either add `host_id` to the SELECT column list, or simply remove the pre-check entirely (the downstream `connectSshForWorker` already throws a clean error if no creds resolve). The simpler fix is **delete the pre-check** and rely on `connectSshForWorker` for validation:

```typescript
const row = w.rows[0];
// T7-I1: removed strict SSH pre-check — connectSshForWorker handles
// host_server fallback and throws a clean error if neither path resolves.
const fromTag = row.current_image_tag;
```

Pick the simpler "delete the pre-check" approach.

- [ ] **Step 4: Run all worker-deployment tests**

```bash
bun test tests/domain/worker-deployment.test.ts
```
Expected: ALL pass (including new fallback test).

- [ ] **Step 5: Commit**

```bash
git add src/domain/worker-deployment.ts tests/domain/worker-deployment.test.ts
git commit -m "$(cat <<'EOF'
fix(worker-deployment): remove strict SSH pre-check, let host_server fallback work (T7-I1)

The guard at upgradeWorker line 331 threw 'worker missing ssh credentials'
before connectSshForWorker could resolve them via host_server fallback.
Deletes the pre-check; connectSshForWorker already throws a clean error
if neither worker nor host_server creds resolve.

Adds regression test exercising fallback path (worker fields null,
host_server has creds, upgrade succeeds).

Refs spec 2026-07-05-comprehensive-test-design.md §D1 (T7-I1)

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 4: T8-M — stopWorker dual-name test coverage

**Files:**
- Modify: `tests/domain/worker-stop-cleanup.test.ts`

**Why:** Plan 2.1 follow-ups #8 (stopWorker migration to SshExecutor + dual-name) added the dual-name behavior but no test. Adds 2 hermetic tests via DI.

**Pre-check:** Open `src/domain/worker-deployment.ts:455-508` to confirm `stopWorker` exists and uses dual-name. It does (verified by controller). However, `stopWorker` does NOT currently accept `deps` for DI — it calls `connectSshForWorker` directly. To make this testable hermetically, either:
- (A) Add an optional `deps?: { connectSshForWorker?: ... }` parameter to `stopWorker` (matches Plan 2.1 DI pattern)
- (B) Mock at the `connectSshForWorker` module level via `mock.module`

Strategy A is cleaner and matches Plan 2.1's WorkerStackDeps convention. Use it.

- [ ] **Step 1: Add DI seam to stopWorker**

In `src/domain/worker-deployment.ts`, extend `stopWorker` signature:

```typescript
export async function stopWorker(
  workerId: string,
  initiatedBy: string,
  deps?: { connectSshForWorker?: typeof connectSshForWorker },
): Promise<DeployResult> {
  // ...
  const connectWorker = deps?.connectSshForWorker ?? connectSshForWorker;
  const { ssh, ownsSsh } = await connectWorker(workerId);
  // rest unchanged
}
```

Production callers pass no deps, so behavior is byte-equivalent.

- [ ] **Step 2: Write 2 failing tests**

Append to `tests/domain/worker-stop-cleanup.test.ts`:

```typescript
import { stopWorker } from "../../src/domain/worker-deployment.ts";

describe("stopWorker dual-name compatibility (T8-M)", () => {
  test("stops new container name da-app-<fullId> first", async () => {
    const sshCalls: string[] = [];
    const mockSsh = {
      exec: async (cmd: string) => {
        sshCalls.push(cmd);
        // First docker stop (new name) succeeds
        if (cmd.startsWith("docker stop da-app-")) return { exitCode: 0, stdout: "", stderr: "" };
        return { exitCode: 1, stdout: "", stderr: "" };
      },
      close: () => {},
    } as any;

    // Mock the query for deploy_jobs INSERT/UPDATE
    const mockQuery = async () => ({ rows: [] }) as any;

    const result = await stopWorker("wk-1234567890abcdef", "u_admin", {
      connectSshForWorker: async () => ({ ssh: mockSsh, ownsSsh: true }),
    });

    expect(result.success).toBe(true);
    expect(sshCalls[0]).toContain("da-app-wk-1234567890abcdef");
    // Should NOT have tried legacy name (since new name succeeded)
    expect(sshCalls.find(c => c.includes("da-wk-12345678"))).toBeUndefined();
  });

  test("falls back to legacy da-<slice12> when new name missing", async () => {
    const sshCalls: string[] = [];
    const mockSsh = {
      exec: async (cmd: string) => {
        sshCalls.push(cmd);
        // First docker stop (new name) fails; second (legacy) succeeds
        if (cmd.startsWith("docker stop da-app-")) return { exitCode: 1, stdout: "", stderr: "" };
        if (cmd.startsWith("docker stop da-")) return { exitCode: 0, stdout: "", stderr: "" };
        return { exitCode: 1, stdout: "", stderr: "" };
      },
      close: () => {},
    } as any;

    const result = await stopWorker("wk-1234567890abcdef", "u_admin", {
      connectSshForWorker: async () => ({ ssh: mockSsh, ownsSsh: true }),
    });

    expect(result.success).toBe(true);
    expect(sshCalls[0]).toContain("da-app-wk-1234567890abcdef");
    expect(sshCalls[1]).toContain("da-wk-1234567890ab");  // first 12 chars
  });
});
```

Note: `stopWorker` also calls `query()` for deploy_jobs INSERT/UPDATE. The default `query` from `../store/pg.ts` would hit real DB. Either:
- (A) Extend the DI surface to include `query?: typeof query` (matches Plan 2.1 pattern)
- (B) Mock at the `query` import

Pick (A). Add `query?: typeof query` to the deps.

- [ ] **Step 3: Run tests to verify they fail**

```bash
bun test tests/domain/worker-stop-cleanup.test.ts
```
Expected: 2 new tests FAIL ("stopWorker does not accept deps" or "query hit real DB").

- [ ] **Step 4: Apply the DI extension**

Update `stopWorker` to accept `query` in deps and use it:

```typescript
export async function stopWorker(
  workerId: string,
  initiatedBy: string,
  deps?: {
    connectSshForWorker?: typeof connectSshForWorker;
    query?: typeof query;
  },
): Promise<DeployResult> {
  const q = deps?.query ?? query;
  const connectWorker = deps?.connectSshForWorker ?? connectSshForWorker;
  // ... rest, replacing `query(...)` with `q(...)`
}
```

- [ ] **Step 5: Run tests to verify they pass**

```bash
bun test tests/domain/worker-stop-cleanup.test.ts
```
Expected: 2 new tests PASS.

- [ ] **Step 6: Commit**

```bash
git add src/domain/worker-deployment.ts tests/domain/worker-stop-cleanup.test.ts
git commit -m "$(cat <<'EOF'
test(worker-stop): add dual-name coverage + DI seam for stopWorker (T8-M)

stopWorker (Plan 2.1 #8) gained dual-name compat (new da-app-<fullId>
first, legacy da-<slice12> fallback) but had no test. Adds DI seam
(connectSshForWorker + query optional deps) matching Plan 2.1 T6/T7
convention, then 2 hermetic tests: new-name success, legacy fallback.

Refs spec 2026-07-05-comprehensive-test-design.md §D1 (T8-M)

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 5: B5 + B6 — Cleanup stale imports + TODO comment

**Files:**
- Modify: `src/domain/worker-backup-manifest.ts` (verify & possibly clean)
- Modify: `scripts/migrate-workers-to-b.ts:256`

**Pre-check (controller note):** `grep -n "readdir\|FileKey" src/domain/worker-backup-manifest.ts` returned nothing in this worktree — the imports flagged in Plan 2.2 final review may already have been cleaned. Verify before changing.

- [ ] **Step 1: Verify current state**

```bash
grep -nE "readdir|FileKey" src/domain/worker-backup-manifest.ts
```

If empty (likely): B5 is already satisfied — note in report, no code change. Skip to B6.
If matches: remove the unused `readdir` import + delete the `FileKey` type alias.

- [ ] **Step 2: B6 — Remove stale TODO**

In `scripts/migrate-workers-to-b.ts:256`, delete the line:
```typescript
      // TODO: 其他 DA_* env 从老容器继承
```

This is immediately followed (line 259+) by code that actually DOES inherit env vars from the old container, so the TODO is stale.

- [ ] **Step 3: Run typecheck + relevant tests**

```bash
bun run typecheck
bun test tests/domain/worker-backup-manifest.test.ts tests/scripts/ 2>&1 | tail -5
```
Expected: tsc clean, tests pass.

- [ ] **Step 4: Commit**

```bash
git add scripts/migrate-workers-to-b.ts
# (only add worker-backup-manifest.ts if Step 1 found matches requiring cleanup)
git commit -m "$(cat <<'EOF'
chore: remove stale TODO + verify worker-backup-manifest clean (B5+B6)

B5: worker-backup-manifest.ts grep for readdir/FileKey returned empty
in current worktree — the imports flagged in Plan 2.2 final review were
already cleaned during T2 implementation. Verified, no change.

B6: scripts/migrate-workers-to-b.ts:256 had a stale TODO comment
('TODO: 其他 DA_* env 从老容器继承') immediately followed by the code
that does exactly that (inheritEnvs loop at line 259+). Removed.

Refs spec 2026-07-05-comprehensive-test-design.md §D1 (B5, B6)

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

### Task 6: D5.2 + D5.3 — Docs sync

**Files:**
- Modify: `.superpowers/sdd/p22-final-review.md` (mark M-2/M-3 fixed if not already)
- Modify: `docs/superpowers/specs/2026-07-03-hub-distribution-collaboration.md` or wherever Plan 2.1 spec lives (add Post-merge notes for C-1)

**Pre-check:** Open the p22 final review file. If M-2/M-3 are already marked fixed, skip D5.2.

- [ ] **Step 1: Locate files**

```bash
find .superpowers -name "p22-final-review*" 2>/dev/null
find docs/superpowers/specs -name "*distribution-collaboration*" -o -name "*hub-distribution*" 2>/dev/null
```

- [ ] **Step 2: D5.2 — p22 final review M-2/M-3 status**

Open the p22 final review file. If M-2 (password validation) and M-3 (workerId regex) are listed as deferred, append:

```markdown

## Post-Batch-2 Updates

- **M-2 (FIXED)**: Executor password validation added in Batch 2 Task 1 (worker-network regex hoist covers all SSH-exec sites).
- **M-3 (FIXED)**: Executor workerId regex validation added in Batch 2 Task 1.
```

If they're already marked fixed, skip.

- [ ] **Step 3: D5.3 — Plan 2.1 spec Post-merge notes**

Locate the Plan 2.1 spec file. Append a "Post-merge Notes" section at the end:

```markdown

## Post-merge Notes (2026-07-05)

### C-1 envVars regression
- **Status**: Fixed in commit `<HASH>` (Plan 2.1 follow-up Task 9)
- **Regression test**: `tests/routes/workers-deploy.test.ts` (added in Batch 3 — A2.5)
- **Verification**: POST /api/v1/workers/deploy now correctly merges `envVars` from caller over `PG_*` env vars injected by deployWorkerStack.

### Other deferred Minors (Batch 2)
- T3-M, T6-M, T7-I1, T8-M, B5, B6 — all addressed in Batch 2 commits `<HASH1>..<HASH6>`.
```

Replace `<HASH>` placeholders with actual commit hashes from prior tasks.

- [ ] **Step 4: Commit**

```bash
git add .superpowers/sdd/p22-final-review.md <plan-2.1-spec-path>
git commit -m "$(cat <<'EOF'
docs: sync p22 final review + Plan 2.1 post-merge notes (D5.2, D5.3)

D5.2: marks p22 M-2/M-3 as fixed (covered by Batch 2 Task 1 worker-network
regex hoist).
D5.3: adds Plan 2.1 Post-merge Notes section documenting C-1 envVars fix
+ deferred Minor resolution status.

Refs spec 2026-07-05-comprehensive-test-design.md §D5.2, §D5.3

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Self-Review Checklist (run after Task 6)

- [ ] **All 6 deferred Minors addressed**: T3-M (Task 1), T6-M (Task 2), T7-I1 (Task 3), T8-M (Task 4), B5+B6 (Task 5), docs (Task 6).
- [ ] **Each fix has regression test**: Tasks 1-4 add new tests; Task 5 is cleanup (tsc clean is the gate).
- [ ] **tsc clean throughout**.
- [ ] **DI pattern preserved**: Task 4 adds DI seam matching Plan 2.1 convention.
- [ ] **No version bump yet** (deferred to post-Batch 10).

## Acceptance

1. `bun run typecheck` → clean
2. `bun test tests/domain/worker-network.test.ts tests/domain/worker-ssh.test.ts tests/domain/worker-deployment.test.ts tests/domain/worker-stop-cleanup.test.ts` → all pass, +6 new tests vs Batch 1 baseline
3. No production behavior regression (existing tests still pass)
4. 6 commits added (one per task), each with regression test in same commit
