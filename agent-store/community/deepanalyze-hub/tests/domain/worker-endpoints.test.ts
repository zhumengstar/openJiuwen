// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/domain/worker-endpoints.test.ts
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { syncWorkerEndpoints, getWorkerHostId } from "../../src/domain/worker-endpoints.js";
import type { GpuUsageEntry, LocalEndpointEntry } from "../../src/domain/worker-heartbeat.js";
import { seedWorker, cleanupWorker } from "../helpers/seed.js";

describe("syncWorkerEndpoints", () => {
  let workerId: string;
  beforeEach(async () => {
    workerId = await seedWorker({ hostId: "host_test_1" });
  });
  afterEach(async () => { await cleanupWorker(workerId); });

  test("首次上报 2 个端点 → UPSERT 2 行", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 0, module: "embedding", endpointUrl: "http://10.0.0.1:21010", memoryUsedMb: 2048, modelName: "bge-m3" },
    ];
    const eps: LocalEndpointEntry[] = [
      { module: "embedding", endpointUrl: "http://10.0.0.1:21010", healthUrl: "http://10.0.0.1:21010/health", isLocalGpu: true },
      { module: "asr", endpointUrl: "http://10.0.0.1:21020", isLocalGpu: false, remoteApiFallback: "https://api.x.com" },
    ];
    const r = await syncWorkerEndpoints(workerId, "host_test_1", gpu, eps);
    expect(r.upserted).toBe(2);
    expect(r.deleted).toBe(0);

    const { rows } = await query(`SELECT module, endpoint_url, health_url, memory_used_mb FROM worker_endpoints WHERE worker_id = $1 ORDER BY module`, [workerId]);
    expect(rows.length).toBe(2);
    expect(rows[0].module).toBe("asr");
    expect(rows[1].memory_used_mb).toBe(2048);
  });

  test("第二次上报少一个模块 → DELETE 生效", async () => {
    const eps1: LocalEndpointEntry[] = [
      { module: "embedding", endpointUrl: "http://x", isLocalGpu: true },
      { module: "asr", endpointUrl: "http://y", isLocalGpu: true },
    ];
    await syncWorkerEndpoints(workerId, "host_test_1", [], eps1);

    const eps2: LocalEndpointEntry[] = [
      { module: "embedding", endpointUrl: "http://x", isLocalGpu: true },
    ];
    const r = await syncWorkerEndpoints(workerId, "host_test_1", [], eps2);
    expect(r.upserted).toBe(1);
    expect(r.deleted).toBe(1);

    const { rows } = await query(`SELECT module FROM worker_endpoints WHERE worker_id = $1`, [workerId]);
    expect(rows.length).toBe(1);
    expect(rows[0].module).toBe("embedding");
  });

  test("local_endpoints 为空数组 → 全清", async () => {
    await syncWorkerEndpoints(workerId, "host_test_1", [],
      [{ module: "embedding", endpointUrl: "http://x", isLocalGpu: true }]);
    const r = await syncWorkerEndpoints(workerId, "host_test_1", [], []);
    expect(r.deleted).toBe(1);
    const { rows } = await query(`SELECT 1 FROM worker_endpoints WHERE worker_id = $1`, [workerId]);
    expect(rows.length).toBe(0);
  });

  test("UPSERT 同 module 同 worker 重复不报错", async () => {
    const eps: LocalEndpointEntry[] = [{ module: "embedding", endpointUrl: "http://x", isLocalGpu: true }];
    await syncWorkerEndpoints(workerId, "host_test_1", [], eps);
    const r = await syncWorkerEndpoints(workerId, "host_test_1", [], eps);
    expect(r.upserted).toBe(1);
  });
});

describe("getWorkerHostId", () => {
  test("存在 host_id 返回", async () => {
    const wid = await seedWorker({ hostId: "host_test_1" });
    try {
      expect(await getWorkerHostId(wid)).toBe("host_test_1");
    } finally { await cleanupWorker(wid); }
  });

  test("worker 不存在返回 null", async () => {
    expect(await getWorkerHostId("wkr_nonexistent")).toBeNull();
  });
});
