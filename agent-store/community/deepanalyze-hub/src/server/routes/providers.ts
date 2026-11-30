// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Provider routes — registry metadata + connection test (#22 + #24).
 *
 * GET  /api/v1/providers/registry      → list all known providers
 * GET  /api/v1/providers/registry/:id  → single provider detail
 * GET  /api/v1/providers/types         → provider type options
 * POST /api/v1/providers/test          → test endpoint reachability (#24)
 */

import { Hono } from "hono";
import { getAllProviders, getProviderById, getProviderTypes } from "../../domain/provider-registry.js";
import { jwtAuth } from "../middleware/jwt-auth.js";
import { requirePermission } from "../middleware/require-permission.js";

export function createProviderRoutes(): Hono {
  const app = new Hono();

  app.use("*", jwtAuth);

  // ─── Registry (#22) ──────────────────────────────────────────

  app.get("/registry", requirePermission("config_template:read"), (c) => {
    return c.json({ providers: getAllProviders() });
  });

  app.get("/registry/:id", requirePermission("config_template:read"), (c) => {
    const id = c.req.param("id");
    if (!id) return c.json({ error: "id required" }, 400);
    const provider = getProviderById(id);
    if (!provider) return c.json({ error: "provider not found" }, 404);
    return c.json({ provider });
  });

  app.get("/types", requirePermission("config_template:read"), (c) => {
    return c.json({ types: getProviderTypes() });
  });

  // ─── Test connection (#24) ───────────────────────────────────

  app.post("/test", async (c) => {
    const body = await c.req.json<{
      endpoint?: string;
      apiKey?: string;
      model?: string;
    }>().catch(() => ({}) as { endpoint?: string; apiKey?: string; model?: string });

    if (!body.endpoint || typeof body.endpoint !== "string") {
      return c.json({ ok: false, latency_ms: 0, error: "endpoint required" }, 400);
    }

    let url = body.endpoint.trim().replace(/\/+$/, "");
    if (!url.includes("/models")) {
      url = `${url}/models`;
    }

    const headers: Record<string, string> = { Accept: "application/json" };
    if (body.apiKey) {
      headers["Authorization"] = `Bearer ${body.apiKey}`;
    }

    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 10_000);
    const started = Date.now();
    try {
      const resp = await fetch(url, {
        method: "GET",
        headers,
        signal: controller.signal,
      });
      const latency_ms = Date.now() - started;

      if (!resp.ok) {
        const text = await resp.text().catch(() => "");
        return c.json({
          ok: false,
          latency_ms,
          error: `HTTP ${resp.status}: ${text.slice(0, 200) || resp.statusText}`,
        });
      }

      const data = await resp.json().catch(() => null) as
        | Record<string, unknown>
        | unknown[]
        | null;

      let modelList: Array<Record<string, unknown>>;
      if (Array.isArray(data)) {
        modelList = data as Array<Record<string, unknown>>;
      } else if (data && typeof data === "object") {
        const obj = data as Record<string, unknown>;
        const arr = (obj.data ?? obj.models) as unknown;
        modelList = Array.isArray(arr)
          ? (arr as Array<Record<string, unknown>>)
          : [];
      } else {
        modelList = [];
      }
      const models = modelList
        .map((m: Record<string, unknown>) => (m.id ?? m.model) as unknown)
        .filter((s): s is string => typeof s === "string" && s.length > 0);

      return c.json({ ok: true, latency_ms, models });
    } catch (err) {
      const latency_ms = Date.now() - started;
      const msg = err instanceof Error ? err.message : String(err);
      const error = /abort/i.test(msg) ? "request timed out after 10s" : msg;
      return c.json({ ok: false, latency_ms, error });
    } finally {
      clearTimeout(timeout);
    }
  });

  return app;
}
