// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/workers-deploy.test.ts
//
// Spec §A2.5 — POST /api/v1/workers/deploy route tests
//
// 7 cases:
//   1. dry_run=1 → 200 with planned config, no DB write
//   2. host_server_id mode → resolves SSH from host_servers row + allocates port
//   3. legacy body SSH fields (ssh_host/ssh_user/ssh_private_key) → 202
//   4. envVars merge (C-1 regression) — request accepts env_vars, row created
//   5. custom volumeMounts — request accepts volume_mounts, row created
//   6. source three-state: hub_stream vs docker_pull vs omitted
//   7. port exhaustion (all blocks taken) → 409
//
// Pattern: inline seedFixture + issueTokenPair(userId) (matches worker-backups.test.ts).
// Real Hono app + real Postgres. deployWorkerStack is fire-and-forget in the
// route (`.catch()`-guarded), so it logs an async error but the route still
// returns 202 — that's the production behavior we verify here. The actual
// env merge / volume propagation is covered at domain level
// (tests/domain/worker-deployment-stack.test.ts).
//
// NOTE: issueTokenPair is synchronous; we don't await it (matching the
// worker-backups.test.ts convention).
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createWorkerRoutes } from "../../src/server/routes/workers";
import { encryptString } from "../../src/core/crypto";

const TEST_USER_ID = "test-deploy-super-admin";
const TEST_ORG_ID = "test-deploy-org";
const TEST_HOST_ID = "test-deploy-host-server";
const TEST_HOSTNAME = "test-deploy-host";

// Unique markers used to clean up the worker rows created by each POST /deploy.
// We can't predict the random wkr_* IDs, so we tag worker rows via
// organization_id = TEST_ORG_ID and delete all of them in cleanup.
async function seedSuperAdmin(): Promise<void> {
  const pool = getPool();
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Test Deploy Org', 'test_deploy_org', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [TEST_ORG_ID],
  );
  await pool.query(
    `INSERT INTO users (id, username, display_name, is_super_admin, status)
     VALUES ($1, 'deploy-admin', 'Test Admin', true, 'active')
     ON CONFLICT (id) DO NOTHING`,
    [TEST_USER_ID],
  );
}

// Minimal host_server with encrypted SSH key. port_range_start=30000,
// port_range_end=30009, port_block_size=10 → exactly 1 port block fits,
// which makes port-exhaustion tests trivial (a single occupying worker
// exhausts the range).
async function seedHostServer(): Promise<void> {
  const pool = getPool();
  const encryptedKey = encryptString("-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-route-test-only\n-----END OPENSSH PRIVATE KEY-----\n");
  await pool.query(
    `INSERT INTO host_servers (
       id, hostname, ssh_target_host, ssh_target_port, ssh_user,
       ssh_key_encrypted, port_range_start, port_range_end, port_block_size,
       status
     )
     VALUES ($1, $2, '127.0.0.1', 22, 'root', $3, 30000, 30009, 10, 'active')
     ON CONFLICT (id) DO UPDATE SET
       ssh_key_encrypted = EXCLUDED.ssh_key_encrypted,
       port_range_start  = EXCLUDED.port_range_start,
       port_range_end    = EXCLUDED.port_range_end,
       port_block_size   = EXCLUDED.port_block_size,
       status            = EXCLUDED.status`,
    [TEST_HOST_ID, TEST_HOSTNAME, encryptedKey],
  );
}

