// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/workers-cross-org.test.ts
//
// Spec P2 Task 3 + Task 10 — 跨 org 部署越权防护 integration tests
//
// 4 cases:
//   1. org_admin (org A) deploys to org B → requireOrgMember 403
//   2. super_admin deploys to any org → not blocked by requireOrgMember
//      (may fail with 400 for missing fields, but NOT 403 from cross-org check)
//   3. org_admin approves worker in foreign org → requireOrgMemberByWorker 403
//   4. super_admin approves worker in any org → not blocked by requireOrgMemberByWorker
//
// Pattern: inline seed + issueTokenPair(userId) — matches workers-deploy.test.ts.
// Real Hono app + real Postgres. We seed two organizations in different trees
// (different root paths) so getOrgPath returns non-overlapping paths.
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createWorkerRoutes } from "../../src/server/routes/workers";

// Test identities
const ORG_ADMIN_USER_ID = "usr_test_cross_org_admin";
const ORG_ADMIN_ORG_ID = "org_cross_admin_tree"; // org_admin's org (tree A root)
const FOREIGN_ORG_ID = "org_cross_foreign_tree"; // target org in a different tree
const SUPER_ADMIN_USER_ID = "usr_test_cross_super";

const TEST_HOST_ID = "test-cross-org-host";
const FOREIGN_WORKER_ID = "wkr_cross_org_foreign"; // worker in foreign org

/**
 * Seed org_admin user + their org (tree A) + a foreign org (tree B)
 * + a host_server for deploy requests.
 *
 * Org tree layout (each root has a distinct path → getOrgPath returns
 * non-overlapping values):
 *   org_cross_admin_tree   path = "org_cross_admin_tree"
 *   org_cross_foreign_tree path = "org_cross_foreign_tree"
 *
 * The org_admin belongs to org_cross_admin_tree, so deploying to
 * org_cross_foreign_tree must trigger requireOrgMember 403.
 */
async function seedFixtures(): Promise<void> {
  const pool = getPool();

  // Tree A — org_admin's org
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Cross Org Admin Tree', 'cross_admin_tree', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [ORG_ADMIN_ORG_ID],
  );

  // Tree B — foreign org (different root path)
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Cross Org Foreign Tree', 'cross_foreign_tree', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [FOREIGN_ORG_ID],
  );

  // org_admin user — belongs to tree A
  await pool.query(
    `INSERT INTO users (id, username, display_name, organization_id, is_org_admin, is_super_admin, status)
     VALUES ($1, 'test_cross_org_admin', 'Cross Org Admin', $2, true, false, 'active')
     ON CONFLICT (id) DO UPDATE SET
       organization_id = EXCLUDED.organization_id,
       is_org_admin    = EXCLUDED.is_org_admin,
       is_super_admin  = EXCLUDED.is_super_admin,
       status          = EXCLUDED.status`,
    [ORG_ADMIN_USER_ID, ORG_ADMIN_ORG_ID],
  );
  // Assign org_admin role (has worker:deploy via migration 037)
  await pool.query(
    `INSERT INTO user_roles (user_id, role_id) VALUES ($1, 'role_org_admin')
     ON CONFLICT DO NOTHING`,
    [ORG_ADMIN_USER_ID],
  );

  // super_admin user — no org binding (is_super_admin = true bypasses requireOrgMember)
  await pool.query(
    `INSERT INTO users (id, username, display_name, is_super_admin, status)
     VALUES ($1, 'test_cross_super', 'Cross Super', true, 'active')
     ON CONFLICT (id) DO UPDATE SET
       is_super_admin = EXCLUDED.is_super_admin,
       status         = EXCLUDED.status`,
    [SUPER_ADMIN_USER_ID],
  );

  // Host server for deploy tests (encrypted fake key)
  const { encryptString } = await import("../../src/core/crypto");
  const encryptedKey = encryptString(
    "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-cross-org-test-only\n-----END OPENSSH PRIVATE KEY-----\n",
  );
  await pool.query(
    `INSERT INTO host_servers (
       id, hostname, ssh_target_host, ssh_target_port, ssh_user,
       ssh_key_encrypted, port_range_start, port_range_end, port_block_size,
       status
     )
     VALUES ($1, 'cross-org-host', '127.0.0.1', 22, 'root', $2, 31000, 31009, 10, 'active')
     ON CONFLICT (id) DO UPDATE SET
       ssh_key_encrypted = EXCLUDED.ssh_key_encrypted,
       status            = EXCLUDED.status`,
    [TEST_HOST_ID, encryptedKey],
  );

  // Foreign worker — belongs to foreign org B, in pending status for approve tests
  await pool.query(
    `INSERT INTO workers (id, name, hostname, endpoint, version, capabilities,
                          worker_token, status, protocol_version, applied_at,
                          organization_id)
     VALUES ($1, 'Foreign Worker', 'foreign-host', '', '', '{}'::jsonb,
             'wkt_cross_org_foreign', 'pending', 2, NOW(), $2)
     ON CONFLICT (id) DO UPDATE SET
       organization_id = EXCLUDED.organization_id,
       status          = EXCLUDED.status`,
    [FOREIGN_WORKER_ID, FOREIGN_ORG_ID],
  );
}

