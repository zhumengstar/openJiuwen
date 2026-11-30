// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/src/server/routes/endpoints.ts
//
// Phase 3 Task 7: GET /api/v1/endpoints — heartbeat-synced endpoint catalog.
//
// Returns a filtered list of worker_endpoints rows (snake_case in DB) mapped
// to camelCase JSON for the HTTP response. Protected by endpoint:read.
import { Hono } from "hono";
import { jwtAuth } from "../middleware/jwt-auth.js";
import { requirePermission } from "../middleware/require-permission.js";
import { queryEndpoints, type EndpointRow } from "../../domain/worker-endpoints.js";

const VALID_MODULES = ["embedding", "asr", "ocr", "mineru", "docling", "vlm", "other"];
const VALID_HEALTH = ["healthy", "unhealthy", "unknown", "any"];

export function createEndpointRoutes(): Hono {
  const router = new Hono();
  router.use("*", jwtAuth, requirePermission("endpoint:read"));

  router.get("/", async (c) => {
    const moduleParam = c.req.query("module");
    const hostId = c.req.query("host_id");
    const excludeWorkerId = c.req.query("exclude_worker_id");
    const health = c.req.query("health") ?? "any";
    const limitRaw = c.req.query("limit");

    // ── Query param validation ───────────────────────────────────────────
    if (moduleParam !== undefined && !VALID_MODULES.includes(moduleParam)) {
      return c.json(
        { error: `invalid module, must be one of ${VALID_MODULES.join(",")}` },
        400,
      );
    }
    if (!VALID_HEALTH.includes(health)) {
      return c.json({ error: "invalid health" }, 400);
    }
    const limit = limitRaw !== undefined ? parseInt(limitRaw, 10) : undefined;
    if (limit !== undefined && Number.isNaN(limit)) {
      return c.json({ error: "invalid limit" }, 400);
    }

    // ── Query DB (snake_case rows) ───────────────────────────────────────
    const rows: EndpointRow[] = await queryEndpoints({
      module: moduleParam || undefined,
      hostId: hostId || undefined,
      excludeWorkerId: excludeWorkerId || undefined,
      health: health as "healthy" | "unhealthy" | "unknown" | "any",
      limit,
    });

    // ── Map snake_case DB row → camelCase JSON response ──────────────────
    return c.json({
      endpoints: rows.map((r) => ({
        id: r.id,
        workerId: r.worker_id,
        hostId: r.host_id,
        module: r.module,
        endpointUrl: r.endpoint_url,
        healthUrl: r.health_url,
        isLocalGpu: r.is_local_gpu,
        memoryUsedMb: r.memory_used_mb,
        deviceId: r.device_id,
        modelName: r.model_name,
        remoteFallback: r.remote_fallback,
        healthStatus: r.health_status,
        lastChecked: r.last_checked,
        lastHeartbeat: r.last_heartbeat,
      })),
    });
  });

  return router;
}
