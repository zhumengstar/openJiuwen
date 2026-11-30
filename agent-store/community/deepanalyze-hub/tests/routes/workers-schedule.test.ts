// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/workers-schedule.test.ts
//
// Cross-host scheduling: POST /api/v1/workers/deploy with
// host_server_id="auto" ranks eligible hosts by remaining capacity
// (free GPUs > free port blocks > memory headroom) and allocates on the
// first candidate that still has a free port block.
//
// Seeding: two hosts with disjoint narrow port ranges (one block each) so
// exhaustion / skip behavior is trivial to force. GPU capacity comes from
// host_gpu_status rows (migration 042). deployWorkerStack is fire-and-forget
// with fake SSH keys — async errors in logs are expected; the route has
// already returned 202 with the chosen host.
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createWorkerRoutes } from "../../src/server/routes/workers";
import { encryptString } from "../../src/core/crypto";

const TEST_USER_ID = "test-sched-super-admin";
const TEST_ORG_ID = "test-sched-org";
const HOST_A = "test-sched-host-a";
const HOST_B = "test-sched-host-b";

const FAKE_KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-route-test-only\n-----END OPENSSH PRIVATE KEY-----\n";

interface SeedHostOpts {
  id: string;
  hostname: string;
  portStart: number;
  portEnd: number;
  probeOk?: boolean | null; // null = never probed (column NULL)
  gpuCount?: number;
}

async function seedHost(opts: SeedHostOpts): Promise<void> {
  const pool = getPool();
  const encryptedKey = encryptString(FAKE_KEY);
  await pool.query(
    `INSERT INTO host_servers (
       id, hostname, ssh_target_host, ssh_target_port, ssh_user,
       ssh_key_encrypted, port_range_start, port_range_end, port_block_size,
       gpu_count, last_probe_ok, status
     )
     VALUES ($1, $2, '127.0.0.1', 22, 'root', $3, $4, $5, 10, $6, $7, 'active')
     ON CONFLICT (id) DO UPDATE SET
       ssh_key_encrypted = EXCLUDED.ssh_key_encrypted,
       port_range_start  = EXCLUDED.port_range_start,
       port_range_end    = EXCLUDED.port_range_end,
       gpu_count         = EXCLUDED.gpu_count,
       last_probe_ok     = EXCLUDED.last_probe_ok,
       status            = EXCLUDED.status`,
    [opts.id, opts.hostname, encryptedKey, opts.portStart, opts.portEnd, opts.gpuCount ?? 0, opts.probeOk ?? null],
  );
}

/** Seed n GPU cards with the given classification on a host. */
async function seedGpus(hostId: string, free: number, busy: number): Promise<void> {
  const pool = getPool();
  await pool.query(`DELETE FROM host_gpu_status WHERE host_id = $1`, [hostId]);
  for (let i = 0; i < free; i++) {
    await pool.query(
      `INSERT INTO host_gpu_status (host_id, device_id, gpu_uuid, model, total_memory_mb, used_memory_mb, classified_as)
       VALUES ($1, $2, $3, 'Test GPU', 24576, 1024, 'free')`,
      [hostId, i, `uuid-${hostId}-free-${i}`],
    );
  }
  for (let i = 0; i < busy; i++) {
    await pool.query(
      `INSERT INTO host_gpu_status (host_id, device_id, gpu_uuid, model, total_memory_mb, used_memory_mb, classified_as)
       VALUES ($1, $2, $3, 'Test GPU', 24576, 24000, 'da')`,
      [hostId, 100 + i, `uuid-${hostId}-busy-${i}`],
    );
  }
}

/** Occupy the single port block on a host with an active worker row. */
async function exhaustHost(hostId: string, basePort: number): Promise<void> {
  const pool = getPool();
  const id = `wkr_sched_${hostId}_${Date.now().toString(36)}`;
  await pool.query(
    `INSERT INTO workers (id, name, hostname, endpoint, version, capabilities,
                          worker_token, status, protocol_version, applied_at,
                          organization_id, current_image_tag, host_id, host_port)
     VALUES ($1, $2, '127.0.0.1', 'http://127.0.0.1:21000', 'sched-test', '{}'::jsonb,
             $3, 'approved', 2, NOW(), $4, 'deepanalyze/test:sched', $5, $6)`,
    [id, `sched-occupier-${hostId}`, `wkt_sched_${hostId}`, TEST_ORG_ID, hostId, basePort],
  );
}

