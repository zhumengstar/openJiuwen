// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Migration 045: per-org worker quota
 *
 * Adds `organizations.max_workers INT NULL`. NULL means unlimited (the
 * default, so existing tenants keep today's behavior). A non-null value caps
 * the total active workers (status pending / approved / online / offline)
 * across the org's subtree — see src/domain/tenant-quota.ts. Enforced at
 * POST /api/v1/workers/deploy with a 409 response.
 */
import type { QueryResultRow } from "pg";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  await query(
    `ALTER TABLE organizations ADD COLUMN IF NOT EXISTS max_workers INT NULL`,
  );
}

export async function down(query: QueryFn): Promise<void> {
  await query(`ALTER TABLE organizations DROP COLUMN IF EXISTS max_workers`);
}
