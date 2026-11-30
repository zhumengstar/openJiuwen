// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Bun test tier markers.
 *
 * Usage:
 *   import { slow, e2e, describe, expect } from "../helpers/tiers";
 *   describe("my slow suite", () => {
 *     slow("pulls docker image", async () => { ... });
 *   });
 *
 * Run modes:
 *   - bun test                      → fast tier (default; skips slow/e2e)
 *   - RUN_SLOW=1 bun test           → fast + slow
 *   - RUN_E2E_TIER=1 bun test       → fast + e2e
 *   - RUN_SLOW=1 RUN_E2E_TIER=1 bun test → all tiers
 */

import { test as baseTest, describe, expect } from "bun:test";

// Internal flags (exported with __ prefix for test access only)
export const __slowEnabled = process.env.RUN_SLOW === "1";
export const __e2eEnabled = process.env.RUN_E2E_TIER === "1";

/**
 * `slow` is `test` when RUN_SLOW=1, otherwise `test.skip`.
 * Use for tests that pull Docker images or hit slow external services.
 */
export const slow = __slowEnabled ? baseTest : baseTest.skip;

/**
 * `e2e` is `test` when RUN_E2E_TIER=1, otherwise `test.skip`.
 * Use for Playwright-style integration tests run under bun (rare).
 */
export const e2e = __e2eEnabled ? baseTest : baseTest.skip;

// Re-export for convenience
export { describe, expect };
