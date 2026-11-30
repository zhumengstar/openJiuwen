// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Standalone migration runner.
 * Usage: bun run src/store/migrate.ts
 */

import { runMigrations } from "./migrations/runner.js";
import { closePool } from "./pg.js";

runMigrations()
  .then(() => {
    console.info("All migrations applied successfully");
    return closePool();
  })
  .then(() => process.exit(0))
  .catch((err) => {
    console.error("Migration failed:", err);
    process.exit(1);
  });
