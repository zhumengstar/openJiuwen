// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Marketplace routes — skills and plugins browsing, download, and submission.
 *
 * Skills:
 *   GET  /skills                    — List approved marketplace skills (paginated)
 *   GET  /skills/:slug              — Get skill detail
 *   GET  /skills/:slug/download     — Download skill package
 *   POST /skills/submit             — Submit a skill for review
 *   GET  /skills/:slug/versions     — List skill versions
 *   DELETE /skills/:slug            — Author/admin withdraw (soft-delete)
 *
 * Submissions:
 *   GET  /submissions/:id           — Query submission status by id
 *
 * Plugins:
 *   GET  /plugins                   — List approved marketplace plugins
 *   GET  /plugins/:slug             — Get plugin detail
 *   GET  /plugins/:slug/download    — Download plugin package
 *   POST /plugins/submit            — Submit a plugin for review
 *
 * Admin:
 *   GET  /admin/skills              — List all skills (including pending)
 *   POST /admin/skills/:id/approve  — Approve a skill
 *   POST /admin/skills/:id/reject   — Reject a skill
 */

import { Hono } from "hono";
import { randomUUID } from "crypto";
import { query } from "../../store/pg.js";
import { workerAuth } from "../middleware/worker-auth.js";
import { jwtAuth } from "../middleware/jwt-auth.js";
import { requirePermission } from "../middleware/require-permission.js";
import { HUB_CONFIG } from "../../core/config.js";
import type {
  SkillSubmitRequest,
  SkillSubmitResponse,
} from "../../types/index.js";

// ─── Skill 包传输（M3，与 DA v1.0.5 hub-client 联动） ──────────────────────
// 校验语义与 DA 侧镜像：严格 base64 字符集前置校验（Buffer.from 宽松解码
// 会把非法输入静默吞成空/残缺字节）；传输帽作用于 base64 解码后的原始
// tar.gz 字节（默认 32MB，HUB_PKG_TRANSPORT_MAX_MB，空串按未设置回缺省，
// 显式 0 合法 = 0 字节帽，字节下取整 —— 同 DA 的 parseMbEnv）。

const PKG_BASE64_PATTERN = /^[A-Za-z0-9+/=\s]+$/;
const DEFAULT_PKG_TRANSPORT_MB = 32;

function resolvePkgTransportCapBytes(): number {
  const raw = process.env.HUB_PKG_TRANSPORT_MAX_MB;
  const n = raw !== undefined && raw !== "" ? Number(raw) : NaN;
  const mb = Number.isFinite(n) && n >= 0 ? n : DEFAULT_PKG_TRANSPORT_MB;
  return Math.floor(mb * 1024 * 1024);
}

/**
 * 校验提交体中的可选包字段（packageTarGzBase64 / packageFileCount）。
 * 返回 null = 合法（两字段都缺省 = legacy 无包提交）；返回 error = 拒绝
 * （400 参数错误 / 413 超传输帽）。
 */
function validateSkillPackageFields(
  body: SkillSubmitRequest,
): { status: 400 | 413; error: string } | null {
  const hasB64 = body.packageTarGzBase64 !== undefined;
  const hasCount = body.packageFileCount !== undefined;
  if (!hasB64 && !hasCount) return null;

  if (!hasB64 || !hasCount) {
    return {
      status: 400,
      error: "packageTarGzBase64 and packageFileCount must be submitted together",
    };
  }
  if (
    typeof body.packageFileCount !== "number" ||
    !Number.isInteger(body.packageFileCount) ||
    body.packageFileCount < 1
  ) {
    // 空包拒绝：DA 发布侧不发空包，install 侧 extractor 也拒空包
    return {
      status: 400,
      error: "packageFileCount must be an integer >= 1 (empty packages are rejected)",
    };
  }
  const b64 = body.packageTarGzBase64;
  if (typeof b64 !== "string" || !PKG_BASE64_PATTERN.test(b64)) {
    return { status: 400, error: "packageTarGzBase64 is not valid base64" };
  }
  const bytes = Buffer.from(b64, "base64").length;
  const cap = resolvePkgTransportCapBytes();
  if (bytes > cap) {
    return {
      status: 413,
      error: `skill package tar.gz ${bytes}B exceeds transport cap ${cap}B (HUB_PKG_TRANSPORT_MAX_MB); trim the package`,
    };
  }
  return null;
}

