// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Database guard: prevent tests from silently writing to the production DB.
//
// The repo's tests call `repo.delete(id)` in beforeEach/afterEach to clean
// module_states, wiki_pages, etc. Without isolation, they'd hit the same
// `deepanalyze` DB that `start.py` reads, causing backend restarts to lose
// module state and `/api/agents/transcribe` to report "disabled".
//
// Set either:
//   - PG_DATABASE env var to a name containing "test" (e.g. `deepanalyze_test`)
//   - DA_TEST_DB=1 to explicitly allow any DB (CI with ephemeral containers)
//
// If neither is set, throw and abort the vitest run before any test executes.

const db = process.env.PG_DATABASE ?? "";
const explicit = process.env.DA_TEST_DB === "1";

if (!explicit && !db.toLowerCase().includes("test")) {
  throw new Error(
    `[db-guard] Refusing to run tests against PG_DATABASE="${db || "<unset>"}" — ` +
      `this looks like the production DB. Set PG_DATABASE=deepanalyze_test or DA_TEST_DB=1 to override. ` +
      `See issue #121.`,
  );
}

export {};
