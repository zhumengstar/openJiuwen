// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/routes/host-servers-gpu-summary.test.ts
//
// Spec P2 Task 5 — GET /api/v1/host-servers/:id/gpu-summary integration tests
//
// Aggregates host_gpu_status rows (created by P1 Migration 042) into
// { total, free, da_used, external_used } — consumed by DeployWorkerModal
// host-server dropdown to display GPU availability.
//
// Pattern: createHubTestApp({ role: "super_admin" }) → accessToken,
// matches host-servers.test.ts convention.
import { describe, test, expect, beforeAll, afterAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";
import { getPool } from "../../src/store/pg";

describe("GET /api/v1/host-servers/:id/gpu-summary", () => {
  let app: { request: (path: string, init?: RequestInit) => Promise<Response> };
  let accessToken: string;
  let hostId: string | null = null;

  beforeAll(async () => {
    const hub = await createHubTestApp({ role: "super_admin" });
    app = hub.app;
    accessToken = hub.accessToken;

    // Seed a real host_server so gpu-summary route has a target.
    // Without this, an unknown host_id would produce 404 — which the
    // original brief's `if (r.status === 404) return;` pattern would
    // mask, making the test a no-op instead of a RED failure.
    const pool = getPool();
    const id = "hs_gpu_summary_test";
    await pool.query(
      `INSERT INTO host_servers (id, hostname, ssh_target_host)
       VALUES ($1, 'gpu-summary-test-host', '10.0.0.123')
       ON CONFLICT (id) DO NOTHING`,
      [id],
    );
    hostId = id;
  });

  afterAll(async () => {
    if (hostId) {
      const pool = getPool();
      await pool.query(`DELETE FROM host_gpu_status WHERE host_id = $1`, [hostId]);
      await pool.query(`DELETE FROM host_servers WHERE id = $1`, [hostId]);
    }
  });

  test("返回 4 个分类计数（全 0，因为无 probe 数据）", async () => {
    // Defensive: if host seeding failed for some reason, skip rather than fail.
    if (hostId === null) return;

    const res = await app.request(
      `/api/v1/host-servers/${hostId}/gpu-summary`,
      {
        headers: { Authorization: `Bearer ${accessToken}` },
      },
    );

    // Route should exist and return 200 for a valid host.
    // (Brief's original `if (404) return;` is intentionally removed here
    //  because we seed a real host — a 404 would now indicate the route
    //  itself is missing, which is exactly what RED should catch.)
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body).toHaveProperty("total");
    expect(body).toHaveProperty("free");
    expect(body).toHaveProperty("da_used");
    expect(body).toHaveProperty("external_used");
    // With no host_gpu_status rows, all counters should be 0.
    expect(body.total).toBe(0);
    expect(body.free).toBe(0);
    expect(body.da_used).toBe(0);
    expect(body.external_used).toBe(0);
  });
});
