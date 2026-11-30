// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { Pool } from "pg";

/**
 * RecommendedConfig — 模板内容 shape（与 design doc §5.2 对齐）
 * Stored as JSONB; T15 on DA side will consume the merged result.
 *
 * Top-level fields are all optional at the storage layer (a template may
 * override just one role). T15's DA-side type may enforce stricter shape.
 */
export interface RecommendedConfig {
  main?: unknown;
  thinking?: unknown;
  background?: unknown;
  subagent?: unknown;
  websearch?: unknown;
  embeddings?: unknown;
  rerank?: unknown;
  vision?: unknown;
  webfetch?: unknown;
  /** Global API key for the primary provider (synced as settings.api_key). */
  apiKey?: string;
  /** MinerU document parser configuration. */
  mineruConfig?: Record<string, unknown>;
  moduleStates?: Record<string, unknown>;
  fieldLocks?: { lockedPaths: string[] };
}

/**
 * deepMerge: 全局→组织两层模板合并
 * Rules (design doc §5.4):
 * - 对象递归合并
 * - 数组直接替换（不拼接）
 * - null 表示"删除该字段"
 * - fieldLocks.lockedPaths 取并集（全局锁定不能被组织解锁）
 */
export function deepMerge(
  base: Record<string, unknown>,
  override: Record<string, unknown>,
): Record<string, unknown> {
  const result: Record<string, unknown> = { ...base };

  for (const [k, v] of Object.entries(override)) {
    if (v === null) {
      delete result[k];
      continue;
    }
    // Special case: fieldLocks.lockedPaths union (must run BEFORE generic
    // object-recursion, because fieldLocks is an object and would otherwise
    // be handled by the recursion branch — lockedPaths is an array, which
    // the recursion branch would replace rather than union).
    if (
      k === "fieldLocks" &&
      typeof v === "object" && v !== null && !Array.isArray(v) &&
      typeof result[k] === "object" && result[k] !== null && !Array.isArray(result[k])
    ) {
      const baseFieldLocks = result[k] as { lockedPaths?: unknown };
      const overrideFieldLocks = v as { lockedPaths?: unknown };
      const baseLocks: string[] = Array.isArray(baseFieldLocks.lockedPaths)
        ? baseFieldLocks.lockedPaths
        : [];
      const overrideLocks: string[] = Array.isArray(overrideFieldLocks.lockedPaths)
        ? overrideFieldLocks.lockedPaths
        : [];
      const union = Array.from(new Set([...baseLocks, ...overrideLocks]));
      result[k] = { ...(baseFieldLocks as object), ...(overrideFieldLocks as object), lockedPaths: union };
      continue;
    }
    if (
      typeof v === "object" && !Array.isArray(v) &&
      typeof result[k] === "object" && result[k] !== null && !Array.isArray(result[k])
    ) {
      result[k] = deepMerge(result[k] as Record<string, unknown>, v as Record<string, unknown>);
      continue;
    }
    // Arrays and primitives: direct replace
    result[k] = v;
  }
  return result;
}

export interface UpsertGlobalInput {
  content: RecommendedConfig;
  updatedBy: string;
}

export async function upsertGlobalTemplate(
  pool: () => Pool,
  input: UpsertGlobalInput,
): Promise<void> {
  const id = "tmpl_global";
  // Wrap upsert + version-select + history-insert in a single transaction so
  // the audit-trail row is written iff the upsert commits. Without this, a
  // crash between the upsert and the history INSERT would leave a gap in
  // config_template_history (defeating the table's purpose).
  const client = await pool().connect();
  try {
    await client.query("BEGIN");
    await client.query(
      `INSERT INTO config_templates (id, org_id, scope, content, version, updated_by, updated_at)
       VALUES ($1, NULL, 'global', $2::jsonb, 1, $3, now())
       ON CONFLICT (id) DO UPDATE
         SET content = $2::jsonb,
             version = config_templates.version + 1,
             updated_by = $3,
             updated_at = now()`,
      [id, JSON.stringify(input.content), input.updatedBy],
    );
    // Read version after upsert to capture the post-increment value (same
    // connection, so this sees the uncommitted write above).
    const { rows } = await client.query(
      `SELECT version FROM config_templates WHERE id = $1`,
      [id],
    );
    await client.query(
      `INSERT INTO config_template_history (template_id, org_id, scope, content, version, updated_by, updated_at)
       VALUES ($1, NULL, 'global', $2::jsonb, $3, $4, now())`,
      [id, JSON.stringify(input.content), rows[0].version, input.updatedBy],
    );
    await client.query("COMMIT");
  } catch (e) {
    await client.query("ROLLBACK");
    throw e;
  } finally {
    client.release();
  }
}

export interface UpsertOrgInput {
  orgId: string;
  content: RecommendedConfig;
  updatedBy: string;
}

