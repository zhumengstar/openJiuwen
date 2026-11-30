// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/routes/host-servers-probe.test.ts
//
// Tests for the pre-registration probe endpoints:
//   POST /api/v1/host-servers/probe       — inline credentials
//   POST /api/v1/host-servers/:id/probe   — stored credentials
//
// These tests focus on validation, auth, and error handling — the actual
// SSH probe logic is covered by services/host-probe.test.ts (which uses
// a stub SshExecutor). Here we don't have a real SSH target, so we only
// verify the endpoint correctly rejects bad input and reports SSH failure.

import { describe, test, expect, beforeEach } from "bun:test";
import { Hono } from "hono";
import { randomUUID } from "node:crypto";
import { createHostServerRoutes } from "../../src/server/routes/host-servers";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";

/**
 * Self-contained test setup.
 *
 * We don't use tests/helpers/test-app.ts because it uses a fixed user ID
 * ('usr_test_host_servers_super'). Instead, we generate a unique user ID per
 * test file invocation — same pattern as tests/helpers/api-harness.ts — so
 * concurrent or repeated full-suite runs can't collide on the user row.
 *
 * NOTE on full-suite runs: bun's `mock.module` cannot be restored. Any test
 * file that mocks src/store/pg leaks the fake module into every later file
 * (observed as 401s here). tests/domain/worker-join-token.test.ts was
 * rewritten against the real DB for exactly this reason — if route tests
 * start 401-ing in full-suite runs again, look for a new mock.module leak.
 */
async function setupAuthedApp(): Promise<{
  app: Hono;
  accessToken: string;
  userId: string;
}> {
  const app = new Hono();
  app.route("/api/v1/host-servers", createHostServerRoutes());

  const userId = `usr_test_probe_${randomUUID().slice(0, 12)}`;
  const pool = getPool();
  await pool.query(
    `INSERT INTO users (id, username, display_name, is_super_admin, status)
     VALUES ($1, $2, 'Probe Test', true, 'active')`,
    [userId, `probe_${userId}`],
  );

  const { access_token } = await issueTokenPair(userId);
  return { app, accessToken: access_token, userId };
}

describe("POST /api/v1/host-servers/probe (inline credentials)", () => {
  let app: Hono;
  let accessToken: string;

  beforeEach(async () => {
    const ctx = await setupAuthedApp();
    app = ctx.app;
    accessToken = ctx.accessToken;
  });

  test("rejects missing ssh_target_host", async () => {
    const r = await app.request("/api/v1/host-servers/probe", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        ssh_user: "root",
        ssh_private_key_pem: "-----BEGIN OPENSSH PRIVATE KEY-----\nfake\n-----END OPENSSH PRIVATE KEY-----\n",
      }),
    });
    expect(r.status).toBe(400);
    const body = await r.json();
    expect(body.error).toMatch(/validation/i);
  });

  test("rejects empty body", async () => {
    const r = await app.request("/api/v1/host-servers/probe", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: "{}",
    });
    expect(r.status).toBe(400);
  });

  test("rejects non-loopback without PEM key", async () => {
    const r = await app.request("/api/v1/host-servers/probe", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        ssh_target_host: "10.0.99.99",
        ssh_user: "root",
        // no ssh_private_key_pem
      }),
    });
    // 200 with ssh_ok=false — endpoint returns test result, not error
    expect(r.status).toBe(200);
    const body = await r.json();
    expect(body.ssh_ok).toBe(false);
    expect(body.ssh_error).toMatch(/ssh_private_key_pem/i);
  });

  test("reports SSH failure for unreachable host", async () => {
    // Use a port that should refuse connections quickly
    const r = await app.request("/api/v1/host-servers/probe", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        ssh_target_host: "127.0.0.1",
        ssh_target_port: 1, // privileged port, no SSH there
        ssh_user: "root",
        ssh_private_key_pem: "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key\n-----END OPENSSH PRIVATE KEY-----\n",
      }),
    });
    expect(r.status).toBe(200);
    const body = await r.json();
    expect(body.ssh_ok).toBe(false);
    expect(body.ssh_error).toMatch(/SSH connection failed/i);
  });

  test("rejects unknown fields (strict schema)", async () => {
    const r = await app.request("/api/v1/host-servers/probe", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        ssh_target_host: "127.0.0.1",
        ssh_user: "root",
        ssh_private_key_pem: "fake",
        unexpected_field: true,
      }),
    });
    expect(r.status).toBe(400);
  });

  test("requires auth", async () => {
    const r = await app.request("/api/v1/host-servers/probe", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ssh_target_host: "127.0.0.1" }),
    });
    expect(r.status).toBe(401);
  });
});

describe("POST /api/v1/host-servers/:id/probe (stored credentials)", () => {
  let app: Hono;
  let accessToken: string;

  beforeEach(async () => {
    const ctx = await setupAuthedApp();
    app = ctx.app;
    accessToken = ctx.accessToken;
  });

  test("returns 404 for non-existent host", async () => {
    const r = await app.request("/api/v1/host-servers/nonexistent-id/probe", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${accessToken}`,
      },
    });
    expect(r.status).toBe(404);
  });

  test("reports SSH failure for host with fake key", async () => {
    // Create a host with fake SSH key
    const createRes = await app.request("/api/v1/host-servers", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        hostname: `hs-probe-test-${Date.now()}`,
        ssh_target_host: "127.0.0.1",
        ssh_target_port: 1,
        ssh_user: "root",
        ssh_private_key_pem:
          "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-probe-test\n-----END OPENSSH PRIVATE KEY-----\n",
      }),
    });
    expect(createRes.status).toBe(201);
    const created = await createRes.json();

    try {
      const r = await app.request(`/api/v1/host-servers/${created.id}/probe`, {
        method: "POST",
        headers: { Authorization: `Bearer ${accessToken}` },
      });
      expect(r.status).toBe(200);
      const body = await r.json();
      expect(body.ssh_ok).toBe(false);
      expect(body.ssh_error).toMatch(/SSH connection failed/i);
    } finally {
      // Cleanup
      await app.request(`/api/v1/host-servers/${created.id}`, {
        method: "DELETE",
        headers: { Authorization: `Bearer ${accessToken}` },
      });
    }
  });

  test("requires auth", async () => {
    const r = await app.request("/api/v1/host-servers/some-id/probe", {
      method: "POST",
    });
    expect(r.status).toBe(401);
  });
});
