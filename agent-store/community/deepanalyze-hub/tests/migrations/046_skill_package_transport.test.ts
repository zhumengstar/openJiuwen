// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeAll } from "bun:test";
import { up } from "../../src/store/migrations/046_skill_package_transport";
import { query } from "../../src/store/pg.js";

describe("migration 046 skill package transport", () => {
  beforeAll(async () => {
    await up(query);
  });

  test("marketplace_skills 增加 package_tar_gz(TEXT) / package_file_count(INT) 列", async () => {
    const { rows } = await query<{ column_name: string; data_type: string }>(
      `SELECT column_name, data_type FROM information_schema.columns
       WHERE table_name = 'marketplace_skills'
         AND column_name IN ('package_tar_gz', 'package_file_count')`,
    );
    const byName = new Map(rows.map((r) => [r.column_name, r.data_type]));
    expect(byName.get("package_tar_gz")).toBe("text");
    expect(byName.get("package_file_count")).toBe("integer");
  });

  test("幂等：重复 up 不报错", async () => {
    await up(query);
  });
});
