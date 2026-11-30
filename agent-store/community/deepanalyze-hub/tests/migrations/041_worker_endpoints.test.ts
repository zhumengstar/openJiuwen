// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeAll } from "bun:test";
import { up } from "../../src/store/migrations/041_worker_endpoints";
import { query } from "../../src/store/pg.js";

describe("migration 041 worker_endpoints", () => {
  beforeAll(async () => {
    await up(query);
  });

  test("表已创建且 schema 正确", async () => {
    const { rows } = await query<{
      column_name: string; data_type: string; is_nullable: string;
    }>(`
      SELECT column_name, data_type, is_nullable
      FROM information_schema.columns
      WHERE table_name = 'worker_endpoints'
      ORDER BY ordinal_position
    `);
    const cols = Object.fromEntries(rows.map(r => [r.column_name, r]));
    expect(cols.id).toBeDefined();
    expect(cols.worker_id.data_type).toBe("text");
    expect(cols.worker_id.is_nullable).toBe("NO");
    expect(cols.module.is_nullable).toBe("NO");
    expect(cols.endpoint_url.is_nullable).toBe("NO");
    expect(cols.health_status.is_nullable).toBe("NO");
    expect(cols.health_status.data_type).toBe("text");
    expect(cols.last_heartbeat.is_nullable).toBe("NO");
  });

  test("(worker_id, module) 唯一索引存在", async () => {
    const { rows } = await query<{ indexname: string }>(`
      SELECT indexname FROM pg_indexes
      WHERE tablename = 'worker_endpoints' AND indexname = 'idx_worker_endpoints_worker_module'
    `);
    expect(rows.length).toBe(1);
  });

  test("module CHECK 约束含 7 个枚举值", async () => {
    const { rows } = await query<{ consrc: string }>(`
      SELECT pg_get_constraintdef(oid) AS consrc
      FROM pg_constraint WHERE conrelid = 'worker_endpoints'::regclass AND contype = 'c'
        AND conname = 'worker_endpoints_module_check'
    `);
    expect(rows[0].consrc).toContain("embedding");
    expect(rows[0].consrc).toContain("asr");
    expect(rows[0].consrc).toContain("ocr");
    expect(rows[0].consrc).toContain("mineru");
    expect(rows[0].consrc).toContain("docling");
    expect(rows[0].consrc).toContain("vlm");
    expect(rows[0].consrc).toContain("other");
  });
});
