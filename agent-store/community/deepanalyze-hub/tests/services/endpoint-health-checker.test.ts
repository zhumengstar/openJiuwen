// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeEach, afterEach, mock } from "bun:test";
import { query } from "../../src/store/pg.js";
import { checkEndpointsHealth } from "../../src/services/endpoint-health-checker.js";
import { seedWorker, cleanupWorker } from "../helpers/seed.js";

// mock globalThis.fetch
const fetchMock = mock((_url: string | URL, _init?: unknown) =>
  Promise.resolve(new Response("ok", { status: 200 })),
);
globalThis.fetch = fetchMock as unknown as typeof fetch;

describe("checkEndpointsHealth", () => {
  let workerId: string;

  beforeEach(async () => {
    workerId = await seedWorker({ hostId: "host_x" });
    await query(`DELETE FROM worker_endpoints`);
  });

  afterEach(async () => {
    fetchMock.mockClear();
    await cleanupWorker(workerId);
  });

  test("fetch 200 → healthy", async () => {
    await query(
      `
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status, last_checked)
      VALUES ('e1', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown', now() - interval '10 minutes')
    `,
      [workerId],
    );
    fetchMock.mockReturnValueOnce(
      Promise.resolve(new Response("ok", { status: 200 })),
    );
    const r = await checkEndpointsHealth();
    expect(r.healthy).toBe(1);
    const { rows } = await query(
      `SELECT health_status FROM worker_endpoints WHERE id='e1'`,
    );
    expect(rows[0].health_status).toBe("healthy");
  });

  test("fetch 500 → unhealthy", async () => {
    await query(
      `
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status)
      VALUES ('e2', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown')
    `,
      [workerId],
    );
    fetchMock.mockReturnValueOnce(
      Promise.resolve(new Response("err", { status: 500 })),
    );
    const r = await checkEndpointsHealth();
    expect(r.unhealthy).toBe(1);
  });

  test("fetch 超时 → unhealthy", async () => {
    await query(
      `
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status)
      VALUES ('e3', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown')
    `,
      [workerId],
    );
    fetchMock.mockImplementationOnce(() => Promise.reject(new Error("timeout")));
    const r = await checkEndpointsHealth();
    expect(r.unhealthy).toBe(1);
  });

  test("last_heartbeat 超 1 小时 → DELETE", async () => {
    await query(
      `
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status, last_heartbeat)
      VALUES ('e4', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown', now() - interval '2 hours')
    `,
      [workerId],
    );
    // 这条无 health_url 不触发 fetch；但 last_heartbeat 过期应被清
    const r = await checkEndpointsHealth();
    expect(r.deleted).toBe(1);
    const { rows } = await query(
      `SELECT 1 FROM worker_endpoints WHERE id='e4'`,
    );
    expect(rows.length).toBe(0);
  });

  test("health_url NULL 不 fetch，跳过", async () => {
    await query(
      `
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, is_local_gpu, health_status)
      VALUES ('e5', $1, 'host_x', 'embedding', 'http://x', true, 'unknown')
    `,
      [workerId],
    );
    const r = await checkEndpointsHealth();
    expect(r.checked).toBe(0);
    expect(fetchMock).toHaveBeenCalledTimes(0);
  });
});