export async function upsertOrgTemplate(
  pool: () => Pool,
  input: UpsertOrgInput,
): Promise<void> {
  const id = `tmpl_org_${input.orgId}`;
  // Same transactional guarantee as upsertGlobalTemplate: the upsert, version
  // select, and history insert must be atomic to preserve audit-trail
  // completeness (history.version must match the row's current version).
  const client = await pool().connect();
  try {
    await client.query("BEGIN");
    await client.query(
      `INSERT INTO config_templates (id, org_id, scope, content, version, updated_by, updated_at)
       VALUES ($1, $2, 'org', $3::jsonb, 1, $4, now())
       ON CONFLICT (id) DO UPDATE
         SET content = $3::jsonb,
             version = config_templates.version + 1,
             updated_by = $4,
             updated_at = now()`,
      [id, input.orgId, JSON.stringify(input.content), input.updatedBy],
    );
    const { rows } = await client.query(
      `SELECT version FROM config_templates WHERE id = $1`,
      [id],
    );
    await client.query(
      `INSERT INTO config_template_history (template_id, org_id, scope, content, version, updated_by, updated_at)
       VALUES ($1, $2, 'org', $3::jsonb, $4, $5, now())`,
      [id, input.orgId, JSON.stringify(input.content), rows[0].version, input.updatedBy],
    );
    await client.query("COMMIT");
  } catch (e) {
    await client.query("ROLLBACK");
    throw e;
  } finally {
    client.release();
  }
}

export interface GetMergedInput {
  workerId: string | null;
  orgId?: string | null;
}

export async function getMergedTemplate(
  pool: () => Pool,
  ctx: GetMergedInput,
): Promise<RecommendedConfig> {
  // Resolve org_id from workerId if not provided
  let orgId = ctx.orgId ?? null;
  if (!orgId && ctx.workerId) {
    const { rows: wRows } = await pool().query(
      // CORRECTION 1: column is organization_id, NOT org_id
      `SELECT organization_id FROM users WHERE id = (
         SELECT assigned_user_id FROM workers WHERE id = $1
       )`,
      [ctx.workerId],
    );
    orgId = wRows[0]?.organization_id ?? null;
  }

  const [globalRes, orgRes] = await Promise.all([
    pool().query(
      `SELECT content FROM config_templates WHERE scope = 'global' ORDER BY version DESC LIMIT 1`,
    ),
    orgId
      ? pool().query(
          `SELECT content FROM config_templates WHERE scope = 'org' AND org_id = $1 ORDER BY version DESC LIMIT 1`,
          [orgId],
        )
      : Promise.resolve({ rows: [] as Array<{ content: unknown }> }),
  ]);

  const globalContent = (globalRes.rows[0]?.content ?? {}) as Record<string, unknown>;
  const orgContent = (orgRes.rows[0]?.content ?? {}) as Record<string, unknown>;
  return deepMerge(globalContent, orgContent) as RecommendedConfig;
}

/**
 * flattenTemplateToEnv — flatten a nested config object into ENV_KEY pairs.
 *
 * Recursively walks the object tree, joining keys with "_" and uppercasing.
 * e.g. `{ llm: { api_url: "https://..." } }` → `{ LLM_API_URL: "https://..." }`
 *
 * Primitive values (string / number / boolean) are stringified.
 * Arrays and null are skipped (they don't map cleanly to env vars).
 *
 * Exported so it can be unit-tested directly (T8 — the route imports
 * deployWorkerStack without DI, so we test the flatten logic in isolation
 * rather than trying to mock the deploy call).
 */
export function flattenTemplateToEnv(
  content: unknown,
  prefix = "",
): Record<string, string> {
  if (content === null || typeof content !== "object" || Array.isArray(content)) {
    return {};
  }
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(content as Record<string, unknown>)) {
    const envKey = (prefix ? prefix + "_" : "") + k.toUpperCase();
    if (v !== null && typeof v === "object" && !Array.isArray(v)) {
      Object.assign(out, flattenTemplateToEnv(v, envKey));
    } else if (typeof v === "string" || typeof v === "number" || typeof v === "boolean") {
      out[envKey] = String(v);
    }
    // null / array / function / symbol → skipped
  }
  return out;
}

export interface HistoryEntry {
  version: number;
  content: RecommendedConfig;
  updated_at: Date;
  updated_by: string;
}

export async function getHistory(
  pool: () => Pool,
  filter: { scope: "global" | "org"; orgId?: string | null },
  limit = 20,
): Promise<HistoryEntry[]> {
  if (filter.scope === "global") {
    const { rows } = await pool().query(
      `SELECT version, content, updated_at, updated_by
       FROM config_template_history
       WHERE scope = 'global'
       ORDER BY version DESC
       LIMIT $1`,
      [limit],
    );
    return rows as HistoryEntry[];
  }
  if (!filter.orgId) {
    return [];
  }
  const { rows } = await pool().query(
    `SELECT version, content, updated_at, updated_by
     FROM config_template_history
     WHERE scope = 'org' AND org_id = $1
     ORDER BY version DESC
     LIMIT $2`,
    [filter.orgId, limit],
  );
  return rows as HistoryEntry[];
}