async function cleanupFixtures(): Promise<void> {
  const pool = getPool();
  // Clean worker events + workers created in either org (including the foreign worker)
  await pool.query(`DELETE FROM worker_connection_events WHERE worker_id = $1`, [FOREIGN_WORKER_ID]);
  await pool.query(`DELETE FROM deploy_jobs WHERE worker_id IN (SELECT id FROM workers WHERE organization_id = $1)`, [FOREIGN_ORG_ID]);
  await pool.query(`DELETE FROM workers WHERE organization_id IN ($1, $2)`, [ORG_ADMIN_ORG_ID, FOREIGN_ORG_ID]);
  await pool.query(`DELETE FROM workers WHERE id = $1`, [FOREIGN_WORKER_ID]);
  await pool.query(`DELETE FROM join_tokens WHERE organization_id IN ($1, $2)`, [ORG_ADMIN_ORG_ID, FOREIGN_ORG_ID]);
  await pool.query(`DELETE FROM host_servers WHERE id = $1`, [TEST_HOST_ID]);
  await pool.query(`DELETE FROM user_roles WHERE user_id = $1`, [ORG_ADMIN_USER_ID]);
  await pool.query(`DELETE FROM users WHERE id IN ($1, $2)`, [ORG_ADMIN_USER_ID, SUPER_ADMIN_USER_ID]);
  await pool.query(`DELETE FROM organizations WHERE id IN ($1, $2)`, [ORG_ADMIN_ORG_ID, FOREIGN_ORG_ID]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/workers", createWorkerRoutes());
  return app;
}

describe("跨 org 部署越权防护 (requireOrgMember on worker write routes)", () => {
  beforeEach(async () => {
    await cleanupFixtures();
    await seedFixtures();
  });
  afterEach(async () => {
    await cleanupFixtures();
  });

  // ─── 1. org_admin deploys to a foreign org tree → 403 ──────────────────
  test("org_admin 用别的 org_id deploy → 403 跨组织拒绝", async () => {
    const { access_token } = issueTokenPair(ORG_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${access_token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        organization_id: FOREIGN_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
      }),
    });

    expect(res.status).toBe(403);
    const body = await res.json();
    expect(body.error).toContain("跨组织");
  });

  // ─── 2. super_admin deploys to any org → not blocked by requireOrgMember ─
  //
  // super_admin bypasses requireOrgMember entirely. The request may fail
  // with other status codes (400, 202, etc.) but never 403 from cross-org.
  test("super_admin 用任意 org_id deploy → 不被 requireOrgMember 拒绝", async () => {
    const { access_token } = issueTokenPair(SUPER_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${access_token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        organization_id: FOREIGN_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
      }),
    });

    // Must not be 403 — super_admin bypasses requireOrgMember.
    // It should be 202 (deploying) since all required fields are present.
    expect(res.status).not.toBe(403);
  });

  // ─── 3. org_admin approves worker in foreign org → 403 (requireOrgMemberByWorker) ─
  //
  // Before the Task 10 fix, the /:id/approve route used requireOrgMember which
  // could not extract the target org from the worker ID path param, silently
  // passing through. Now requireOrgMemberByWorker resolves the worker's org
  // from the DB and runs the same-tree check.
  test("org_admin 用别的 org 的 worker id approve → 403 跨组织拒绝 (requireOrgMemberByWorker)", async () => {
    const { access_token } = issueTokenPair(ORG_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request(`/api/v1/workers/${FOREIGN_WORKER_ID}/approve`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${access_token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({}),
    });

    expect(res.status).toBe(403);
    const body = await res.json();
    expect(body.error).toContain("跨组织");
  });

  // ─── 4. super_admin approves worker in foreign org → bypass requireOrgMemberByWorker ─
  test("super_admin 用任意 worker id approve → 不被 requireOrgMemberByWorker 拒绝", async () => {
    const { access_token } = issueTokenPair(SUPER_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request(`/api/v1/workers/${FOREIGN_WORKER_ID}/approve`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${access_token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({}),
    });

    // Must not be 403 — super_admin bypasses requireOrgMemberByWorker.
    // The worker is pending so the approve will succeed (200).
    expect(res.status).not.toBe(403);
  });
});
