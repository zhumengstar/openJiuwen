// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeAll, afterAll } from "bun:test";
import { up } from "../../src/store/migrations/042_host_gpu_status";
import { query } from "../../src/store/pg";

describe("migration 042 host_gpu_status", () => {
  beforeAll(async () => {
    // Seed parent row for FK constraint (host_gpu_status.host_id → host_servers.id)
    await query(`
      INSERT INTO host_servers (id, hostname, ssh_target_host)
      VALUES ('hs_test1', 'test-host-042', '127.0.0.1')
      ON CONFLICT (id) DO NOTHING
    `);
  });

  afterAll(async () => {
    // Deleting parent cascades to host_gpu_status rows
    await query(`DELETE FROM host_servers WHERE id = $1`, ["hs_test1"]);
  });

  test("创建表并支持 UPSERT", async () => {
    await up(query);
    // INSERT 一行验证 schema 接受所有字段
    await query(`
      INSERT INTO host_gpu_status (
        host_id, device_id, gpu_uuid, model,
        total_memory_mb, used_memory_mb, classified_as,
        da_worker_id, da_module, processes
      ) VALUES ($1, $2, $3, $4, $5, $6, $7, NULL, NULL, '[]'::jsonb)
    `, ["hs_test1", 0, "GPU-uuid-1", "A100", 40960, 0, "free"]);

    const { rows } = await query(
      "SELECT classified_as FROM host_gpu_status WHERE host_id=$1 AND device_id=$2",
      ["hs_test1", 0],
    );
    expect(rows[0].classified_as).toBe("free");

    // CHECK 约束验证：非法 classified_as 应该报错
    await expect(
      query("INSERT INTO host_gpu_status (host_id, device_id, classified_as) VALUES ($1, $2, $3)",
        ["hs_test1", 1, "invalid"]),
    ).rejects.toThrow();
  });
});
