// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// Organization Routes — CRUD + 树形查询
// =============================================================================

import { Hono } from "hono";
import {
  createOrg,
  getOrgById,
  getRootOrg,
  buildOrgTree,
  updateOrg,
  deleteOrg,
  listOrgs,
  moveOrg,
} from "../../domain/organization.js";
import { jwtAuth } from "../middleware/jwt-auth.js";
import { requirePermission } from "../middleware/require-permission.js";

/**
 * 校验 max_workers 字段（tenant quota，migration 045）。
 * 合法值：null / undefined（不限）或非负整数（0 = 显式禁用部署）。
 * 非法时返回错误说明字符串；合法时返回 null。
 */
function validateMaxWorkers(raw: unknown): string | null {
  if (raw === undefined || raw === null) return null;
  if (typeof raw !== "number" || !Number.isInteger(raw) || raw < 0) {
    return "max_workers must be a non-negative integer or null";
  }
  return null;
}

export function createOrgRoutes() {
  const router = new Hono();

  router.use("*", jwtAuth);

  // GET /api/v1/orgs — super_admin 全部，其他看本组织子树
  router.get("/", async (c) => {
    const isSuperAdmin = c.get("isSuperAdmin");
    const userOrgId = c.get("userOrgId") as string | null;

    if (isSuperAdmin) {
      const orgs = await listOrgs();
      return c.json({ organizations: orgs });
    }

    if (!userOrgId) {
      return c.json({ organizations: [] });
    }
    const tree = await buildOrgTree(userOrgId);
    return c.json({ organization: tree });
  });

  // GET /api/v1/orgs/tree — 完整组织树
  router.get("/tree", requirePermission("org:read"), async (c) => {
    // Dynamic root resolution: parent_id IS NULL 的组织是真正的根节点。
    // 避免硬编码 "root" 字符串与实际根 id（如 "org_dsi"）不匹配。
    const root = await getRootOrg();
    if (!root) return c.json({ tree: null });
    const tree = await buildOrgTree(root.id);
    return c.json({ tree });
  });

  // GET /api/v1/orgs/:id
  router.get("/:id", async (c) => {
    const id = c.req.param("id")!;
    const org = await getOrgById(id);
    if (!org) return c.json({ error: "Organization not found" }, 404);

    const isSuperAdmin = c.get("isSuperAdmin");
    const userOrgId = c.get("userOrgId") as string | null;
    if (!isSuperAdmin && userOrgId) {
      const userOrg = await getOrgById(userOrgId);
      if (!userOrg || !org.path.startsWith(userOrg.path)) {
        return c.json({ error: "Access denied" }, 403);
      }
    }

    return c.json({ organization: org });
  });

  // GET /api/v1/orgs/:id/tree — 非超管仅可见本组织子树（与 GET /:id 一致的 DataScope）
  router.get("/:id/tree", async (c) => {
    const id = c.req.param("id")!;
    const requested = await getOrgById(id);
    if (!requested) return c.json({ error: "Organization not found" }, 404);

    const isSuperAdmin = c.get("isSuperAdmin");
    const userOrgId = c.get("userOrgId") as string | null;
    if (!isSuperAdmin && userOrgId) {
      const userOrg = await getOrgById(userOrgId);
      if (!userOrg || !requested.path.startsWith(userOrg.path)) {
        return c.json({ error: "Access denied" }, 403);
      }
    }

    const tree = await buildOrgTree(id);
    return c.json({ tree });
  });

  // POST /api/v1/orgs
  router.post("/", requirePermission("org:create"), async (c) => {
    const body = await c.req.json<{
      name: string;
      code: string;
      description?: string;
      parent_id?: string;
      type: string;
      settings?: Record<string, unknown>;
      max_workers?: number | null;
    }>();

    if (!body.name || !body.code || !body.type) {
      return c.json({ error: "name, code, type required" }, 400);
    }
    const mwErr = validateMaxWorkers(body.max_workers);
    if (mwErr) return c.json({ error: mwErr }, 400);

    try {
      // Resolve parent: if not supplied, attach under the system root org
      // (parent_id IS NULL). Avoids hardcoding "root" string which may not
      // match the actual root id in seed data (e.g. "org_dsi").
      let parentId = body.parent_id;
      if (!parentId) {
        const root = await getRootOrg();
        parentId = root?.id;
      }
      const org = await createOrg({
        name: body.name,
        code: body.code,
        description: body.description,
        parent_id: parentId,
        type: body.type,
        settings: body.settings,
        max_workers: body.max_workers ?? null,
      });
      return c.json({ organization: org }, 201);
    } catch (err) {
      return c.json(
        { error: err instanceof Error ? err.message : "Create failed" },
        400,
      );
    }
  });

  // PATCH /api/v1/orgs/:id — rename / recode / update fields
  router.patch("/:id", requirePermission("org:update"), async (c) => {
    const id = c.req.param("id")!;
    const body = await c.req.json();
    const mwErr = validateMaxWorkers(body?.max_workers);
    if (mwErr) return c.json({ error: mwErr }, 400);
    const org = await updateOrg(id, body);
    if (!org) return c.json({ error: "Organization not found" }, 404);
    return c.json({ organization: org });
  });

  // POST /api/v1/orgs/:id/children — create a child org under :id
  // Equivalent to POST /orgs with parent_id=:id, but more ergonomic for the
  // detail-panel UI in the OrgTree page.
  router.post("/:id/children", requirePermission("org:create"), async (c) => {
    const parentId = c.req.param("id")!;
    const parent = await getOrgById(parentId);
    if (!parent) return c.json({ error: "Parent organization not found" }, 404);

    const body = await c.req.json<{
      name: string;
      code: string;
      description?: string;
      type: string;
      settings?: Record<string, unknown>;
      max_workers?: number | null;
    }>();

    if (!body.name || !body.code || !body.type) {
      return c.json({ error: "name, code, type required" }, 400);
    }
    const mwErr = validateMaxWorkers(body.max_workers);
    if (mwErr) return c.json({ error: mwErr }, 400);

    try {
      const org = await createOrg({
        name: body.name,
        code: body.code,
        description: body.description,
        parent_id: parentId,
        type: body.type,
        settings: body.settings,
        max_workers: body.max_workers ?? null,
      });
      return c.json({ organization: org }, 201);
    } catch (err) {
      return c.json(
        { error: err instanceof Error ? err.message : "Create failed" },
        400,
      );
    }
  });

  // POST /api/v1/orgs/:id/move — reparent an org with cycle detection.
  // Body: { new_parent_id: string | null }
  router.post("/:id/move", requirePermission("org:update"), async (c) => {
    const id = c.req.param("id")!;
    const body = await c.req.json<{ new_parent_id: string | null }>().catch(() => ({ new_parent_id: null }) as { new_parent_id: string | null });
    const result = await moveOrg(id, body.new_parent_id ?? null);
    if (!result.moved) {
      return c.json({ error: result.reason ?? "cannot move" }, 400);
    }
    return c.json({ organization: result.organization });
  });

  // DELETE /api/v1/orgs/:id
  router.delete("/:id", requirePermission("org:delete"), async (c) => {
    const id = c.req.param("id")!;
    const result = await deleteOrg(id);
    if (!result.deleted) {
      return c.json({ error: result.reason ?? "Cannot delete" }, 400);
    }
    return c.json({ success: true });
  });

  return router;
}
