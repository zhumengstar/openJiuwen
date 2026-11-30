// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect } from "bun:test";
import { getOrgPath } from "../../src/domain/organization";

describe("getOrgPath", () => {
  test("存在的 org 返回 path", async () => {
    // fixture: 已 seed 的 root org (migration 004 seeds id='root', path='root')
    const path = await getOrgPath("root");
    expect(path).toBe("root");
  });

  test("不存在的 org 返回 null", async () => {
    const path = await getOrgPath("org-nonexistent-xxx");
    expect(path).toBeNull();
  });
});
