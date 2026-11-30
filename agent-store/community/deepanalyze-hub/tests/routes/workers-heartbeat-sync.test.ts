// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/workers-heartbeat-sync.test.ts
//
// P3 Task 6: Heartbeat route integration with syncWorkerEndpoints +
// applyHeartbeatGpuUsage side-effects.
//
// 3 cases:
//   1. Heartbeat with gpu_usage + local_endpoints → endpoint written +
//      host_gpu_status updated
//   2. Heartbeat without new fields (old DA) → no error, endpoints table empty
//   3. syncWorkerEndpoints throws (CHECK constraint violation) → does not
//      block main recordHeartbeat (still returns 200)
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import {
  callHeartbeat,
  seedAuthedWorker,
  cleanupAuthedWorker,
} from "../helpers/heartbeat-harness.js";

describe("POST /api/v1/workers/heartbeat sync side-effects", () => {
  let ctx: { workerId: string; token: string; hostId: string };

  beforeEach(async () => {
    ctx = await seedAuthedWorker();
  });
  afterEach(async () => {
    await cleanupAuthedWorker(ctx);
  });

  test("心跳带 gpu_usage + local_endpoints → 端点写入 + host_gpu_status 更新", async () => {
    // Seed host_gpu_status so applyHeartbeatGpuUsage can match device 0
    await query(
      `INSERT INTO host_gpu_status (host_id, device_id, classified_as, da_worker_id, da_module)
       VALUES ($1, 0, 'da', $2, NULL)`,
      [ctx.hostId, ctx.workerId],
    );

    const res = await callHeartbeat(ctx.token, {
      status: "idle",
      gpu_usage: [
        {
          device_id: 0,
          module: "embedding",
          endpoint_url: "http://x",
          memory_used_mb: 2048,
        },
      ],
      local_endpoints: [
        {
          module: "embedding",
          endpoint_url: "http://x",
          is_local_gpu: true,
        },
      ],
    });
    expect(res.status).toBe(200);

    const eps = await query(`SELECT module FROM worker_endpoints WHERE worker_id = $1`, [
      ctx.workerId,
    ]);
    expect(eps.rows.length).toBe(1);

    const gpu = await query<{ da_module: string }>(
      `SELECT da_module FROM host_gpu_status WHERE host_id = $1 AND device_id = 0`,
      [ctx.hostId],
    );
    expect(gpu.rows[0].da_module).toBe("embedding");
  });

  test("心跳不带新字段（老 DA）→ 主流程不报错，端点表不变", async () => {
    const res = await callHeartbeat(ctx.token, { status: "idle" });
    expect(res.status).toBe(200);
    const eps = await query(`SELECT 1 FROM worker_endpoints WHERE worker_id = $1`, [
      ctx.workerId,
    ]);
    expect(eps.rows.length).toBe(0);
  });

  test("syncWorkerEndpoints 抛错不阻塞 recordHeartbeat", async () => {
    // Trigger a DB error via CHECK constraint violation: the worker_endpoints
    // table has CHECK (module IN ('embedding','asr','ocr','mineru','docling','vlm','other')).
    // An invalid module name causes syncWorkerEndpoints to throw inside the INSERT,
    // which the try/catch in the handler should swallow — heartbeat still returns 200.
    //
    // NOTE: The original brief suggested a 10,000-char URL to trigger a TEXT column
    // overflow, but PostgreSQL TEXT columns have no length limit. Using the CHECK
    // constraint is a more reliable failure trigger.
    const res = await callHeartbeat(ctx.token, {
      status: "idle",
      local_endpoints: [
        {
          module: "invalid_module_name",
          endpoint_url: "http://x",
          is_local_gpu: true,
        },
      ],
    });
    // Main heartbeat must succeed — recordHeartbeat is independent of sync
    expect(res.status).toBe(200);

    // Verify the worker_endpoints table was NOT populated (the insert failed)
    const eps = await query(
      `SELECT 1 FROM worker_endpoints WHERE worker_id = $1`,
      [ctx.workerId],
    );
    expect(eps.rows.length).toBe(0);
  });
});
