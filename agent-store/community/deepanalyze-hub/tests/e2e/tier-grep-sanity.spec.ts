// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Sanity spec verifying the grep-based tier filter in playwright.config.ts.
 *
 * Three test cases — one per tier — exercise the filter:
 *   - "@fast"      → always runs (no exclusion tag)
 *   - "@slow"      → runs only when RUN_SLOW=1
 *   - "@e2e-tier"  → runs only when RUN_E2E_TIER=1
 *
 * Verification (see task-2-brief.md §4-5):
 *   - Default:            expect 1 pass, 2 skipped
 *   - RUN_SLOW=1:         expect 2 pass, 1 skipped
 *   - RUN_E2E_TIER=1:     expect 2 pass (@fast + @e2e-tier), 1 skipped
 *   - Both env vars set:  expect 3 pass
 *
 * NOTE: This spec uses no fixtures and needs no backend. To run it
 * without the Hub backend (global-setup would otherwise fail), either
 * ensure backend is up on :22000, or pass `--list` to verify the grep
 * filter selection without execution:
 *
 *   bunx playwright test --list tests/e2e/tier-grep-sanity.spec.ts
 */

import { test, expect } from "@playwright/test";

test("fast-tier sanity @fast", async () => {
  // Always runs (no exclusion tag). Pure arithmetic — no page, no backend.
  expect(1 + 1).toBe(2);
});

test("slow sanity @slow", async () => {
  // Runs only when RUN_SLOW=1.
  expect(2 + 2).toBe(4);
});

test("e2e-tier sanity @e2e-tier", async () => {
  // Runs only when RUN_E2E_TIER=1.
  expect(3 + 3).toBe(6);
});
