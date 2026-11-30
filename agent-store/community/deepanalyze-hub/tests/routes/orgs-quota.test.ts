// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/orgs-quota.test.ts
//
// Org-route wiring for max_workers (migration 045): POST/PATCH accept it,
// invalid values are rejected with 400, and the field round-trips through
// the DB. Enforcement at deploy is covered in workers-quota.test.ts.
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createOrgRoutes } from "../../src/server/routes/orgs";

const TEST_USER_ID = "test-org-quota-super-admin";
const TEST_PARENT_ORG = "test-org-quota-parent";
const TEST_CHILD_ORG = "test-org-quota-child";

async function seedRootUser(): Promise<void> {
  const pool = getPool();
  // parent org under which POST /orgs children land
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Org Quota Parent', 'org_quota_parent', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [TEST_PARENT_ORG],
  );
  await pool.query(
    `INSERT INTO users (id, username, display_name, is_super_admin, status)
     VALUES ($1, 'org-quota-admin', 'Org Quota Admin', true, 'active')
     ON CONFLICT (id) DO NOTHING`,
    [TEST_USER_ID],
  );
}

async function cleanupFixture(): Promise<void> {
  const pool = getPool();
  // POST /orgs generates a random org_<uuid> id (createOrg), so match the
  // child by code; must be deleted before the parent (FK on parent_id).
  await pool.query(
    `DELETE FROM organizations WHERE code = $1 OR id = $2`,
    ["test-org-quota-child", TEST_CHILD_ORG],
  );
  await pool.query(`DELETE FROM users WHERE id = $1`, [TEST_USER_ID]);
  await pool.query(`DELETE FROM organizations WHERE id = $1`, [TEST_PARENT_ORG]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/orgs", createOrgRoutes());
  return app;
}

describe("POST /api/v1/orgs & PATCH — max_workers validation + persistence", () => {
  beforeEach(async () => {
    await cleanupFixture();
    await seedRootUser();
  });
  afterEach(async () => {
    await cleanupFixture();
  });

  test("POST /orgs accepts max_workers and persists it", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/orgs", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Quota Child Org", code: TEST_CHILD_ORG, type: "department", parent_id: TEST_PARENT_ORG, max_workers: 7 }),
    });
    expect(res.status).toBe(201);
    const body = await res.json();
    expect(body.organization.max_workers).toBe(7);
  });

  test("POST /orgs defaults max_workers to null when omitted (unlimited)", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/orgs", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Quota Child Org", code: TEST_CHILD_ORG, type: "department", parent_id: TEST_PARENT_ORG }),
    });
    expect(res.status).toBe(201);
    const body = await res.json();
    expect(body.organization.max_workers).toBeNull();
  });

  test("POST /orgs rejects negative max_workers with 400", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/orgs", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Bad Org", code: TEST_CHILD_ORG, type: "department", parent_id: TEST_PARENT_ORG, max_workers: -3 }),
    });
    expect(res.status).toBe(400);
  });

  test("POST /orgs rejects non-integer max_workers with 400", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/orgs", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Bad Org", code: TEST_CHILD_ORG, type: "department", parent_id: TEST_PARENT_ORG, max_workers: 2.5 }),
    });
    expect(res.status).toBe(400);
  });

  test("POST /orgs/:id/children accepts max_workers", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request(`/api/v1/orgs/${TEST_PARENT_ORG}/children`, {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Child", code: TEST_CHILD_ORG, type: "team", max_workers: 4 }),
    });
    expect(res.status).toBe(201);
    expect((await res.json()).organization.max_workers).toBe(4);
  });

  test("PATCH /orgs/:id sets max_workers (including 0)", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    // create child first — capture the generated org_<uuid> id (code ≠ id)
    const created = await app.request(`/api/v1/orgs/${TEST_PARENT_ORG}/children`, {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Child", code: TEST_CHILD_ORG, type: "team" }),
    });
    const childId = (await created.json()).organization.id;
    const res = await app.request(`/api/v1/orgs/${childId}`, {
      method: "PATCH",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ max_workers: 0 }),
    });
    expect(res.status).toBe(200);
    expect((await res.json()).organization.max_workers).toBe(0);
  });

  test("PATCH /orgs/:id clears max_workers with null", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const created = await app.request(`/api/v1/orgs/${TEST_PARENT_ORG}/children`, {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Child", code: TEST_CHILD_ORG, type: "team", max_workers: 5 }),
    });
    const childId = (await created.json()).organization.id;
    const res = await app.request(`/api/v1/orgs/${childId}`, {
      method: "PATCH",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ max_workers: null }),
    });
    expect(res.status).toBe(200);
    expect((await res.json()).organization.max_workers).toBeNull();
  });
});
