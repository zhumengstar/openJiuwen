// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - requireOrgMember / requireOrgMemberByWorker Middleware
// =============================================================================
// 跨 org 越权防护中间件。校验调用者对目标 org 的操作权限：
//   - super_admin 绕过
//   - 无 target org 参数 → 通过（其他中间件负责）
//   - 调用者无 org → 403
//   - target org 在调用者 org 的子树内 → 通过
//   - 否则 → 403
//
// requireOrgMember: 从路径参数（:orgId）/ body.organization_id / query.organization_id 提取目标。
// requireOrgMemberByWorker: 从路径参数（:id = worker ID）查 workers 表得到 organization_id，
//   再跑同树校验。适用于 /:id/* worker 路由（approve/reject/upgrade/stop/restart/rollback）。
//
// 同树校验用 getOrgPath + startsWith(path + "/") 实现 O(1) 树形判断。
// =============================================================================

import type { MiddlewareHandler } from "hono";
import { getOrgPath } from "../../domain/organization.js";
import { query } from "../../store/pg.js";

/**
 * Type for the test-injected getOrgPath function.
 * In production, the real getOrgPath from domain/organization is used.
 * In tests, the middleware checks c.get("_testGetOrgPath") first.
 */
type GetOrgPathFn = (orgId: string) => Promise<string | null>;

/**
 * Type for the test-injected getWorkerOrg function.
 * In production, queries the workers table via store/pg.
 * In tests, the middleware checks c.get("_testGetWorkerOrg") first.
 */
type GetWorkerOrgFn = (workerId: string) => Promise<string | null>;

/**
 * Resolve getOrgPath: use test-injected version if available, otherwise
 * use the real production function. This enables hermetic DI-based testing
 * per project Global Constraints (no mock.module / vi.mock / jest.mock).
 */
async function resolveGetOrgPath(c: Parameters<MiddlewareHandler>[0]): Promise<GetOrgPathFn> {
  const injected = c.get("_testGetOrgPath") as GetOrgPathFn | undefined;
  if (injected) return injected;
  return getOrgPath;
}

/**
 * Resolve getWorkerOrg: use test-injected version if available, otherwise
 * query the workers table in production.
 */
async function resolveGetWorkerOrg(c: Parameters<MiddlewareHandler>[0]): Promise<GetWorkerOrgFn> {
  const injected = c.get("_testGetWorkerOrg") as GetWorkerOrgFn | undefined;
  if (injected) return injected;
  return async (workerId: string): Promise<string | null> => {
    const result = await query<{ organization_id: string | null }>(
      `SELECT organization_id FROM workers WHERE id = $1`,
      [workerId],
    );
    return result.rows[0]?.organization_id ?? null;
  };
}

/**
 * Shared same-tree check: verify the caller's org is an ancestor of (or equal to)
 * the target org. Returns a Response-like object on failure, or void on success.
 *
 * Extracted to avoid duplicating the logic between requireOrgMember and
 * requireOrgMemberByWorker.
 */
async function checkSameTree(
  c: Parameters<MiddlewareHandler>[0],
  targetOrgId: string,
  getOrgPathFn: GetOrgPathFn,
): Promise<{ body: unknown; status: number } | void> {
  const userOrgId = c.get("userOrgId") as string | null;
  if (!userOrgId) {
    return c.json(
      { error: "你的账号未绑定组织，无法执行此操作" },
      403,
    );
  }

  const [userPath, targetPath] = await Promise.all([
    getOrgPathFn(userOrgId),
    getOrgPathFn(targetOrgId),
  ]);

  if (!userPath || !targetPath) {
    return c.json(
      { error: "目标组织或你的组织不存在" },
      403,
    );
  }

  // Same-tree check: user is an ancestor of (or equal to) target
  if (targetPath === userPath || targetPath.startsWith(userPath + "/")) {
    return; // pass — caller continues chain
  }

  return c.json(
    {
      error: `跨组织操作被拒：你的组织 ${userOrgId} 不能操作目标组织 ${targetOrgId}`,
    },
    403,
  );
}

/**
 * requireOrgMember middleware.
 *
 * Prevents cross-org unauthorized access by checking that the caller's
 * organization is an ancestor of (or equal to) the target organization.
 *
 * Target org extraction priority:
 *   1. Path param `:orgId` (highest)
 *   2. Query param `organization_id`
 *   3. Body field `organization_id` (POST/PATCH/PUT/DELETE only, not GET/HEAD)
 *
 * Critical Hono note: `c.req.json()` can only be called once per request.
 * If the middleware reads the body, it restores `c.req.json` so downstream
 * routes can re-read it.
 */
export const requireOrgMember: MiddlewareHandler = async (c, next) => {
  const isSuperAdmin = c.get("isSuperAdmin") as boolean;
  if (isSuperAdmin) return await next();

  // Extract target org from path param / query / body (in priority order)
  let targetOrgId: string | undefined =
    c.req.param("orgId") ?? c.req.query("organization_id") ?? undefined;

  // For non-GET/HEAD methods, also check the request body
  if (!targetOrgId && c.req.method !== "GET" && c.req.method !== "HEAD") {
    try {
      const body = await c.req.json();
      if (body && typeof body.organization_id === "string") {
        targetOrgId = body.organization_id;
      }
      // Restore body so downstream routes can read it (Hono's c.req.json()
      // can only be called once per request without this)
      c.req.json = async () => body;
    } catch {
      // Body is not valid JSON — ignore and continue
    }
  }

  // No target org found — let other middleware/handlers decide
  if (!targetOrgId) return await next();

  // Resolve getOrgPath (DI: test-injected or production)
  const getOrgPathFn = await resolveGetOrgPath(c);

  const fail = await checkSameTree(c, targetOrgId, getOrgPathFn);
  if (fail) return fail as Response;

  return await next();
};

/**
 * requireOrgMemberByWorker middleware.
 *
 * Variant of requireOrgMember for /:id/* worker routes where the path param
 * is a worker ID, not an org ID. Resolves the worker's organization_id from
 * the database, then runs the same-tree check.
 *
 * If the worker is not found → 404.
 * If the worker's organization_id is NULL → 403 (cannot determine target org).
 */
export const requireOrgMemberByWorker: MiddlewareHandler = async (c, next) => {
  const isSuperAdmin = c.get("isSuperAdmin") as boolean;
  if (isSuperAdmin) return await next();

  const workerId = c.req.param("id");
  if (!workerId) return await next();

  // Resolve the worker's organization_id (DI: test-injected or production)
  const getWorkerOrgFn = await resolveGetWorkerOrg(c);
  const targetOrgId = await getWorkerOrgFn(workerId);

  if (!targetOrgId) {
    // Worker not found OR worker has no org — 404
    return c.json({ error: "Worker not found" }, 404);
  }

  // Resolve getOrgPath (DI: test-injected or production)
  const getOrgPathFn = await resolveGetOrgPath(c);

  const fail = await checkSameTree(c, targetOrgId, getOrgPathFn);
  if (fail) return fail as Response;

  return await next();
};
