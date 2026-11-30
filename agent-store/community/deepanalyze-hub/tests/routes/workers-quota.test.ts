// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/workers-quota.test.ts
//
// Tenant worker quota enforcement at POST /api/v1/workers/deploy
// (migration 045 / src/domain/tenant-quota.ts). Quota = max_workers on the
// nearest ancestor (incl. self) along the org path, counting active workers
// (pending/approved/online/offline) across that ancestor's subtree.
//
// Uses the deploy route's legacy SSH path (raw ssh_* fields) so quota checks
// fire without a real host_server. deployWorkerStack is fire-and-forget; for
// the "allowed" cases it logs an async SSH error but the route still returns
// 202, and the 'pending' worker row remains (counted by later deploys).
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createWorkerRoutes } from "../../src/server/routes/workers";

const TEST_USER_ID = "test-quota-super-admin";
const TEST_ROOT_ORG = "test-quota-root-org";
const TEST_CHILD_ORG = "test-quota-child-org";

const LEGACY_BODY = (orgId: string) => ({
  organization_id: orgId,
  ssh_host: "127.0.0.1",
  ssh_port: 22,
  ssh_user: "nobody",
  ssh_private_key: "-----BEGIN OPENSSH PRIVATE KEY-----\nfake\n-----END OPENSSH PRIVATE KEY-----\n",
  image_tag: "deepanalyze/test:quota",
});

