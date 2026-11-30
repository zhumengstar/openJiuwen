// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Config management routes.
 *
 * GET  /api/v1/config/recommended  — Get recommended config for Workers
 * GET  /api/v1/config/versions     — Get config version info
 * POST /api/v1/config              — Create a new config version (admin)
 * GET  /api/v1/config/list         — List all config versions (admin)
 */

import { Hono } from "hono";
import { query } from "../../store/pg.js";
import { workerAuth } from "../middleware/worker-auth.js";
import { jwtAuth } from "../middleware/jwt-auth.js";
import type { RecommendedConfig, ConfigVersionInfo } from "../../types/index.js";

export function createConfigRoutes(): Hono {
  const app = new Hono();

  // ─── Get recommended config (Worker calls this) ────────────────────────
  // Returns the is_active version, or the latest if no version is marked active.

  app.get("/recommended", workerAuth, async (c) => {
    const { rows } = await query<{
      version: string;
      config_data: RecommendedConfig;
      created_at: string;
    }>(
      `SELECT version, config_data, created_at
       FROM config_versions
       WHERE scope = 'global'
       ORDER BY is_active DESC, created_at DESC
       LIMIT 1`,
    );

    if (rows.length === 0) {
      return c.json({ available: false, message: "No recommended config available" });
    }

    const row = rows[0];
    return c.json({
      ...row.config_data,
      version: row.version,
      updatedAt: row.created_at,
    });
  });

  // ─── Get config version info (lightweight check) ───────────────────────

  app.get("/versions", workerAuth, async (c) => {
    const { rows } = await query<{
      version: string;
      created_at: string;
      description: string | null;
    }>(
      `SELECT version, created_at, description
       FROM config_versions
       WHERE scope = 'global'
       ORDER BY created_at DESC
       LIMIT 1`,
    );

    if (rows.length === 0) {
      return c.json({ available: false });
    }

    const info: ConfigVersionInfo = {
      latestVersion: rows[0].version,
      updatedAt: rows[0].created_at,
      description: rows[0].description || undefined,
    };
    return c.json({ available: true, ...info });
  });

  // ─── Create new config version (admin) ─────────────────────────────────

  app.post("/", jwtAuth, async (c) => {
    const body = await c.req.json<{
      version: string;
      configData: RecommendedConfig;
      description?: string;
    }>();

    if (!body.version || !body.configData) {
      return c.json({ error: "version and configData are required" }, 400);
    }

    // New version becomes the active one; deactivate all others
    await query(`UPDATE config_versions SET is_active = false WHERE scope = 'global'`);
    // #51: Use authenticated user ID instead of hardcoded 'system'
    const createdBy = (c.get("userId") as string) || "system";

    await query(
      `INSERT INTO config_versions (version, scope, config_data, description, created_by, is_active)
       VALUES ($1, 'global', $2, $3, $4, true)`,
      [body.version, JSON.stringify(body.configData), body.description || null, createdBy],
    );

    return c.json({
      success: true,
      version: body.version,
      message: "Config version created",
    });
  });

  // ─── List all config versions ──────────────────────────────────────────

  app.get("/list", jwtAuth, async (c) => {
    const { rows } = await query(
      `SELECT id, version, scope, description, created_by, created_at, is_active
       FROM config_versions ORDER BY created_at DESC LIMIT 50`,
    );
    return c.json({ versions: rows });
  });

  // ─── Activate a historical version (admin) ────────────────────────────
  // Marks a specific version as is_active=true, deactivating all others.
  // Workers will sync this version instead of the latest.

  app.post("/:version/activate", jwtAuth, async (c) => {
    const version = c.req.param("version");

    // Check version exists
    const { rows } = await query(
      `SELECT id FROM config_versions WHERE version = $1 AND scope = 'global'`,
      [version],
    );
    if (rows.length === 0) {
      return c.json({ error: `Version "${version}" not found` }, 404);
    }

    // Deactivate all, activate selected
    await query(`UPDATE config_versions SET is_active = false WHERE scope = 'global'`);
    await query(`UPDATE config_versions SET is_active = true WHERE version = $1 AND scope = 'global'`, [version]);

    return c.json({ success: true, version, message: `Version ${version} activated. Workers will sync this version.` });
  });

  return app;
}
