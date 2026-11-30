// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeAll, afterAll } from "bun:test";
import { up } from "../../src/store/migrations/043_host_probe_snapshots";
import { query } from "../../src/store/pg";

describe("migration 043 host_probe_snapshots", () => {
  beforeAll(async () => {
    // Seed parent row for FK constraint (host_probe_snapshots.host_id → host_servers.id)
    await query(`
      INSERT INTO host_servers (id, hostname, ssh_target_host)
      VALUES ('hs_test1', 'test-host-043', '127.0.0.1')
      ON CONFLICT (id) DO NOTHING
    `);
  });

  afterAll(async () => {
    // Deleting parent cascades to host_probe_snapshots rows
    await query(`DELETE FROM host_servers WHERE id = $1`, ["hs_test1"]);
  });

  test("创建表并接受 payload JSONB 及度量字段", async () => {
    await up(query);

    const { rows } = await query(
      `
      INSERT INTO host_probe_snapshots (
        host_id, ok, payload, cpu_cores, mem_total_mb, mem_used_mb, disk_total_gb, disk_used_gb
      ) VALUES ($1, $2, $3::jsonb, $4, $5, $6, $7, $8) RETURNING id
    `,
      ["hs_test1", true, JSON.stringify({ gpus: 4 }), 64, 256000, 10240, 2000, 800],
    );
    expect(Number(rows[0].id)).toBeGreaterThan(0);

    // 验证 NOT NULL 约束：ok 列拒绝 NULL
    await expect(
      query(
        `INSERT INTO host_probe_snapshots (host_id, ok, payload) VALUES ($1, NULL, '{}'::jsonb)`,
        ["hs_test1"],
      ),
    ).rejects.toThrow();

    // 验证 FK 约束：不存在的 host_id 应报错
    await expect(
      query(
        `INSERT INTO host_probe_snapshots (host_id, ok, payload) VALUES ($1, TRUE, '{}'::jsonb)`,
        ["nonexistent_host_xyz"],
      ),
    ).rejects.toThrow();
  });
});
