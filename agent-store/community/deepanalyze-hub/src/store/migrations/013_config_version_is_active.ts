// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Migration 013: Add is_active column to config_versions
 * Allows marking a specific version as "active" for Worker sync,
 * enabling version rollback without deleting history.
 */
import type { QueryResultRow } from "pg";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  await query(`ALTER TABLE config_versions ADD COLUMN IF NOT EXISTS is_active BOOLEAN DEFAULT false`);
  // Mark the latest version as active (backward compat: previously latest = active)
  await query(`
    UPDATE config_versions SET is_active = true
    WHERE id IN (
      SELECT id FROM config_versions
      WHERE scope = 'global'
      ORDER BY created_at DESC
      LIMIT 1
    )
  `);
  console.info("[Migration 013] Added is_active column to config_versions");
}

export async function down(query: QueryFn): Promise<void> {
  await query(`ALTER TABLE config_versions DROP COLUMN IF EXISTS is_active`);
}
