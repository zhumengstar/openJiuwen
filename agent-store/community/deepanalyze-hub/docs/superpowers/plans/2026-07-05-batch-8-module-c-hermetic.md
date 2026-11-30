# Batch 8 — Module C Hermetic Tests (Hub↔DA Integration)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development.

**Goal:** Add hermetic Vitest coverage for Hub↔DA integration points that can be tested without both apps running simultaneously. Covers C1.2 (joinToken validation), C1.4 (multitenant isolation), C2.x (heartbeat), C3.x (config/skill sync).

**Architecture:** Two repos, two test files. Hub-side tests live in Hub worktree; DA-side tests live in DA worktree. All hermetic with `vi.mock` / `MockSshExecutor` patterns.

**Tech Stack:** Vitest (DA) + `bun test` (Hub), `vi.mock` / `mock(async () => ...)`.

## Global Constraints

- All tests hermetic — no live services.
- Hub tests in `/mnt/d/code/deepanalyze/deepanalyze-hub/.claude/worktrees/batch-1-test-infra/`
- DA tests in `/mnt/d/code/deepanalyze/deepanalyze/.claude/worktrees/batch-1-test-infra/`
- Run `npm test` / `bun test` after each task.
- Conventional commits per repo.
- YAGNI — only spec-mandated gaps.
- No production changes unless escalating a real bug.

---

### Task 1: C1.2 Hub joinToken validation (4 cases)

**Repo:** Hub
**File:** `tests/routes/workers-deploy.test.ts` (extend) OR `tests/domain/worker-join-token.test.ts` (new if no fit)

**Why:** Spec §C1.2 mandates 4 cases for joinToken validation. The Hub must reject: replay (already-used), expired, wrong token, token-not-yours.

**Production source to read:**
```
src/domain/worker-join-token.ts (if exists) OR look in src/domain/worker-deployment.ts + src/server/routes/workers.ts for token validation logic
```

**Tests to write (4 cases):**
1. Replay: token already used → 401/403 with audit log
2. Expired: token issued > 24h ago → 401/403
3. Wrong: malformed token → 401/403
4. Not-yours: token belongs to different worker → 401/403

Use existing Hono app test pattern + mocked PG pool.

**Commit:**
```
test(workers): cover joinToken validation 4 paths (C1.2)

Refs spec 2026-07-05-comprehensive-test-design.md §C1.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
```

---

### Task 2: C2.x Heartbeat format + Hub-unreachable graceful (DA-side, 4 cases)

**Repo:** DA
**File:** `tests/hub-heartbeat.test.ts` (new)

**Why:** Spec §C2.1 mandates heartbeat format. §C2.3 mandates Hub-unreachable graceful handling (retry, exponential backoff, no main-flow block).

**Production source to read:**
```
src/services/hub/heartbeat.ts (or similar)
src/services/hub/hub-client.ts (look for heartbeat/postHeartbeat function)
```

**Tests to write (4 cases):**
1. `postHeartbeat` sends correct payload: `{ moduleHealth, daVersion }` to `/api/hub/workers/self/heartbeat`
2. Hub returns 5xx → heartbeat retries with exponential backoff
3. Hub unreachable (fetch rejects) → retry, no throw, no main-flow block
4. After 3 retries → gives up gracefully (logs error, returns)

Use `vi.stubGlobal("fetch", ...)` + `vi.useFakeTimers()` for backoff.

**Commit:**
```
test(hub): cover heartbeat payload + retry/backoff (C2.1, C2.3)

Refs spec 2026-07-05-comprehensive-test-design.md §C2.1, §C2.3

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
```

---

### Task 3: C3.x Config/Skill sync (DA-side, 3 cases)

**Repo:** DA
**File:** `tests/sync-from-hub.test.ts` (extend) — already exists from Batch 5

**Why:** Spec §C3.1 mandates config distribution, §C3.2 mandates skill distribution. Both are pulled by DA from Hub.

**Production source to read:**
```
src/services/hub/sync-from-hub.ts
src/services/hub/hub-client.ts
```

**Tests to append (3 cases):**
1. Config distribution: Hub posts new config → DA pulls on next sync → applies → persists
2. Skill distribution: Hub assigns skill via POST /api/v1/worker-skills → DA pulls via GET /api/hub/sync-skills → loads
3. Skill revocation: org_admin revokes skill in Hub → DA receives sync → unloads

Use existing `vi.hoisted` + `vi.mock` pattern from Batch 5.

**Commit:**
```
test(hub-sync): cover config distribution + skill assign/revoke (C3.1, C3.2)

Refs spec 2026-07-05-comprehensive-test-design.md §C3.1, §C3.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
```

---

## Acceptance Criteria

1. Hub test suite passes (no regressions)
2. DA test suite passes (no regressions)
3. 11 new tests added across 3 files
4. Spec §C1.2, §C2.1, §C2.3, §C3.1, §C3.2 each have ≥1 new test
5. All hermetic (no live services)
