// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/domain/worker-join-token.test.ts
//
// Spec §C1.2 — Hub joinToken validation (4 cases)
//
// The Hub must reject four token failure modes:
//   1. Replay: token already used (use_count >= max_uses)
//   2. Expired: token issued > 24h ago (expires_at < now)
//   3. Wrong: token does not exist (no row matched)
//   4. Not-yours: token belongs to a different worker/user
//
// Pattern: real test Postgres (same as worker-pg-credentials.test.ts /
// worker-heartbeat.test.ts). Each test seeds a join_tokens row in the
// desired state, calls consumeJoinToken, and asserts ConsumeResult.reason.
//
// NOTE: this file previously used bun's mock.module to stub src/store/pg.
// That approach was removed — bun's mock.module cannot be restored, so the
// fake pg module leaked into every test file loaded after this one in a
// full-suite run, breaking all DB-backed tests (observed as 401s in
// tests/routes/*). See tests/routes/host-servers-probe.test.ts history.
//
// PRODUCTION GAP (documented, not fixed — test-only repo per plan):
//   Case 4 (token-not-yours) is NOT enforced by consumeJoinToken today.
//   The function does not take a caller workerId/userId argument; it only
//   validates token shape + expiry + use_count. Spec §C1.2 case 4 is
//   therefore characterized here against the *intended* contract — the
//   test asserts the CURRENT behavior (assigned_user_id is returned in
//   meta but not validated) so a future fix can flip the assertion. See
//   the "Concerns" section of the batch-8 task report.
import { describe, test, expect, beforeEach, afterAll } from "bun:test";
import { randomUUID } from "node:crypto";
import { query, closePool } from "../../src/store/pg";
import { consumeJoinToken } from "../../src/domain/join-token";
import type { JoinTokenRow } from "../../src/domain/join-token";

const ORG_ID = "org_test_join_token";

// Track token ids created by these tests for cleanup.
const createdTokenIds: string[] = [];

// Build a valid token row with sensible defaults; tests override fields.
function makeRow(overrides: Partial<JoinTokenRow> = {}): JoinTokenRow {
  return {
    id: `jtk_test_${randomUUID().replace(/-/g, "").slice(0, 16)}`,
    token: `djt_test_${randomUUID().replace(/-/g, "")}`,
    organization_id: ORG_ID,
    assigned_user_id: null,
    expires_at: new Date(Date.now() + 60 * 60 * 1000), // +1h, well within 24h
    consumed_at: null,
    use_count: 0,
    max_uses: 1,
    ...overrides,
  };
}

/** Insert a seeded row into the real join_tokens table. */
async function seedRow(row: JoinTokenRow): Promise<void> {
  await query(
    `INSERT INTO join_tokens (id, token, organization_id, assigned_user_id,
                              created_by, expires_at, consumed_at, use_count, max_uses)
     VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)`,
    [
      row.id,
      row.token,
      row.organization_id,
      row.assigned_user_id,
      "usr_test_join_token_seeder",
      row.expires_at,
      row.consumed_at,
      row.use_count,
      row.max_uses,
    ],
  );
  createdTokenIds.push(row.id);
}

describe("consumeJoinToken — §C1.2 validation paths", () => {
  beforeEach(async () => {
    // Seed parent org (FK target) idempotently.
    await query(
      `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
       VALUES ($1, 'Join Token Test Org', 'test_join_token', NULL, 0, $1, 'root', '{}'::jsonb)
       ON CONFLICT (id) DO NOTHING`,
      [ORG_ID],
    );
  });

  // ─── 1. Replay: token already consumed (use_count >= max_uses) ──────────
  test("replay: use_count >= max_uses → invalid, reason=already consumed", async () => {
    const row = makeRow({ use_count: 1, max_uses: 1, consumed_at: new Date() });
    await seedRow(row);

    const result = await consumeJoinToken(row.token);

    expect(result.valid).toBe(false);
    expect(result.reason).toMatch(/already consumed|replay/i);
  });

  // ─── 2. Expired: expires_at < now (issued > 24h ago) ───────────────────
  test("expired: expires_at in the past → invalid, reason=expired", async () => {
    const row = makeRow({
      expires_at: new Date(Date.now() - 25 * 60 * 60 * 1000), // -25h
    });
    await seedRow(row);

    const result = await consumeJoinToken(row.token);

    expect(result.valid).toBe(false);
    expect(result.reason).toMatch(/expired/i);
  });

  // ─── 3. Wrong: malformed / unknown token → no row matched ──────────────
  test("wrong: token not found in table → invalid, reason=not found", async () => {
    const result = await consumeJoinToken("djt_this_token_does_not_exist");

    expect(result.valid).toBe(false);
    expect(result.reason).toMatch(/not found/i);
  });

  // ─── 4. Not-yours: token belongs to a different worker/user ────────────
  //
  // PRODUCTION GAP: consumeJoinToken does NOT validate assigned_user_id
  // against a caller. Spec §C1.2 expects rejection, but the current
  // implementation returns `valid: true` and surfaces assigned_user_id
  // in meta for the route to use. This test pins the *current* behavior
  // so a future fix has a clear signal to flip the assertion; the
  // report flags the gap for the spec owner.
  test("not-yours: assigned_user_id mismatch — CURRENTLY NOT ENFORCED (gap)", async () => {
    const row = makeRow({ assigned_user_id: "usr_someone_else" });
    await seedRow(row);

    const result = await consumeJoinToken(row.token);

    // Pin current (incorrect) behavior — should flip to false when fixed.
    expect(result.valid).toBe(true);
    expect(result.meta?.assignedUserId).toBe("usr_someone_else");

    // When the production gap is fixed, the intended assertion is:
    //   expect(result.valid).toBe(false);
    //   expect(result.reason).toMatch(/not.yours|mismatch|assigned/i);
  });
});

// ─── Bonus: confirm happy path so the seed harness itself is trusted ──────
describe("consumeJoinToken — happy path (harness sanity)", () => {
  beforeEach(async () => {
    await query(
      `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
       VALUES ($1, 'Join Token Test Org', 'test_join_token', NULL, 0, $1, 'root', '{}'::jsonb)
       ON CONFLICT (id) DO NOTHING`,
      [ORG_ID],
    );
  });

  test("valid unused token within expiry → valid: true", async () => {
    const row = makeRow({ use_count: 0, max_uses: 1 });
    await seedRow(row);

    const result = await consumeJoinToken(row.token);

    expect(result.valid).toBe(true);
    expect(result.meta?.organizationId).toBe(ORG_ID);
  });

  test("happy path consumption increments use_count in DB", async () => {
    const row = makeRow({ use_count: 0, max_uses: 1 });
    await seedRow(row);

    await consumeJoinToken(row.token);

    const { rows } = await query<{ use_count: number; consumed_at: string | null }>(
      `SELECT use_count, consumed_at FROM join_tokens WHERE id = $1`,
      [row.id],
    );
    expect(rows[0].use_count).toBe(1);
    expect(rows[0].consumed_at).not.toBeNull();
  });
});

afterAll(async () => {
  // Cleanup seeded tokens (org row is left behind — harmless, idempotent).
  if (createdTokenIds.length > 0) {
    await query(`DELETE FROM join_tokens WHERE id = ANY($1)`, [createdTokenIds]);
  }
  await closePool();
});
