// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Playwright tier markers for spec files.
 *
 * Usage:
 *   import { test, expect, tagSlow, tagE2E } from "../helpers/tiers";
 *   test(tagSlow("live B-mode smoke"), async ({ page }) => { ... });
 *   test(tagE2E("enterprise LDAP"), async ({ page }) => { ... });
 *
 * Run modes (see package.json scripts):
 *   - bun run test:e2e                   → fast e2e only (excludes @slow @e2e-tier)
 *   - RUN_SLOW=1 bun run test:e2e        → includes @slow specs
 *   - RUN_E2E_TIER=1 bun run test:e2e    → includes @e2e-tier specs
 *   - RUN_SLOW=1 RUN_E2E_TIER=1 bun run test:e2e  → all
 *
 * Implementation note: the "tag prefix" approach is preferred over
 * monkey-patching `test()`. The grep filter in playwright.config.ts
 * handles inclusion/exclusion based on RUN_SLOW / RUN_E2E_TIER env vars.
 */

import { test as base, expect } from "@playwright/test";

// Re-export the base test for convenience. Spec files import this and
// combine with the tag helpers below.
export { base as test, expect };

/**
 * Prefix `@slow` to a test title. Combined with grep filter, this tag
 * causes the test to be excluded by default and included when
 * RUN_SLOW=1 is set.
 *
 * @example
 *   test(tagSlow("pulls docker image"), async ({ page }) => { ... });
 *   // → title: "pulls docker image @slow"
 */
export function tagSlow(name: string): string {
  return `${name} @slow`;
}

/**
 * Prefix `@e2e-tier` to a test title. Excluded by default; included
 * when RUN_E2E_TIER=1 is set. Reserved for full-stack integration
 * specs (real backend + browser + seed data).
 *
 * @example
 *   test(tagE2E("enterprise LDAP login"), async ({ page }) => { ... });
 *   // → title: "enterprise LDAP login @e2e-tier"
 */
export function tagE2E(name: string): string {
  return `${name} @e2e-tier`;
}
