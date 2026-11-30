// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Regenerate vision-reports/index.md + index.json from per-case reports.
 *
 * Usage:
 *   bun run scripts/aggregate-vision.ts
 *   bun run vision:aggregate  (npm script wrapper)
 */

import { aggregateReports } from "../tests/e2e/helpers/vision-verify.ts";

aggregateReports()
  .then(() => {
    console.log("✅ vision-reports/index.{md,json} regenerated");
    process.exit(0);
  })
  .catch((e) => {
    console.error("❌ aggregateReports failed:", e);
    process.exit(1);
  });
