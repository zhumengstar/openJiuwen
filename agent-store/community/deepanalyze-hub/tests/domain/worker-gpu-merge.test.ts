// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/domain/worker-gpu-merge.test.ts
//
// T5: applyHeartbeatGpuUsage domain test
// Covers: success path, external conflict, other-worker conflict, missing device, empty, mixed
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { applyHeartbeatGpuUsage } from "../../src/domain/worker-gpu-merge.js";
import type { GpuUsageEntry } from "../../src/domain/worker-heartbeat.js";
import {
  seedWorker,
  cleanupWorker,
  seedHostGpuStatus,
  cleanupHostGpuStatus,
} from "../helpers/seed.js";

describe("applyHeartbeatGpuUsage", () => {
  let workerId: string;
  const hostId = "host_probe_test";

  beforeEach(async () => {
    workerId = await seedWorker({ hostId, id: "wkr_merge_1" });
    // Ensure wkr_other exists for FK constraint on host_gpu_status.da_worker_id
    await seedWorker({ id: "wkr_other", hostname: "host-other-worker" });
    // Probe pre-seeded: device 0 is wkr_merge_1's da slot; device 1 is external; device 2 is another worker's da
    await cleanupHostGpuStatus(hostId);
    await seedHostGpuStatus(hostId, [
      { deviceId: 0, classified: "da", daWorkerId: "wkr_merge_1", daModule: null },
      { deviceId: 1, classified: "external", daWorkerId: null, daModule: null },
      { deviceId: 2, classified: "da", daWorkerId: "wkr_other", daModule: null },
    ]);
  });
  afterEach(async () => {
    await cleanupHostGpuStatus(hostId);
    await cleanupWorker(workerId);
    await cleanupWorker("wkr_other");
  });

  test("device 0 success — fills da_module", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 0, module: "embedding", endpointUrl: "http://x", memoryUsedMb: 2048 },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(1);
    expect(r.conflicts).toEqual([]);
    const { rows } = await query<{ da_module: string }>(
      `SELECT da_module FROM host_gpu_status WHERE host_id=$1 AND device_id=0`,
      [hostId],
    );
    expect(rows[0].da_module).toBe("embedding");
  });

  test("device 1 (external) -> conflict reason=not_classified_as_da", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 1, module: "embedding", endpointUrl: "http://x" },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(0);
    expect(r.conflicts[0]).toEqual({ deviceId: 1, reason: "not_classified_as_da" });
  });

  test("device 2 (other worker) -> conflict reason=owned_by_other_worker", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 2, module: "embedding", endpointUrl: "http://x" },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(0);
    expect(r.conflicts[0]).toEqual({ deviceId: 2, reason: "owned_by_other_worker" });
  });

  test("device 99 does not exist -> conflict", async () => {
    const gpu: GpuUsageEntry[] = [{ deviceId: 99, module: "x", endpointUrl: "http://x" }];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(0);
    expect(r.conflicts.length).toBe(1);
    expect(r.conflicts[0].reason).toBe("not_classified_as_da");
  });

  test("empty array safely returns 0/0", async () => {
    const r = await applyHeartbeatGpuUsage(workerId, hostId, []);
    expect(r.updated).toBe(0);
    expect(r.conflicts).toEqual([]);
  });

  test("mixed: 1 success + 2 conflicts", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 0, module: "embedding", endpointUrl: "http://x" },
      { deviceId: 1, module: "asr", endpointUrl: "http://y" },
      { deviceId: 2, module: "ocr", endpointUrl: "http://z" },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(1);
    expect(r.conflicts.length).toBe(2);
  });
});
