// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - Tenant Worker Quotas
// =============================================================================
// 每个 organization 可设 max_workers（NULL = 不限）。配额作用于该 org 的整个
// 子树（自身 + 所有后代）：当某次 deploy 的目标 org Y 本身未设 max_workers 时，
// 沿 path 向上找最近的、设了 max_workers 的祖先 L，用 L 的子树 worker 数与
// L.max_workers 比较。在 POST /workers/deploy 处强制校验，超额返回 409。
//
// 计入配额的 worker 状态：pending / approved / online / offline。
// 不计入（终态/释放中）：rejected / deactivated / decommissioned / draining。
// =============================================================================

import { query } from "../store/pg.js";
import { getOrgById } from "./organization.js";

/** 计入配额的 worker 状态——终态与释放中（draining）的不算。 */
const ACTIVE_STATUSES = ["pending", "approved", "online", "offline"] as const;

export interface QuotaDecision {
  /** 是否允许本次 deploy。true = 未超额或无配额限制。 */
  allowed: boolean;
  /** 子树内当前的 active worker 数量。 */
  current: number;
  /** 生效的配额上限。null = 无限制（整条祖先链都没设 max_workers）。 */
  limit: number | null;
  /** 设定该配额的 org id（用于错误信息定位）。limit === null 时为 null。 */
  limitingOrgId: string | null;
}

/**
 * 沿 org 的 path 向上找最近的、设了 max_workers 的 org（含自身）。
 * 返回该 org 的 id 与 max_workers；若整条祖先链都未设，返回 { limit: null }。
 *
 * path 格式 "root/a/b/c"（见 organization.ts:8），段就是 org id，按 path 段
 * 倒序逐个 SELECT 即可。
 */
export async function findEffectiveLimit(
  orgId: string,
): Promise<{ limit: number | null; limitingOrgId: string | null }> {
  const org = await getOrgById(orgId);
  if (!org) return { limit: null, limitingOrgId: null };

  // path 段从根到叶子：[root, a, b, c]。倒序遍历 = 叶子先，根最后，
  // 找到第一个非 null 的即最近的限定者。
  const segments = org.path.split("/").filter(Boolean);
  const { rows } = await query<{ id: string; max_workers: number | null }>(
    `SELECT id, max_workers FROM organizations WHERE id = ANY($1::text[])`,
    [segments],
  );
  // 按 path 段顺序（根→叶子）建立索引，便于倒序查找最近的一个
  const byId = new Map(rows.map((r) => [r.id, r]));
  for (let i = segments.length - 1; i >= 0; i--) {
    const row = byId.get(segments[i]);
    if (row && row.max_workers != null) {
      return { limit: row.max_workers, limitingOrgId: row.id };
    }
  }
  return { limit: null, limitingOrgId: null };
}

/**
 * 统计给定 org 子树（自身 + 后代）内 active 状态的 worker 数。
 * 通过 path 前缀匹配（与 organization.ts getSubtree 同款）。
 */
export async function countActiveWorkersInSubtree(rootOrgId: string): Promise<number> {
  const org = await getOrgById(rootOrgId);
  if (!org) return 0;
  const { rows } = await query<{ count: number }>(
    `SELECT COUNT(*)::int AS count
       FROM workers w
       JOIN organizations o ON o.id = w.organization_id
      WHERE (o.path = $1 OR o.path LIKE $1 || '/%')
        AND w.status = ANY($2::text[])`,
    [org.path, [...ACTIVE_STATUSES]],
  );
  return rows[0]?.count ?? 0;
}

/**
 * 校验向 orgId 部署一个新 worker 是否符合配额。
 * 无配额（limit === null）→ allowed: true。否则 current < limit 才允许。
 */
export async function checkWorkerQuota(orgId: string): Promise<QuotaDecision> {
  const { limit, limitingOrgId } = await findEffectiveLimit(orgId);
  if (limit == null) {
    return { allowed: true, current: 0, limit: null, limitingOrgId: null };
  }
  const current = await countActiveWorkersInSubtree(limitingOrgId!);
  return {
    allowed: current < limit,
    current,
    limit,
    limitingOrgId,
  };
}
