// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Global teardown: final cleanup after all e2e tests have run.
 *
 * - Sweeps any remaining test-* skills (defensive — per-test cleanup should already cover)
 * - Sweeps any test-nopub-* Phase 2 packages created by P3 fallback
 * - Restores any test-* packages flipped to is_kill_switched=true by P4
 * - Closes the DB pool
 */

import {
  sqlExec,
  cleanupTestSkills,
  cleanupTestSkillPackages,
  cleanupSeedTestData,
  closePool,
} from "./fixtures.js";

async function globalTeardown(): Promise<void> {
  console.info("\n[e2e global-teardown] starting...");

  // Restore any test-* packages that P4 may have flipped to is_kill_switched=true
  const restored = await sqlExec(
    `UPDATE skill_packages SET is_kill_switched = false
     WHERE slug LIKE 'test-%' AND is_kill_switched = true
     RETURNING id, slug`
  );
  if (restored.length > 0) {
    console.info(
      `[e2e global-teardown] restored ${restored.length} test package(s) from kill-switched state`
    );
  }

  // Final sweep: test-* skills
  const skillCount = await cleanupTestSkills();
  console.info(`[e2e global-teardown] removed ${skillCount} test-* skill(s)`);

  // Final sweep: test-nopub-* packages
  await cleanupTestSkillPackages();
  console.info(`[e2e global-teardown] removed test-nopub-* package(s)`);

  // Final sweep: seed-test-* rows across all tables + Docker test resources
  const seedCleanup = await cleanupSeedTestData();
  console.info(
    `[e2e global-teardown] removed ${seedCleanup.rows} seed-test-* row(s)`
  );
  if (seedCleanup.docker.length > 0) {
    console.info(
      `[e2e global-teardown] docker cleanup errors (non-fatal): ${seedCleanup.docker.length}`
    );
  }

  await closePool();
  console.info("[e2e global-teardown] DB pool closed\n");
}

export default globalTeardown;