export function createMarketplaceRoutes(): Hono {
  const app = new Hono();

  // ─── Admin routes: require JWT + skill:approve permission ──────────────
  // 所有 /admin/* 路由统一走这个中间件，避免裸奔。
  app.use("/admin/*", jwtAuth, requirePermission("skill:approve"));

  // ─── Skills: browse ────────────────────────────────────────────────────

  app.get("/skills", async (c) => {
    const page = parseInt(c.req.query("page") || "1", 10);
    const pageSize = Math.min(
      parseInt(c.req.query("pageSize") || String(HUB_CONFIG.marketplace.defaultPageSize), 10),
      HUB_CONFIG.marketplace.maxPageSize,
    );
    const search = c.req.query("search") || "";
    const offset = (page - 1) * pageSize;

    let whereClause = "WHERE review_status = 'approved'";
    const params: unknown[] = [];
    let paramIdx = 1;

    if (search) {
      whereClause += ` AND (name ILIKE $${paramIdx} OR description ILIKE $${paramIdx})`;
      params.push(`%${search}%`);
      paramIdx++;
    }

    // Count
    const countResult = await query<{ total: string }>(
      `SELECT COUNT(*) as total FROM marketplace_skills ${whereClause}`,
      params,
    );
    const total = parseInt(countResult.rows[0].total, 10);

    // Data
    const { rows } = await query(
      `SELECT slug, name, description, version, tags, download_count, rating_avg, review_count,
              published_at, compatibility
       FROM marketplace_skills ${whereClause}
       ORDER BY published_at DESC NULLS LAST
       LIMIT $${paramIdx} OFFSET $${paramIdx + 1}`,
      [...params, pageSize, offset],
    );

    return c.json({
      items: rows.map(mapSkillListItem),
      total,
      page,
      pageSize,
    });
  });

  // ─── Skills: detail ────────────────────────────────────────────────────

  app.get("/skills/:slug", async (c) => {
    const { slug: rawSlug } = c.req.param();
    const slug = decodeURIComponent(rawSlug);
    const { rows } = await query(
      `SELECT id, slug, name, description, prompt, tools, model_role, anti_hallucination_level,
              tags, version, download_count, rating_avg, review_count, published_at, compatibility,
              created_at, updated_at
       FROM marketplace_skills
       WHERE slug = $1 AND review_status = 'approved'`,
      [slug],
    );

    if (rows.length === 0) {
      return c.json({ error: "Skill not found" }, 404);
    }

    return c.json(mapSkillDetail(rows[0]));
  });

  // ─── Skills: download ──────────────────────────────────────────────────

  app.get("/skills/:slug/download", workerAuth, async (c) => {
    const { slug: rawSlug } = c.req.param();
    const slug = decodeURIComponent(rawSlug);
    const { rows } = await query(
      `SELECT id, slug, name, description, prompt, tools, model_role,
              anti_hallucination_level, tags, version, compatibility,
              package_tar_gz, package_file_count
       FROM marketplace_skills
       WHERE slug = $1 AND review_status = 'approved'`,
      [slug],
    );

    if (rows.length === 0) {
      return c.json({ error: "Skill not found or not approved" }, 404);
    }

    // Increment download count
    await query(
      "UPDATE marketplace_skills SET download_count = download_count + 1 WHERE slug = $1",
      [slug],
    );

    // Skill 包传输（M3）：DA 的 install 消费 camelCase 的
    // packageTarGzBase64 / packageFileCount；无包技能两字段不出现
    // （legacy 兼容，DA 侧行为零变化）。snake 原始列不外泄。
    const {
      package_tar_gz,
      package_file_count,
      ...rest
    } = rows[0] as Record<string, unknown>;
    return c.json({
      ...rest,
      ...(package_tar_gz
        ? {
            packageTarGzBase64: package_tar_gz,
            packageFileCount: package_file_count ?? undefined,
          }
        : {}),
    });
  });

  // ─── Skills: submit ────────────────────────────────────────────────────

  app.post("/skills/submit", workerAuth, async (c) => {
    try {
    const body = await c.req.json<SkillSubmitRequest>();

    if (!body.name || !body.prompt) {
      return c.json({ error: "name and prompt are required" }, 400);
    }

    // Skill 包传输（M3）：校验可选包字段后持久化（此前静默丢弃）
    const pkgError = validateSkillPackageFields(body);
    if (pkgError) {
      return c.json({ error: pkgError.error }, pkgError.status);
    }

    // Generate slug from name
    const slug = body.name
      .toLowerCase()
      .replace(/[^a-z0-9\u4e00-\u9fff]+/g, "-")
      .replace(/^-|-$/g, "");

    // Check if slug already exists
    const existing = await query(
      "SELECT id FROM marketplace_skills WHERE slug = $1",
      [slug],
    );
    if (existing.rows.length > 0) {
      return c.json({ error: "A skill with this name already exists" }, 409);
    }

    const id = randomUUID();
    // Use 'system' as submitter since Workers don't have user accounts
    // (the FK references users table)
    await query(
      `INSERT INTO marketplace_skills
        (id, slug, name, description, prompt, tools, model_role, anti_hallucination_level,
         tags, version, submitter_id, review_status, compatibility,
         package_tar_gz, package_file_count)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, '1.0.0', 'system', 'pending', $10, $11, $12)`,
      [
        id,
        slug,
        body.name,
        body.description || "",
        body.prompt,
        body.tools || ["*"],
        body.modelRole || "main",
        null,
        body.tags || [],
        JSON.stringify({ minVersion: "0.1.0" }),
        body.packageTarGzBase64 ?? null,
        body.packageFileCount ?? null,
      ],
    );

    const response: SkillSubmitResponse = {
      submissionId: id,
      status: "submitted",
      message: "Skill submitted for review",
    };

    return c.json(response);
    } catch (err) {
      console.error("[Hub] Skill submit error:", err);
      return c.json({ error: "Failed to submit skill" }, 500);
    }
  });

  // ─── Skills: submit from Hub UI (jwtAuth instead of workerAuth) ──────
  app.post("/skills/submit-hub", jwtAuth, async (c) => {
    try {
      const body = await c.req.json<SkillSubmitRequest>();
      if (!body.name || !body.prompt) {
        return c.json({ error: "name and prompt are required" }, 400);
      }
      // Skill 包传输（M3）：与 worker 提交路径共享同一校验
      const pkgError = validateSkillPackageFields(body);
      if (pkgError) {
        return c.json({ error: pkgError.error }, pkgError.status);
      }
      const slug = body.name.toLowerCase().replace(/[^a-z0-9\u4e00-\u9fff]+/g, "-").replace(/^-|-$/g, "");
      const existing = await query("SELECT id FROM marketplace_skills WHERE slug = $1", [slug]);
      if (existing.rows.length > 0) {
        return c.json({ error: "A skill with this name already exists" }, 409);
      }
      const id = randomUUID();
      const userId = c.get("userId") as string ?? "system";
      await query(
        `INSERT INTO marketplace_skills
          (id, slug, name, description, prompt, tools, model_role, anti_hallucination_level,
           tags, version, submitter_id, review_status, compatibility,
           package_tar_gz, package_file_count)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, '1.0.0', $10, 'pending', $11, $12, $13)`,
        [id, slug, body.name, body.description || "", body.prompt,
         body.tools || ["*"], body.modelRole || "main", null,
         body.tags || [], userId, JSON.stringify({ minVersion: "0.1.0" }),
         body.packageTarGzBase64 ?? null, body.packageFileCount ?? null],
      );
      return c.json({ submissionId: id, status: "submitted", message: "Skill submitted for review" });
    } catch (err) {
      console.error("[Hub] Skill submit (UI) error:", err);
      return c.json({ error: "Failed to submit skill" }, 500);
    }
  });

  // ─── Skills: versions ──────────────────────────────────────────────────

  app.get("/skills/:slug/versions", async (c) => {
    const { slug: rawSlug } = c.req.param();
    const slug = decodeURIComponent(rawSlug);
    const result = await query<{ version: string; created_at: string; review_status: string }>(
      `SELECT version, created_at, COALESCE(review_status, 'published') as review_status
       FROM marketplace_skills
       WHERE slug = $1 OR name = $1
       ORDER BY created_at DESC`,
      [slug],
    );
    return c.json({ versions: result.rows });
  });

  // ─── Submissions: query by id (workerAuth) ──────────────────────────────

  app.get("/submissions/:id", workerAuth, async (c) => {
    const id = c.req.param("id");
    const result = await query<{
      id: string;
      review_status: string;
      review_notes: string | null;
      published_at: Date | null;
      name: string;
      slug: string;
      version: string;
    }>(
      `SELECT id, review_status, review_notes, published_at, name, slug, version
       FROM marketplace_skills WHERE id = $1`,
      [id],
    );
    if (result.rows.length === 0) {
      return c.json({ error: "submission not found" }, 404);
    }
    return c.json(result.rows[0]);
  });

  // ─── Skills: withdraw (soft-delete via review_status = 'withdrawn') ─────

  app.delete("/skills/:slug", jwtAuth, async (c) => {
    const { slug: rawSlug } = c.req.param();
    const slug = decodeURIComponent(rawSlug);
    const userId = c.get("userId") as string;
    const isSuperAdmin = c.get("isSuperAdmin") as boolean;

    // Find the skill (exclude already-rejected)
    const found = await query<{ submitter_id: string | null }>(
      `SELECT submitter_id FROM marketplace_skills
       WHERE slug = $1 AND review_status != 'rejected'
       ORDER BY created_at DESC LIMIT 1`,
      [slug],
    );
    if (found.rows.length === 0) {
      return c.json({ error: "skill not found" }, 404);
    }
    // Author or super-admin only
    if (found.rows[0].submitter_id !== userId && !isSuperAdmin) {
      return c.json({ error: "only author or admin can withdraw" }, 403);
    }

    // Scope UPDATE by submitter_id of the found row so we only withdraw the
    // specific skill version, not ALL rows sharing the same slug. When a
    // super-admin performs the withdraw, use the actual submitter_id from
    // the found row so the UPDATE still matches.
    const targetSubmitterId = isSuperAdmin
      ? (found.rows[0].submitter_id ?? "system")
      : userId;
    await query(
      `UPDATE marketplace_skills SET review_status = 'withdrawn', updated_at = now() WHERE slug = $1 AND submitter_id = $2`,
      [slug, targetSubmitterId],
    );
    return c.json({ ok: true, slug });
  });

  // ─── Plugins: browse ───────────────────────────────────────────────────

  app.get("/plugins", async (c) => {
    const page = parseInt(c.req.query("page") || "1", 10);
    const pageSize = Math.min(
      parseInt(c.req.query("pageSize") || String(HUB_CONFIG.marketplace.defaultPageSize), 10),
      HUB_CONFIG.marketplace.maxPageSize,
    );
    const offset = (page - 1) * pageSize;

    const countResult = await query<{ total: string }>(
      "SELECT COUNT(*) as total FROM marketplace_plugins WHERE review_status = 'approved'",
    );
    const total = parseInt(countResult.rows[0].total, 10);

    const { rows } = await query(
      `SELECT slug, name, description, version, download_count, published_at
       FROM marketplace_plugins
       WHERE review_status = 'approved'
       ORDER BY published_at DESC NULLS LAST
       LIMIT $1 OFFSET $2`,
      [pageSize, offset],
    );

    return c.json({ items: rows, total, page, pageSize });
  });

  // ─── Plugins: detail ───────────────────────────────────────────────────

  app.get("/plugins/:slug", async (c) => {
    const { slug: rawSlug } = c.req.param();
    const slug = decodeURIComponent(rawSlug);
    const { rows } = await query(
      `SELECT id, slug, name, description, manifest, version, download_count, published_at
       FROM marketplace_plugins
       WHERE slug = $1 AND review_status = 'approved'`,
      [slug],
    );

    if (rows.length === 0) {
      return c.json({ error: "Plugin not found" }, 404);
    }

    return c.json(rows[0]);
  });

  // ─── Plugins: download ─────────────────────────────────────────────────

  app.get("/plugins/:slug/download", workerAuth, async (c) => {
    const { slug: rawSlug } = c.req.param();
    const slug = decodeURIComponent(rawSlug);
    const { rows } = await query(
      `SELECT id, slug, name, description, manifest, version
       FROM marketplace_plugins
       WHERE slug = $1 AND review_status = 'approved'`,
      [slug],
    );

    if (rows.length === 0) {
      return c.json({ error: "Plugin not found or not approved" }, 404);
    }

    await query(
      "UPDATE marketplace_plugins SET download_count = download_count + 1 WHERE slug = $1",
      [slug],
    );

    return c.json(rows[0]);
  });

  // ─── Plugins: submit ───────────────────────────────────────────────────

  app.post("/plugins/submit", workerAuth, async (c) => {
    const body = await c.req.json<{
      name: string;
      description?: string;
      manifest: Record<string, unknown>;
    }>();

    if (!body.name || !body.manifest) {
      return c.json({ error: "name and manifest are required" }, 400);
    }

    const slug = body.name
      .toLowerCase()
      .replace(/[^a-z0-9\u4e00-\u9fff]+/g, "-")
      .replace(/^-|-$/g, "");

    const existing = await query(
      "SELECT id FROM marketplace_plugins WHERE slug = $1",
      [slug],
    );
    if (existing.rows.length > 0) {
      return c.json({ error: "A plugin with this name already exists" }, 409);
    }

    const id = randomUUID();

    await query(
      `INSERT INTO marketplace_plugins (id, slug, name, description, manifest, version, author_id, review_status)
       VALUES ($1, $2, $3, $4, $5, '1.0.0', 'system', 'pending')`,
      [id, slug, body.name, body.description || "", JSON.stringify(body.manifest)],
    );

    return c.json({
      submissionId: id,
      status: "submitted",
      message: "Plugin submitted for review",
    });
  });

  // ─── Admin: list all skills (including pending) ────────────────────────

  app.get("/admin/skills", async (c) => {
    const status = c.req.query("status"); // pending/approved/rejected/deprecated/all
    const search = c.req.query("search") || "";
    const limit = Math.min(parseInt(c.req.query("limit") || "50", 10), 200);
    const offset = parseInt(c.req.query("offset") || "0", 10);

    const whereParts: string[] = [];
    const params: unknown[] = [];
    let idx = 1;

    if (status && status !== "all") {
      whereParts.push(`review_status = $${idx++}`);
      params.push(status);
    }
    if (search) {
      whereParts.push(`(name ILIKE $${idx} OR slug ILIKE $${idx} OR description ILIKE $${idx})`);
      params.push(`%${search}%`);
      idx++;
    }
    const whereClause = whereParts.length ? `WHERE ${whereParts.join(" AND ")}` : "";

    const countRes = await query<{ total: string }>(
      `SELECT COUNT(*) as total FROM marketplace_skills ${whereClause}`,
      params,
    );
    const total = parseInt(countRes.rows[0].total, 10);

    // pending 状态按 created_at ASC（FIFO 审核），其他状态按 created_at DESC
    const orderBy =
      status === "pending" ? "created_at ASC" : "created_at DESC";

    const { rows } = await query(
      `SELECT id, slug, name, description, prompt, tools, model_role, tags, version,
              review_status, reviewer_id, review_notes, submitter_id,
              download_count, rating_avg, review_count, published_at, created_at, updated_at,
              source_package_id, source_version_id
       FROM marketplace_skills ${whereClause}
       ORDER BY ${orderBy}
       LIMIT $${idx} OFFSET $${idx + 1}`,
      [...params, limit, offset],
    );

    return c.json({ skills: rows, total, limit, offset });
  });

  // ─── Admin: approve skill ──────────────────────────────────────────────

  app.post("/admin/skills/:id/approve", async (c) => {
    const { id } = c.req.param();
    const reviewerId = c.get("userId") as string;

    const { rows } = await query(
      `UPDATE marketplace_skills
       SET review_status = 'approved', reviewer_id = $2, published_at = now(), updated_at = now()
       WHERE id = $1 AND review_status = 'pending'
       RETURNING id, slug, name`,
      [id, reviewerId],
    );

    if (rows.length === 0) {
      return c.json({ error: "Skill not found or not in pending status" }, 404);
    }

    return c.json({ success: true, skill: rows[0] });
  });

  // ─── Admin: reject skill ───────────────────────────────────────────────

  app.post("/admin/skills/:id/reject", async (c) => {
    const { id } = c.req.param();
    const reviewerId = c.get("userId") as string;
    const body = await c.req.json<{ reason?: string }>();

    const { rows } = await query(
      `UPDATE marketplace_skills
       SET review_status = 'rejected', reviewer_id = $2, review_notes = $3, updated_at = now()
       WHERE id = $1 AND review_status = 'pending'
       RETURNING id, slug, name`,
      [id, reviewerId, body.reason || ""],
    );

    if (rows.length === 0) {
      return c.json({ error: "Skill not found or not in pending status" }, 404);
    }

    return c.json({ success: true, skill: rows[0] });
  });

  // ─── Admin: deprecate skill (approved → deprecated) ────────────────────

  app.post("/admin/skills/:id/deprecate", async (c) => {
    const { id } = c.req.param();
    const reviewerId = c.get("userId") as string;
    const body = await c.req.json<{ reason?: string }>();

    const { rows } = await query(
      `UPDATE marketplace_skills
       SET review_status = 'deprecated', reviewer_id = $2, review_notes = $3, updated_at = now()
       WHERE id = $1 AND review_status = 'approved'
       RETURNING id, slug, name`,
      [id, reviewerId, body.reason || ""],
    );

    if (rows.length === 0) {
      return c.json({ error: "Skill not found or not in approved status" }, 404);
    }

    return c.json({ success: true, skill: rows[0] });
  });

  // ─── Admin: hard delete skill (only pending or rejected) ───────────────

  app.delete("/admin/skills/:id", async (c) => {
    const { id } = c.req.param();

    const { rows } = await query(
      `DELETE FROM marketplace_skills
       WHERE id = $1 AND review_status IN ('pending', 'rejected')
       RETURNING id, slug, name`,
      [id],
    );

    if (rows.length === 0) {
      return c.json({ error: "Can only delete pending or rejected skills" }, 400);
    }

    return c.json({ success: true, skill: rows[0] });
  });

  // ─── Admin: promote Phase 2 package → Phase 1 marketplace ──────────────
  // 一次性快照复制：读 skill_packages + 最新 published skill_versions，
  // 写入 marketplace_skills (review_status='approved')。
  // slug 冲突 → 409；无 published 版本 → 400；killed package → 400。
  //
  // 字段映射参见 plan Task 4（skill_versions.content → prompt,
  // allowed_tools JSONB → tools TEXT[], 无 model_role/anti_hallucination/compatibility）。

  app.post("/admin/promote", async (c) => {
    const body = await c.req.json<{ packageId: string }>();
    const adminId = c.get("userId") as string;

    if (!body.packageId) {
      return c.json({ error: "packageId is required" }, 400);
    }

    // 1. 读 package（用 is_kill_switched 判断 killed，不是 status）
    const pkgRes = await query(
      `SELECT id, slug, name, display_name, description, tags, is_kill_switched
       FROM skill_packages WHERE id = $1`,
      [body.packageId],
    );
    if (pkgRes.rows.length === 0) {
      return c.json({ error: "Package not found" }, 404);
    }
    const pkg = pkgRes.rows[0] as {
      id: string;
      slug: string;
      name: string;
      display_name: string | null;
      description: string | null;
      tags: unknown; // JSONB
      is_kill_switched: boolean;
    };

    if (pkg.is_kill_switched) {
      return c.json({ error: "Package is kill-switched, cannot promote" }, 400);
    }

    // 2. 读最新 published 版本（status='published'，非 internal_test/canary）
    const verRes = await query(
      `SELECT id, version, content, allowed_tools
       FROM skill_versions
       WHERE package_id = $1 AND status = 'published'
       ORDER BY created_at DESC LIMIT 1`,
      [body.packageId],
    );
    if (verRes.rows.length === 0) {
      return c.json({ error: "Package has no published version" }, 400);
    }
    const ver = verRes.rows[0] as {
      id: string;
      version: string;
      content: string | null;
      allowed_tools: unknown; // JSONB array
    };

    // 3. slug 冲突检查
    const existing = await query(
      `SELECT id FROM marketplace_skills WHERE slug = $1`,
      [pkg.slug],
    );
    if (existing.rows.length > 0) {
      return c.json({
        error: `Slug '${pkg.slug}' already exists in worker market. Rename the source package or deprecate the existing worker skill first.`,
      }, 409);
    }

    // 4. 字段转换：JSONB → TEXT[]（pg 不允许直接 cast JSONB to TEXT[]，用 jsonb_array_elements_text）
    //    allowed_tools/tags 都可能是空数组或非数组 JSON，需 defensive 处理
    const safeName = pkg.display_name || pkg.name;
    const toolsArray = Array.isArray(ver.allowed_tools)
      ? (ver.allowed_tools as string[]).filter((t) => typeof t === "string")
      : ["*"];
    const tagsArray = Array.isArray(pkg.tags)
      ? (pkg.tags as string[]).filter((t) => typeof t === "string")
      : [];

    // 5. INSERT 到 marketplace_skills
    const newId = randomUUID();
    await query(
      `INSERT INTO marketplace_skills
        (id, slug, name, description, prompt, tools, model_role,
         anti_hallucination_level, tags, version, submitter_id, reviewer_id,
         review_status, published_at, compatibility,
         source_package_id, source_version_id)
       VALUES ($1, $2, $3, $4, $5, $6, 'main', NULL, $7, $8, $9, $10, 'approved', now(), $11, $12, $13)`,
      [
        newId,
        pkg.slug,
        safeName,
        pkg.description || "",
        ver.content || "",
        toolsArray,
        tagsArray,
        ver.version,
        adminId,
        adminId,
        JSON.stringify({ minVersion: "0.1.0" }),
        pkg.id,
        ver.id,
      ],
    );

    return c.json({
      success: true,
      skill: { id: newId, slug: pkg.slug, name: safeName, version: ver.version },
    });
  });

  // ─── Admin: list all plugins (including pending) ───────────────────────

  app.get("/admin/plugins", async (c) => {
    const { rows } = await query(
      `SELECT id, slug, name, description, version, review_status, download_count, published_at, created_at
       FROM marketplace_plugins ORDER BY created_at DESC`,
    );
    return c.json({ plugins: rows });
  });

  // ─── Admin: approve plugin ─────────────────────────────────────────────

  app.post("/admin/plugins/:id/approve", async (c) => {
    const { id } = c.req.param();
    const { rows } = await query(
      `UPDATE marketplace_plugins
       SET review_status = 'approved', reviewer_id = 'system', published_at = now(), updated_at = now()
       WHERE id = $1 AND review_status = 'pending'
       RETURNING id, slug, name`,
      [id],
    );
    if (rows.length === 0) {
      return c.json({ error: "Plugin not found or not in pending status" }, 404);
    }
    return c.json({ success: true, plugin: rows[0] });
  });

  return app;
}

// ─── Helper ──────────────────────────────────────────────────────────────────

function mapSkillListItem(row: Record<string, unknown>) {
  return {
    slug: row.slug,
    name: row.name,
    description: row.description,
    version: row.version,
    tags: row.tags,
    downloadCount: row.download_count,
    ratingAvg: row.rating_avg,
    reviewCount: row.review_count,
    publishedAt: row.published_at,
    compatibility: row.compatibility,
  };
}

function mapSkillDetail(row: Record<string, unknown>) {
  return {
    id: row.id,
    slug: row.slug,
    name: row.name,
    description: row.description,
    prompt: row.prompt,
    tools: row.tools,
    modelRole: row.model_role,
    antiHallucinationLevel: row.anti_hallucination_level,
    tags: row.tags,
    version: row.version,
    downloadCount: row.download_count,
    ratingAvg: row.rating_avg,
    reviewCount: row.review_count,
    publishedAt: row.published_at,
    compatibility: row.compatibility,
    createdAt: row.created_at,
    updatedAt: row.updated_at,
  };
}