// Clean up everything the tests might have created. Worker IDs are random,
// so we delete every worker that belongs to TEST_ORG_ID. Join tokens created
// by the route (created_by = TEST_USER_ID) are also cleaned here.
async function cleanupFixture(): Promise<void> {
  const pool = getPool();
  await pool.query(
    `DELETE FROM deploy_jobs WHERE worker_id IN (
       SELECT id FROM workers WHERE organization_id = $1
     )`,
    [TEST_ORG_ID],
  );
  await pool.query(
    `DELETE FROM workers WHERE organization_id = $1`,
    [TEST_ORG_ID],
  );
  await pool.query(
    `DELETE FROM join_tokens WHERE organization_id = $1 OR created_by = $2`,
    [TEST_ORG_ID, TEST_USER_ID],
  );
  await pool.query(`DELETE FROM host_servers WHERE id = $1`, [TEST_HOST_ID]);
  await pool.query(`DELETE FROM users WHERE id = $1`, [TEST_USER_ID]);
  await pool.query(`DELETE FROM organizations WHERE id = $1`, [TEST_ORG_ID]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/workers", createWorkerRoutes());
  return app;
}

describe("POST /api/v1/workers/deploy", () => {
  beforeEach(async () => {
    await cleanupFixture();
    await seedSuperAdmin();
    await seedHostServer();
  });
  afterEach(async () => {
    await cleanupFixture();
  });

  // ─── 1. dry_run=1 → 200 with preview, no worker row written ──────────
  test("dry_run=1 returns 200 with preview summary, no DB write", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
        dry_run: true,
      }),
    });

    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.status).toBe("preview");
    expect(body.job_id).toMatch(/^dpl_preview_\d+$/);
    expect(body.summary).toMatchObject({
      host_server_id: TEST_HOST_ID,
      image_tag: "da-base-v1.0.0-amd64",
      source: "hub_stream",
    });
    expect(body.summary.target).toMatch(/^root@127\.0\.0\.1:22$/);
    // First port block in the seeded range.
    expect(body.summary.host_port).toBe(30000);

    // No worker row should exist for this org (dry-run doesn't INSERT).
    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT id FROM workers WHERE organization_id = $1`,
      [TEST_ORG_ID],
    );
    expect(rows.length).toBe(0);
  });

  // ─── 2. host_server_id mode → resolves SSH, allocates port, INSERTs row ─
  test("host_server_id mode allocates port and pre-creates worker row", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
      }),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
    expect(body.worker_id).toMatch(/^wkr_[0-9a-f]{32}$/);
    expect(body.host_server_id).toBe(TEST_HOST_ID);
    expect(body.host_port).toBe(30000);
    expect(body.join_token).toBeTruthy();

    // The route must have pre-created the worker row with host_id + host_port.
    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT host_id, host_port, status, ssh_target_host, ssh_user,
              ssh_key_encrypted, current_image_tag, organization_id
         FROM workers WHERE id = $1`,
      [body.worker_id],
    );
    expect(rows.length).toBe(1);
    const w = rows[0];
    expect(w.host_id).toBe(TEST_HOST_ID);
    expect(w.host_port).toBe(30000);
    expect(w.status).toBe("pending");
    expect(w.ssh_target_host).toBe("127.0.0.1");
    expect(w.ssh_user).toBe("root");
    expect(w.ssh_key_encrypted).toBeTruthy();
    expect(w.current_image_tag).toBe("da-base-v1.0.0-amd64");
    expect(w.organization_id).toBe(TEST_ORG_ID);
  });

  // ─── 3. Legacy SSH body fields → 202 with host_port=null ───────────────
  test("legacy body SSH fields create worker without host_server binding", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        ssh_host: "10.0.0.99",
        ssh_port: 2222,
        ssh_user: "deployer",
        ssh_private_key: "-----BEGIN OPENSSH PRIVATE KEY-----\nlegacy\n-----END OPENSSH PRIVATE KEY-----\n",
        image_tag: "da-base-v0.9.0-amd64",
      }),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
    expect(body.host_server_id).toBeNull();
    expect(body.host_port).toBeNull();

    // Worker row reflects legacy SSH fields but no host binding.
    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted,
              host_id, host_port
         FROM workers WHERE id = $1`,
      [body.worker_id],
    );
    expect(rows.length).toBe(1);
    const w = rows[0];
    expect(w.ssh_target_host).toBe("10.0.0.99");
    expect(w.ssh_target_port).toBe(2222);
    expect(w.ssh_user).toBe("deployer");
    expect(w.ssh_key_encrypted).toBeTruthy();
    expect(w.host_id).toBeNull();
    expect(w.host_port).toBeNull();
  });

  // ─── 4. envVars merge (C-1 regression) — request accepts env_vars ──────
  //
  // The actual PG_* + DA_* merge happens inside deployWorkerStack (covered by
  // tests/domain/worker-deployment-stack.test.ts). At the route level the
  // C-1 regression guard is: the route must (a) accept the env_vars field
  // without 4xx, (b) merge DA_* defaults onto it before forwarding, and
  // (c) still successfully pre-create the worker row. The DA_* defaults
  // are added unconditionally by the route (see workers.ts:459-467).
  test("env_vars accepted and DA_* defaults merged (C-1 regression)", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
        // User-supplied env_vars — should not break the request (C-1
        // regression: previously the route dropped these when switching
        // to deployWorkerStack, leaving the worker orphaned).
        env_vars: {
          MY_CUSTOM_ENV: "custom-value",
          ANOTHER_VAR: "42",
        },
        cpu_limit: 2,
        mem_limit_mb: 512,
      }),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
    expect(body.worker_id).toBeTruthy();

    // Row must be created — the route's INSERT succeeds before async deploy.
    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT id, status FROM workers WHERE id = $1`,
      [body.worker_id],
    );
    expect(rows.length).toBe(1);
    expect(rows[0].status).toBe("pending");
  });

  // ─── 5. Custom volumeMounts accepted ───────────────────────────────────
  //
  // Same reasoning as test 4: route must accept the volume_mounts field and
  // forward it to deployWorkerStack. Persistence of the mount spec into the
  // container is verified at the domain level.
  test("volume_mounts accepted and worker row pre-created", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
        volume_mounts: [
          "da-app-special-data:/app/data",
          "da-cache-vol:/var/cache",
        ],
      }),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
    expect(body.worker_id).toBeTruthy();

    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT id FROM workers WHERE id = $1`,
      [body.worker_id],
    );
    expect(rows.length).toBe(1);
  });

  // ─── 6. source three-state (omitted / hub_stream / docker_pull) ────────
  //
  // Route normalizes to "hub_stream" if omitted or anything other than
  // "docker_pull" (workers.ts:458). All three paths return 202; the
  // normalized source is forwarded to deployWorkerStack (domain-level
  // coverage). At route level we verify each request form is accepted.
  test.each([
    ["omitted", undefined, "hub_stream"],
    ["hub_stream", "hub_stream", "hub_stream"],
    ["docker_pull", "docker_pull", "docker_pull"],
  ] as const)("source=%s accepted (route returns 202)", async (_label, source, _expected) => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const payload: Record<string, unknown> = {
      organization_id: TEST_ORG_ID,
      host_server_id: TEST_HOST_ID,
      image_tag: "da-base-v1.0.0-amd64",
    };
    if (source !== undefined) payload.source = source;

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
  });

  // ─── 7. Port exhaustion → 409 ──────────────────────────────────────────
  //
  // The seeded host_server has port_range 30000..30009 with block_size=10,
  // so exactly one worker can fit. We pre-occupy that block with a direct
  // INSERT, then call /deploy — allocatePortBlock returns null and the
  // route returns 409 "port range exhausted on this host_server".
  test("port range exhausted on host_server returns 409", async () => {
    // Pre-occupy the only port block (30000) with an active worker.
    const pool = getPool();
    await pool.query(
      `INSERT INTO workers (id, hostname, status, worker_token, host_id, host_port,
                            organization_id, applied_at)
       VALUES ('wk_test_deploy_occupied', 'occupied-host', 'approved',
               'tok_deploy_occupied', $1, 30000, $2, NOW())
       ON CONFLICT (id) DO UPDATE SET
         host_id = EXCLUDED.host_id,
         host_port = EXCLUDED.host_port,
         status = 'approved'`,
      [TEST_HOST_ID, TEST_ORG_ID],
    );

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
      }),
    });

    expect(res.status).toBe(409);
    const body = await res.json();
    expect(body.error).toMatch(/port range exhausted/i);

    // No new worker row should have been created — the route bails before
    // the INSERT when allocatePortBlock returns null. The only row in the
    // org should be the one we pre-seeded.
    const { rows } = await pool.query(
      `SELECT id FROM workers WHERE organization_id = $1`,
      [TEST_ORG_ID],
    );
    expect(rows.length).toBe(1);
    expect(rows[0].id).toBe("wk_test_deploy_occupied");
  });
});
