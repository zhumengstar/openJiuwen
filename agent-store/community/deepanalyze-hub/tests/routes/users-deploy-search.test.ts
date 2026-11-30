// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/users-deploy-search.test.ts
//
// Spec P2 Task 4 — GET /api/v1/users/deploy-search integration tests
//
// 4 cases:
//   1. super_admin 搜索返回用户列表 + org 信息
//   2. 空 query 返回 400
//   3. q 长度 < 2 返回 400（避免全表扫描）
//   4. org_admin 只能搜本 org 子树用户
//
// Pattern: inline seed + issueTokenPair(userId) — matches workers-cross-org.test.ts.
// Real Hono app + real Postgres. We mount the actual createUserRoutes()
// (with real jwtAuth) and exercise the full auth chain.
//
// NOTE: issueTokenPair is synchronous; we don't await it (matching the
// workers-cross-org.test.ts convention).
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createUserRoutes } from "../../src/server/routes/users";

// Test identities
const SUPER_ADMIN_USER_ID = "usr_test_deploy_search_super";
const ORG_ADMIN_USER_ID = "usr_test_deploy_search_org";
const ORG_ADMIN_ORG_ID = "org_deploy_search_tree";

// Searchable user seeded for the super_admin query
const SEARCH_USER_ID = "usr_test_deploy_search_target";
const SEARCH_USER_ORG_ID = "org_deploy_search_target_tree";

/**
 * Seed:
 *   - super_admin user (no org binding)
 *   - org_admin user + their org (tree A)
 *   - target user in a separate org tree (tree B) — searchable by super_admin
 *     but NOT by org_admin (different tree path → subtree filter excludes it)
 */
async function seedFixtures(): Promise<void> {
  const pool = getPool();

  // super_admin
  await pool.query(
    `INSERT INTO users (id, username, display_name, is_super_admin, status)
     VALUES ($1, 'deploy_search_super', 'Deploy Search Super', true, 'active')
     ON CONFLICT (id) DO UPDATE SET
       is_super_admin = EXCLUDED.is_super_admin,
       status         = EXCLUDED.status`,
    [SUPER_ADMIN_USER_ID],
  );

  // Tree A — org_admin's org
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Deploy Search Org Tree', 'deploy_search_tree', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [ORG_ADMIN_ORG_ID],
  );

  // org_admin user — belongs to tree A
  await pool.query(
    `INSERT INTO users (id, username, display_name, organization_id, is_org_admin, is_super_admin, status)
     VALUES ($1, 'deploy_search_org', 'Deploy Search Org Admin', $2, true, false, 'active')
     ON CONFLICT (id) DO UPDATE SET
       organization_id = EXCLUDED.organization_id,
       is_org_admin    = EXCLUDED.is_org_admin,
       is_super_admin  = EXCLUDED.is_super_admin,
       status          = EXCLUDED.status`,
    [ORG_ADMIN_USER_ID, ORG_ADMIN_ORG_ID],
  );
  await pool.query(
    `INSERT INTO user_roles (user_id, role_id) VALUES ($1, 'role_org_admin')
     ON CONFLICT DO NOTHING`,
    [ORG_ADMIN_USER_ID],
  );

  // Tree B — searchable target user's org (different root path → not in tree A subtree)
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Deploy Search Target Tree', 'deploy_search_target', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [SEARCH_USER_ORG_ID],
  );

  // Target user — display_name matches "ad" (prefix of "admin-like")
  await pool.query(
    `INSERT INTO users (id, username, display_name, email, organization_id, status)
     VALUES ($1, 'deploy_search_target', 'admin-like target', 'target@deploy-search.test', $2, 'active')
     ON CONFLICT (id) DO UPDATE SET
       display_name    = EXCLUDED.display_name,
       email           = EXCLUDED.email,
       organization_id = EXCLUDED.organization_id,
       status          = EXCLUDED.status`,
    [SEARCH_USER_ID, SEARCH_USER_ORG_ID],
  );
}

async function cleanupFixtures(): Promise<void> {
  const pool = getPool();
  await pool.query(`DELETE FROM user_roles WHERE user_id = $1`, [ORG_ADMIN_USER_ID]);
  await pool.query(
    `DELETE FROM users WHERE id IN ($1, $2, $3)`,
    [SUPER_ADMIN_USER_ID, ORG_ADMIN_USER_ID, SEARCH_USER_ID],
  );
  await pool.query(
    `DELETE FROM organizations WHERE id IN ($1, $2)`,
    [ORG_ADMIN_ORG_ID, SEARCH_USER_ORG_ID],
  );
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/users", createUserRoutes());
  return app;
}

describe("GET /api/v1/users/deploy-search", () => {
  beforeEach(async () => {
    await cleanupFixtures();
    await seedFixtures();
  });
  afterEach(async () => {
    await cleanupFixtures();
  });

  // ─── 1. super_admin 搜索返回用户列表 + org 信息 ───────────────────────
  test("super_admin 搜索返回用户列表 + org 信息", async () => {
    const { access_token } = issueTokenPair(SUPER_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request(
      "/api/v1/users/deploy-search?q=admin",
      {
        headers: { Authorization: `Bearer ${access_token}` },
      },
    );

    expect(res.status).toBe(200);
    const body = await res.json();
    expect(Array.isArray(body.users)).toBe(true);
    // The seeded target user has display_name 'admin-like target' — should match
    const target = body.users.find(
      (u: { id: string }) => u.id === SEARCH_USER_ID,
    );
    expect(target).toBeDefined();
    expect(target.id).toBeDefined();
    expect(target.display_name).toBeDefined();
    expect(target.username).toBeDefined();
    expect(target.org_id).toBeDefined();
    expect(typeof target.org_path).toBe("string");
  });

  // ─── 2. 空 query 返回 400 ──────────────────────────────────────────────
  test("空 query 返回 400", async () => {
    const { access_token } = issueTokenPair(SUPER_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/users/deploy-search", {
      headers: { Authorization: `Bearer ${access_token}` },
    });

    expect(res.status).toBe(400);
  });

  // ─── 3. q 长度 < 2 返回 400（避免全表扫描）────────────────────────────
  test("q 长度 < 2 返回 400（避免全表扫描）", async () => {
    const { access_token } = issueTokenPair(SUPER_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/users/deploy-search?q=a", {
      headers: { Authorization: `Bearer ${access_token}` },
    });

    expect(res.status).toBe(400);
  });

  // ─── 4. org_admin 只能搜本 org 子树用户 ───────────────────────────────
  test("org_admin 只能搜本 org 子树用户", async () => {
    const { access_token } = issueTokenPair(ORG_ADMIN_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/users/deploy-search?q=admin", {
      headers: { Authorization: `Bearer ${access_token}` },
    });

    expect(res.status).toBe(200);
    const body = await res.json();
    expect(Array.isArray(body.users)).toBe(true);
    // The target user is in a different tree (tree B), so it must NOT appear
    // in org_admin's subtree-scoped search.
    const target = body.users.find(
      (u: { id: string }) => u.id === SEARCH_USER_ID,
    );
    expect(target).toBeUndefined();
    // Every returned user must have org_path defined ( subtree JOIN guarantees this)
    body.users.forEach((u: { org_path: string }) => {
      expect(u.org_path).toBeDefined();
    });
  });
});
