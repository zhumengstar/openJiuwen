// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    testTimeout: 30000,
    // Frontend has its own vitest.config.ts (jsdom environment for React tests).
    // Exclude frontend dir from root discovery to avoid "window is not defined" failures.
    exclude: ["**/node_modules/**", "**/dist/**", "frontend/**"],
    // Guard against tests writing to the production DB (issue #121).
    // tests/setup/db-guard.ts throws if PG_DATABASE doesn't look like a test DB.
    setupFiles: ["tests/setup/db-guard.ts"],
  },
});