async function seedOrg(id: string, name: string, parentId: string | null, maxWorkers: number | null): Promise<void> {
  const pool = getPool();
  const path = parentId === null ? id : `${parentId}/${id}`;
  const level = parentId === null ? 0 : path.split("/").length - 1;
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings, max_workers)
     VALUES ($1, $2, $3, $4, $5, $6, 'root', '{}'::jsonb, $7)
     ON CONFLICT (id) DO UPDATE SET max_workers = EXCLUDED.max_workers, path = EXCLUDED.path, parent_id = EXCLUDED.parent_id, level = EXCLUDED.level`,
    [id, name, id, parentId, level, path, maxWorkers],
  );
}

async function seedWorker(orgId: string, status: string, suffix: string): Promise<void> {
  const pool = getPool();
  const id = `wkr_quota_${suffix}_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 8)}`;
  await pool.query(
    `INSERT INTO workers (id, name, hostname, endpoint, version, capabilities,
                          worker_token, status, protocol_version, applied_at,
                          organization_id, current_image_tag)
     VALUES ($1, $2, '127.0.0.1', 'http://127.0.0.1:21000', 'quota-test', '{}'::jsonb,
             $3, $4, 2, NOW(), $5, 'deepanalyze/test:quota')`,
    [id, `quota-worker-${suffix}`, `wkt_${suffix}`, status, orgId],
  );
}

async function countActiveWorkers(orgId: string): Promise<number> {
  const pool = getPool();
  const { rows } = await pool.query<{ count: number }>(
    `SELECT COUNT(*)::int AS count FROM workers
      WHERE organization_id = $1 AND status IN ('pending','approved','online','offline')`,
    [orgId],
  );
  return rows[0]?.count ?? 0;
}

async function cleanupFixture(): Promise<void> {
  const pool = getPool();
  const orgs = [TEST_CHILD_ORG, TEST_ROOT_ORG];
  await pool.query(
    `DELETE FROM deploy_jobs WHERE worker_id IN (
       SELECT id FROM workers WHERE organization_id = ANY($1::text[])
     )`,
    [orgs],
  );
  await pool.query(`DELETE FROM workers WHERE organization_id = ANY($1::text[])`, [orgs]);
  await pool.query(
    `DELETE FROM join_tokens WHERE organization_id = ANY($1::text[]) OR created_by = $2`,
    [orgs, TEST_USER_ID],
  );
  await pool.query(`DELETE FROM users WHERE id = $1`, [TEST_USER_ID]);
  await pool.query(`DELETE FROM organizations WHERE id = ANY($1::text[])`, [orgs]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/workers", createWorkerRoutes());
  return app;
}

describe("POST /api/v1/workers/deploy — tenant quota (migration 045)", () => {
  beforeEach(async () => {
    await cleanupFixture();
    const pool = getPool();
    await pool.query(
      `INSERT INTO users (id, username, display_name, is_super_admin, status)
       VALUES ($1, 'quota-admin', 'Quota Admin', true, 'active')
       ON CONFLICT (id) DO NOTHING`,
      [TEST_USER_ID],
    );
    await seedOrg(TEST_ROOT_ORG, "Quota Root", null, null); // root: unlimited by default
    await seedOrg(TEST_CHILD_ORG, "Quota Child", TEST_ROOT_ORG, null);
  });
  afterEach(async () => {
    await cleanupFixture();
  });

  test("no max_workers anywhere → unlimited (5 existing workers, still allowed)", async () => {
    for (let i = 0; i < 5; i++) await seedWorker(TEST_CHILD_ORG, "approved", `unlim${i}`);
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(LEGACY_BODY(TEST_CHILD_ORG)),
    });
    expect(res.status).toBe(202);
  });

  test("max_workers=2 on child, 2 approved → deploy blocked with 409 + quota payload", async () => {
    await seedOrg(TEST_CHILD_ORG, "Quota Child", TEST_ROOT_ORG, 2);
    await seedWorker(TEST_CHILD_ORG, "approved", "qa1");
    await seedWorker(TEST_CHILD_ORG, "approved", "qa2");
    expect(await countActiveWorkers(TEST_CHILD_ORG)).toBe(2);

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(LEGACY_BODY(TEST_CHILD_ORG)),
    });
    expect(res.status).toBe(409);
    const body = await res.json();
    expect(body.error).toContain("quota exceeded");
    expect(body.quota).toMatchObject({ current: 2, limit: 2 });
    // No new worker written
    expect(await countActiveWorkers(TEST_CHILD_ORG)).toBe(2);
  });

  test("max_workers=2 on child, 1 approved → deploy allowed, count rises to 2", async () => {
    await seedOrg(TEST_CHILD_ORG, "Quota Child", TEST_ROOT_ORG, 2);
    await seedWorker(TEST_CHILD_ORG, "approved", "qa1");
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(LEGACY_BODY(TEST_CHILD_ORG)),
    });
    expect(res.status).toBe(202);
    expect(await countActiveWorkers(TEST_CHILD_ORG)).toBe(2);
  });

  test("deactivated / rejected / draining workers do NOT count toward quota", async () => {
    await seedOrg(TEST_CHILD_ORG, "Quota Child", TEST_ROOT_ORG, 1);
    await seedWorker(TEST_CHILD_ORG, "deactivated", "dz1");
    await seedWorker(TEST_CHILD_ORG, "rejected", "dz2");
    await seedWorker(TEST_CHILD_ORG, "draining", "dz3");
    expect(await countActiveWorkers(TEST_CHILD_ORG)).toBe(0);

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(LEGACY_BODY(TEST_CHILD_ORG)),
    });
    expect(res.status).toBe(202);
  });

  test("parent max_workers caps child subtree (inheritance)", async () => {
    // Root has max_workers=1, child has none. Child has 1 approved worker.
    // Deploying to child must hit root's limit (subtree count).
    await seedOrg(TEST_ROOT_ORG, "Quota Root", null, 1);
    await seedOrg(TEST_CHILD_ORG, "Quota Child", TEST_ROOT_ORG, null);
    await seedWorker(TEST_CHILD_ORG, "approved", "inh1");

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(LEGACY_BODY(TEST_CHILD_ORG)),
    });
    expect(res.status).toBe(409);
    const body = await res.json();
    expect(body.quota.limit).toBe(1);
    expect(body.quota.current).toBe(1);
    expect(body.quota.limiting_org_id).toBe(TEST_ROOT_ORG);
    expect(body.error).toContain("limit set on ancestor");
  });

  test("max_workers=0 explicitly blocks all deploys", async () => {
    await seedOrg(TEST_CHILD_ORG, "Quota Child", TEST_ROOT_ORG, 0);
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(LEGACY_BODY(TEST_CHILD_ORG)),
    });
    expect(res.status).toBe(409);
    expect((await res.json()).quota.limit).toBe(0);
  });
});
