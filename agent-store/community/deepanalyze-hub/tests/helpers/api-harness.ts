// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/helpers/api-harness.ts
//
// Shared test harness for authenticated HTTP API tests.
//
// Pattern (matches test-app.ts / heartbeat-harness.ts):
//   1. Seed user row in DB (users table)
//   2. Assign role via user_roles table (grants permissions via role_permissions)
//   3. Issue JWT via issueTokenPair(userId)
//   4. Mount createEndpointRoutes() at /api/v1/endpoints
//   5. app.request(path, { headers: { Authorization: Bearer ... } })
//
// For the "no permissions" test case: seed a user with role "user" then DELETE
// FROM user_roles — the JWT is valid (jwtAuth passes) but the user has zero
// permissions, so requirePermission("endpoint:read") fails → 403.

import { Hono } from "hono";
import { randomUUID } from "node:crypto";
import { getPool } from "../../src/store/pg.js";
import { issueTokenPair } from "../../src/domain/auth.js";
import { createEndpointRoutes } from "../../src/server/routes/endpoints.js";

// ── Seed / cleanup ─────────────────────────────────────────────────────────

type Role = "super_admin" | "org_admin" | "user";

export interface SeedAuthedUserOptions {
  role: Role;
  /**
   * If [] (empty array) is given, the user's role assignment is removed after
   * seeding, leaving them with NO permissions at all. This is the cleanest
   * way to test 403 paths: jwtAuth succeeds (valid JWT) but requirePermission
   * fails (no permission row).
   */
  permissions?: string[];
}

export interface AuthedUser {
  token: string; // JWT access token
  userId: string;
}

export async function seedAuthedUser(opts: SeedAuthedUserOptions): Promise<AuthedUser> {
  const pool = getPool();
  const userId = `usr_test_ep_${randomUUID().slice(0, 12)}`;
  const roleId =
    opts.role === "super_admin"
      ? "role_super_admin"
      : opts.role === "org_admin"
        ? "role_org_admin"
        : "role_user";

  // Seed organization (needed for non-super-admin users due to FK)
  const orgId = `org_test_ep_${randomUUID().slice(0, 8)}`;
  if (opts.role !== "super_admin") {
    await pool.query(
      `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
       VALUES ($1, 'Test Org EP', $2, NULL, 0, $1, 'root', '{}'::jsonb)
       ON CONFLICT (id) DO NOTHING`,
      [orgId, orgId],
    );
  }

  // Seed user row
  if (opts.role === "super_admin") {
    await pool.query(
      `INSERT INTO users (id, username, display_name, is_super_admin, status)
       VALUES ($1, $2, 'Test Super EP', true, 'active')`,
      [userId, `un_${userId}`],
    );
  } else {
    await pool.query(
      `INSERT INTO users (id, username, display_name, organization_id, is_org_admin, status)
       VALUES ($1, $2, 'Test User EP', $3, $4, 'active')`,
      [
        userId,
        `un_${userId}`,
        orgId,
        opts.role === "org_admin",
      ],
    );
  }

  // Assign role
  await pool.query(
    `INSERT INTO user_roles (user_id, role_id) VALUES ($1, $2)
     ON CONFLICT DO NOTHING`,
    [userId, roleId],
  );

  // If permissions:[] was given, remove ALL role grants so the user has zero
  // permissions. jwtAuth still succeeds (valid JWT, user is active), but
  // requirePermission() will fail because the user has no permission rows.
  if (opts.permissions && opts.permissions.length === 0) {
    await pool.query(`DELETE FROM user_roles WHERE user_id = $1`, [userId]);
  }

  const { access_token } = await issueTokenPair(userId);
  return { token: access_token, userId };
}

export async function cleanupAuthedUser(user: AuthedUser): Promise<void> {
  const pool = getPool();
  await pool.query(`DELETE FROM user_roles WHERE user_id = $1`, [user.userId]);
  await pool.query(`DELETE FROM users WHERE id = $1`, [user.userId]);
}

// ── API caller ─────────────────────────────────────────────────────────────

export interface CallApiResult {
  status: number;
  body: unknown;
}

/**
 * Call the endpoints API with an auth token.
 * Builds a fresh Hono app per call (simpler for tests, no shared state).
 */
export async function callApi(
  method: string,
  path: string,
  token: string,
  body?: unknown,
): Promise<CallApiResult> {
  const app = new Hono();
  app.route("/api/v1/endpoints", createEndpointRoutes());

  const res = await app.request(path, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });

  const jsonBody = await res.json();
  return { status: res.status, body: jsonBody };
}
