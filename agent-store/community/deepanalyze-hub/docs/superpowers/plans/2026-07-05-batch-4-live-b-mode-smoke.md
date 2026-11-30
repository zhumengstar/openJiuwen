# Batch 4 — Module A Live B-mode Smoke (A5)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development.

**Goal:** Implement the A5 live B-mode smoke test as a single-file `test.slow` Playwright-style spec that exercises the full deploy → upgrade → backup → cleanup lifecycle against a real local Docker host. Skip gracefully when environment prerequisites are missing.

**Architecture:** A single new test file `tests/e2e/live-b-mode-smoke.spec.ts` using Bun's test runner with `slow` tier marker. The test uses `seed-test-host-server.ts` (created in Batch 1 Task 8) to seed a host_server pointing at localhost:22, then issues real API calls to deploy/upgrade/stop/restart/delete a worker. Skip gate: if `~/.ssh/id_ed25519` is missing OR `localhost:22` is unreachable, the entire describe block skips with a clear message.

**Tech Stack:** `bun test` (slow tier), real fetch against Hub API, real Docker via SSH.

## Global Constraints

- Tests use `bun test` with slow tier marker (`baseTest` for non-slow, `baseTest.skip` for slow) — re-check exact pattern in `tests/helpers/tiers.ts`.
- Skip gracefully when SSH key missing OR localhost:22 unreachable.
- Use existing helpers: `seed-test-host-server.ts` (Batch 1), `cleanupSeedTestData` (Batch 1).
- Conventional commit with `Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>`.
- YAGNI — single file, 8 numbered lifecycle steps from spec line 209-217.

---

### Task 1: Write A5 live B-mode smoke spec

**Files:**
- Create: `tests/e2e/live-b-mode-smoke.spec.ts`

**Interfaces:**
- Consumes: `tests/helpers/tiers.ts` (`baseTest`, slow marker); `scripts/seed-test-host-server.ts` (idempotent seed); Hub API endpoints.

**Why:** Spec §A5 mandates a real-worker end-to-end lifecycle smoke test. Will skip in sandbox; runs in dev/CI-with-docker environments.

- [ ] **Step 1: Read tier helpers + existing e2e spec patterns**

```
tests/helpers/tiers.ts
tests/e2e/fixtures.ts (for global setup/teardown context)
scripts/seed-test-host-server.ts (for seed pattern)
```

- [ ] **Step 2: Write the spec with skip gate**

Pseudocode:

```typescript
import { describe, test, beforeAll, afterAll, expect } from "bun:test";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { homedir } from "node:os";
import net from "node:net";

const SSH_KEY = join(homedir(), ".ssh", "id_ed25519");
const sshKeyExists = existsSync(SSH_KEY);

function sshReachable(): Promise<boolean> {
  return new Promise((resolve) => {
    const socket = new net.Socket();
    socket.setTimeout(2000);
    socket.on("connect", () => { socket.destroy(); resolve(true); });
    socket.on("timeout", () => { socket.destroy(); resolve(false); });
    socket.on("error", () => resolve(false));
    socket.connect(22, "localhost");
  });
}

let reachable = false;
beforeAll(async () => { reachable = await sshReachable(); });

const SHOULDRUN = sshKeyExists; // refine after checking reachable in beforeAll

describe.skip(!SHOULDRUN, "A5 live B-mode smoke (skipped: SSH key or host unavailable)")("A5 live B-mode smoke", () => {
  // ... 8 numbered tests from spec
});
```

(Investigate `describe.skip` syntax in current bun — may need conditional `describe` or `describe.if`.)

The 8 tests:
1. POST /api/v1/workers/deploy → 202, worker row exists, host_port non-null, da_url port matches
2. docker ps on host → da-net-<id>, da-pg-<id>, da-app-<id> all running
3. GET da-app /api/health → 200, version + module_states fields
4. POST /:id/upgrade (same image_tag) → backup row created, manifest.json valid, deploy_jobs success
5. Set expires_at past + trigger cleanup cron → backup files deleted, status='deleted'
6. POST /:id/stop → da-app-<id> stopped, worker.status='offline'
7. POST /:id/restart → da-app-<id> restarted, worker.status='online'
8. DELETE (deleteWorkerStack) → all containers + network + volume cleared

Each test uses real `fetch` against `http://localhost:22000/api/v1/...` with a super_admin JWT from `issueTokenPair`.

- [ ] **Step 3: Verify the skip gate works in sandbox**

```bash
bun test tests/e2e/live-b-mode-smoke.spec.ts
```

Expected: skipped with reason "SSH key or host unavailable".

- [ ] **Step 4: Verify transpile + typecheck**

```bash
bun build tests/e2e/live-b-mode-smoke.spec.ts --no-bundle 2>&1 | tail -10
bunx tsc --noEmit
```

- [ ] **Step 5: Commit**

```bash
git add tests/e2e/live-b-mode-smoke.spec.ts
git commit -m "$(cat <<'EOF'
test(e2e): add A5 live B-mode smoke spec with SSH skip gate

Single-file slow-tier spec covering the full deploy → upgrade →
backup → cleanup lifecycle against a real local Docker host via
localhost:22. Skip gate: if ~/.ssh/id_ed25519 missing OR localhost:22
unreachable, the entire block skips with a clear message. Runs in
dev/CI-with-docker environments; skipped in sandboxes.

Refs spec 2026-07-05-comprehensive-test-design.md §A5

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Acceptance Criteria

1. File `tests/e2e/live-b-mode-smoke.spec.ts` exists with skip gate
2. `bun test tests/e2e/live-b-mode-smoke.spec.ts` either passes (env-permitting) or skips gracefully with reason
3. `bunx tsc --noEmit` clean
4. No production code changes
