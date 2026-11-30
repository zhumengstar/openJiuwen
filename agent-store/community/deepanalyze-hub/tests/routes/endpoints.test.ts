// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/routes/endpoints.test.ts
//
// P3 Task 7: GET /api/v1/endpoints endpoint catalog query route.
//
// 7 test cases:
//   1. No params → all endpoints (up to limit)
//   2. module=embedding filter
//   3. host_id filter
//   4. exclude_worker_id filter
//   5. health=healthy filter
//   6. limit cap
//   7. No-permission user → 403

import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import {
  callApi,
  seedAuthedUser,
  cleanupAuthedUser,
} from "../helpers/api-harness.js";
import { seedWorker, cleanupWorker, cleanupHostGpuStatus } from "../helpers/seed.js";

describe("GET /api/v1/endpoints", () => {
  let authedUser: { token: string; userId: string };
  let workerIdA: string;
  let workerIdB: string;

  beforeEach(async () => {
    authedUser = await seedAuthedUser({ role: "user" });
    workerIdA = await seedWorker({ hostId: "host_a" });
    workerIdB = await seedWorker({ hostId: "host_b" });
    await query(
      `INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status)
       VALUES
         ('ep_a_emb', $1, 'host_a', 'embedding', 'http://a:21010', 'http://a:21010/health', true, 'healthy'),
         ('ep_a_asr', $1, 'host_a', 'asr',       'http://a:21020', NULL,                  true, 'unknown'),
         ('ep_b_emb', $2, 'host_b', 'embedding', 'http://b:21010', 'http://b:21010/health', true, 'unhealthy')`,
      [workerIdA, workerIdB],
    );
  });

  afterEach(async () => {
    await cleanupWorker(workerIdA);
    await cleanupWorker(workerIdB);
    await cleanupHostGpuStatus("host_a");
    await cleanupHostGpuStatus("host_b");
    await query(`DELETE FROM host_servers WHERE id IN ('host_a', 'host_b')`);
    await cleanupAuthedUser(authedUser);
  });

  test("无参数返回全部（最多 limit）", async () => {
    const res = await callApi("GET", "/api/v1/endpoints", authedUser.token);
    expect(res.status).toBe(200);
    const body = res.body as { endpoints: unknown[] };
    expect(body.endpoints.length).toBe(3);
  });

  test("module=embedding 过滤", async () => {
    const res = await callApi(
      "GET",
      "/api/v1/endpoints?module=embedding",
      authedUser.token,
    );
    expect(res.status).toBe(200);
    const body = res.body as { endpoints: { module: string }[] };
    expect(body.endpoints.length).toBe(2);
    expect(body.endpoints.every((e) => e.module === "embedding")).toBe(true);
  });

  test("host_id 过滤", async () => {
    const res = await callApi(
      "GET",
      "/api/v1/endpoints?host_id=host_b",
      authedUser.token,
    );
    expect(res.status).toBe(200);
    const body = res.body as { endpoints: { endpointUrl: string }[] };
    expect(body.endpoints.length).toBe(1);
    expect(body.endpoints[0].endpointUrl).toBe("http://b:21010");
  });

  test("exclude_worker_id 过滤", async () => {
    const res = await callApi(
      "GET",
      `/api/v1/endpoints?exclude_worker_id=${workerIdA}`,
      authedUser.token,
    );
    expect(res.status).toBe(200);
    const body = res.body as { endpoints: { workerId: string }[] };
    expect(body.endpoints.length).toBe(1);
    expect(body.endpoints[0].workerId).toBe(workerIdB);
  });

  test("health=healthy 过滤", async () => {
    const res = await callApi(
      "GET",
      "/api/v1/endpoints?health=healthy",
      authedUser.token,
    );
    expect(res.status).toBe(200);
    const body = res.body as { endpoints: { healthStatus: string }[] };
    expect(body.endpoints.length).toBe(1);
    expect(body.endpoints[0].healthStatus).toBe("healthy");
  });

  test("limit 上限生效", async () => {
    const res = await callApi(
      "GET",
      "/api/v1/endpoints?limit=1",
      authedUser.token,
    );
    expect(res.status).toBe(200);
    const body = res.body as { endpoints: unknown[] };
    expect(body.endpoints.length).toBe(1);
  });

  test("无权限用户访问 → 403", async () => {
    const other = await seedAuthedUser({ role: "user", permissions: [] });
    const res = await callApi("GET", "/api/v1/endpoints", other.token);
    expect(res.status).toBe(403);
    await cleanupAuthedUser(other);
  });
});
