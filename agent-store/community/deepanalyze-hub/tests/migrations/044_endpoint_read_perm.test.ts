// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeAll } from "bun:test";
import { up } from "../../src/store/migrations/044_endpoint_read_perm";
import { query } from "../../src/store/pg.js";

describe("migration 044 endpoint:read permission", () => {
  beforeAll(async () => {
    await up(query);
  });

  test("权限 endpoint:read 已注册", async () => {
    const { rows } = await query<{ code: string }>(
      `SELECT code FROM permissions WHERE code = 'endpoint:read'`,
    );
    expect(rows.length).toBe(1);
  });

  test("3 个角色都授予了 endpoint:read", async () => {
    const { rows } = await query<{ role_id: string }>(`
      SELECT r.id AS role_id
      FROM role_permissions rp
      JOIN roles r ON r.id = rp.role_id
      JOIN permissions p ON p.id = rp.permission_id
      WHERE p.code = 'endpoint:read'
      ORDER BY r.id
    `);
    const ids = rows.map((r) => r.role_id);
    expect(ids).toContain("role_super_admin");
    expect(ids).toContain("role_org_admin");
    expect(ids).toContain("role_user");
  });
});