async function cleanupFixture(): Promise<void> {
  const pool = getPool();
  const hosts = [HOST_A, HOST_B];
  await pool.query(
    `DELETE FROM deploy_jobs WHERE worker_id IN (
       SELECT id FROM workers WHERE host_id = ANY($1::text[]) OR organization_id = $2
     )`,
    [hosts, TEST_ORG_ID],
  );
  await pool.query(
    `DELETE FROM workers WHERE host_id = ANY($1::text[]) OR organization_id = $2`,
    [hosts, TEST_ORG_ID],
  );
  await pool.query(
    `DELETE FROM join_tokens WHERE organization_id = $1 OR created_by = $2`,
    [TEST_ORG_ID, TEST_USER_ID],
  );
  await pool.query(`DELETE FROM host_gpu_status WHERE host_id = ANY($1::text[])`, [hosts]);
  await pool.query(`DELETE FROM host_servers WHERE id = ANY($1::text[])`, [hosts]);
  await pool.query(`DELETE FROM users WHERE id = $1`, [TEST_USER_ID]);
  await pool.query(`DELETE FROM organizations WHERE id = $1`, [TEST_ORG_ID]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/workers", createWorkerRoutes());
  return app;
}

function deployBody(extra: Record<string, unknown> = {}) {
  return {
    organization_id: TEST_ORG_ID,
    host_server_id: "auto",
    image_tag: "deepanalyze/test:sched",
    ...extra,
  };
}

describe("POST /api/v1/workers/deploy — host_server_id='auto' scheduling", () => {
  beforeEach(async () => {
    await cleanupFixture();
    const pool = getPool();
    await pool.query(
      `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
       VALUES ($1, 'Sched Org', 'test_sched_org', NULL, 0, $1, 'root', '{}'::jsonb)
       ON CONFLICT (id) DO NOTHING`,
      [TEST_ORG_ID],
    );
    await pool.query(
      `INSERT INTO users (id, username, display_name, is_super_admin, status)
       VALUES ($1, 'sched-admin', 'Sched Admin', true, 'active')
       ON CONFLICT (id) DO NOTHING`,
      [TEST_USER_ID],
    );
  });
  afterEach(async () => {
    await cleanupFixture();
  });

  test("picks the host with more free GPUs", async () => {
    await seedHost({ id: HOST_A, hostname: "sched-a", portStart: 30100, portEnd: 30109 });
    await seedHost({ id: HOST_B, hostname: "sched-b", portStart: 30200, portEnd: 30209 });
    await seedGpus(HOST_A, 2, 1);
    await seedGpus(HOST_B, 0, 2);

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(deployBody()),
    });
    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.host_server_id).toBe(HOST_A);
    expect(body.host_port).toBe(30100);
  });

  test("skips probe-failed hosts", async () => {
    await seedHost({ id: HOST_A, hostname: "sched-a", portStart: 30100, portEnd: 30109, probeOk: false, gpuCount: 8 });
    await seedHost({ id: HOST_B, hostname: "sched-b", portStart: 30200, portEnd: 30209, probeOk: null, gpuCount: 1 });

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(deployBody()),
    });
    expect(res.status).toBe(202);
    expect((await res.json()).host_server_id).toBe(HOST_B);
  });

  test("skips exhausted hosts and falls through to the next candidate", async () => {
    await seedHost({ id: HOST_A, hostname: "sched-a", portStart: 30100, portEnd: 30109, gpuCount: 8 });
    await seedHost({ id: HOST_B, hostname: "sched-b", portStart: 30200, portEnd: 30209, gpuCount: 1 });
    await seedGpus(HOST_A, 4, 0); // A ranks first...
    await exhaustHost(HOST_A, 30100); // ...but its only block is taken

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(deployBody()),
    });
    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.host_server_id).toBe(HOST_B);
    expect(body.host_port).toBe(30200);
  });

  test("unprobed host falls back to static gpu_count for ranking", async () => {
    // A: never probed (no gpu_status rows) but static gpu_count=4
    // B: probed with 2 free cards — loses to A's static claim of 4.
    await seedHost({ id: HOST_A, hostname: "sched-a", portStart: 30100, portEnd: 30109, gpuCount: 4 });
    await seedHost({ id: HOST_B, hostname: "sched-b", portStart: 30200, portEnd: 30209, gpuCount: 2 });
    await seedGpus(HOST_B, 2, 0);

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(deployBody()),
    });
    expect(res.status).toBe(202);
    expect((await res.json()).host_server_id).toBe(HOST_A);
  });

  test("no eligible host at all → 409 with diagnostic reason", async () => {
    await seedHost({ id: HOST_A, hostname: "sched-a", portStart: 30100, portEnd: 30109, probeOk: false });
    await seedHost({ id: HOST_B, hostname: "sched-b", portStart: 30200, portEnd: 30209 });
    await exhaustHost(HOST_B, 30200);

    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(deployBody()),
    });
    expect(res.status).toBe(409);
    const body = await res.json();
    expect(body.error).toContain("no eligible host_server");
    expect(body.error).toContain(HOST_A); // probe failed
    expect(body.error).toContain(HOST_B); // exhausted
  });

  test("auto + dry_run previews the scheduled host without writing a worker", async () => {
    await seedHost({ id: HOST_A, hostname: "sched-a", portStart: 30100, portEnd: 30109, gpuCount: 2 });
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();
    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify(deployBody({ dry_run: true })),
    });
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.status).toBe("preview");
    expect(body.summary.host_server_id).toBe(HOST_A);
    expect(body.summary.host_port).toBe(30100);

    const pool = getPool();
    const { rows } = await pool.query<{ count: number }>(
      `SELECT COUNT(*)::int AS count FROM workers WHERE organization_id = $1`,
      [TEST_ORG_ID],
    );
    expect(rows[0].count).toBe(0);
  });
});
