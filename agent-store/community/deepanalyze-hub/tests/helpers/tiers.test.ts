// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { test, expect, describe } from "bun:test";
import { slow, e2e, __slowEnabled, __e2eEnabled } from "./tiers";

// Note: env vars were read at module load time. Tests in this file
// verify the loaded state — to test the gate predicate under different
// env vars, run this file twice via:
//   bun test tests/helpers/tiers.test.ts                    (expect skip)
//   RUN_SLOW=1 bun test tests/helpers/tiers.test.ts         (expect run)

describe("tier markers (shape)", () => {
  test("slow and e2e are functions", () => {
    expect(typeof slow).toBe("function");
    expect(typeof e2e).toBe("function");
  });

  test("slowEnabled flag matches RUN_SLOW env", () => {
    expect(__slowEnabled).toBe(process.env.RUN_SLOW === "1");
  });

  test("e2eEnabled flag matches RUN_E2E_TIER env", () => {
    expect(__e2eEnabled).toBe(process.env.RUN_E2E_TIER === "1");
  });
});

// This test ALWAYS runs (it's a regular `test`, not `slow`/`e2e`).
// It serves as a baseline — at least 1 test must run regardless of tier env.
test("baseline always runs", () => {
  expect(true).toBe(true);
});
