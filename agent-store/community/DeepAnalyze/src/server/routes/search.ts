// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - Unified Search API Routes
// Multi-level (L0/L1/L2) search with keyword highlighting and entity discovery.
// =============================================================================

import { Hono } from "hono";
import type { Retriever, SearchMode } from "../../wiki/retriever.js";
import { authBridge } from "../middleware/auth-bridge.js";
import { logErrorOutput } from '../../utils/logger.js';


// ---------------------------------------------------------------------------
// Route factory
// ---------------------------------------------------------------------------

export function createSearchRoutes(
  getRetriever: () => Promise<Retriever>,
): Hono {
  const app = new Hono();

  // 跨派发边界还原认证上下文（SEC-003 M2）：生产装配中本子应用经
  // searchRoutes.fetch(newRequest) 惰性派发（app.ts，根路径与子路径两个
  // 派发器），user 由派发器总是覆盖/删除的 x-da-auth-user 头桥接进来，
  // 这里在所有路由之前还原——否则 tenantOf(c) 恒取 default-user，未指定
  // kbIds 时的默认 KB 枚举坍缩到 default-user 租户。authBridge 仅在
  // c.get("user") 为空时还原：直接挂载（app.route 测试）下外层
  // c.set("user") 优先生效。
  app.use("*", authBridge);

  // =====================================================================
  // GET / - Search API root (API discoverability)
  // =====================================================================

  app.get("/", (c) => {
    return c.json({
      status: "ok",
      message: "Unified Search API",
      endpoints: [
        "GET /knowledge/:kbId/search?query=...&topK=...&levels=L0,L1,L2&includeEntities=true&docId=...&mode=hybrid",
        "GET /knowledge/search?query=...&kbIds=...&topK=...&levels=L0,L1,L2&mode=hybrid",
      ],
    });
  });

  // =====================================================================
  // GET /knowledge/search - Cross-KB search
  // =====================================================================

  app.get("/knowledge/search", async (c) => {
    const query = decodeURIComponent(
      c.req.query("query") || c.req.query("q") || "",
    );
    const topK = parseInt(c.req.query("topK") || "10", 10);
    const kbIdsParam = c.req.query("kbIds");
    const levelsParam = c.req.query("levels");
    const modeParam = c.req.query("mode");

    if (!query.trim()) {
      return c.json(
        { error: "query parameter is required (use ?query=... or ?q=...)" },
        400,
      );
    }

    // Resolve KB IDs
    let kbIds: string[];
    if (kbIdsParam) {
      kbIds = kbIdsParam.split(",").map((s) => s.trim()).filter(Boolean);
    } else {
      // Default to all knowledge bases
      try {
        const { getRepos } = await import("../../store/repos/index.js");
        const { tenantOf } = await import("../utils/tenant.js");
        const repos = await getRepos();
        const allKbs = await repos.forTenant(tenantOf(c)).knowledgeBase.list();
        kbIds = allKbs.map((kb) => kb.id);
      } catch {
        return c.json({ error: "Failed to list knowledge bases" }, 500);
      }
    }

    if (kbIds.length === 0) {
      return c.json({ results: {}, totalFound: 0 });
    }

    try {
      const retriever = await getRetriever();
      const requestedLevels = levelsParam
        ? levelsParam.split(",").map((l) => l.trim())
        : ["L0", "L1", "L2"];

      const result = await retriever.searchByLevels(query, kbIds, {
        topK,
        levels: requestedLevels,
        mode: modeParam as SearchMode | undefined,
      });

      const filtered: Record<string, unknown> = {};
      if (requestedLevels.includes("L0")) { filtered.L0 = result.L0; }
      if (requestedLevels.includes("L1")) { filtered.L1 = result.L1; }
      if (requestedLevels.includes("L2")) { filtered.L2 = result.L2; }

      return c.json({
        query,
        kbIds,
        results: filtered,
        totalFound:
          (requestedLevels.includes("L0") ? (result.L0?.length ?? 0) : 0) +
          (requestedLevels.includes("L1") ? (result.L1?.length ?? 0) : 0) +
          (requestedLevels.includes("L2") ? (result.L2?.length ?? 0) : 0),
      });
    } catch (err) {
      logErrorOutput("[Search] Cross-KB search failed:", err);
      return c.json(
        {
          error: "Search failed",
          detail: err instanceof Error ? err.message : String(err),
        },
        500,
      );
    }
  });

  // =====================================================================
  // GET /knowledge/:kbId/search - Multi-level search with highlighting
  // =====================================================================

  app.get("/knowledge/:kbId/search", async (c) => {
    const kbId = c.req.param("kbId");
    const query = decodeURIComponent(
      c.req.query("query") || c.req.query("q") || "",
    );
    const topK = parseInt(c.req.query("topK") || "10", 10);
    const levelsParam = c.req.query("levels"); // e.g. "L0,L1" or "L0"
    const includeEntities = c.req.query("includeEntities") === "true";
    const docId = c.req.query("docId") || undefined;
    const modeParam = c.req.query("mode");

    if (!query.trim()) {
      return c.json(
        { error: "query parameter is required (use ?query=... or ?q=...)" },
        400,
      );
    }

    try {
      const retriever = await getRetriever();

      const requestedLevels = levelsParam
        ? levelsParam.split(",").map((l) => l.trim())
        : ["L0", "L1", "L2"];

      const result = await retriever.searchByLevels(query, [kbId], {
        topK,
        includeEntities,
        docId,
        levels: requestedLevels,
        mode: modeParam as SearchMode | undefined,
      });

      // Filter by requested levels if specified

      const filtered: Record<string, unknown> = {};
      if (requestedLevels.includes("L0")) { filtered.L0 = result.L0; }
      if (requestedLevels.includes("L1")) { filtered.L1 = result.L1; }
      if (requestedLevels.includes("L2")) { filtered.L2 = result.L2; }

      // Only include entities if requested
      if (includeEntities) {
        filtered.entities = result.entities;
      }

      return c.json({
        query,
        kbId,
        results: filtered,
        totalFound:
          (requestedLevels.includes("L0") ? (result.L0?.length ?? 0) : 0) +
          (requestedLevels.includes("L1") ? (result.L1?.length ?? 0) : 0) +
          (requestedLevels.includes("L2") ? (result.L2?.length ?? 0) : 0),
      });
    } catch (err) {
      logErrorOutput("[Search] Multi-level search failed:", err);
      return c.json(
        {
          error: "Search failed",
          detail: err instanceof Error ? err.message : String(err),
        },
        500,
      );
    }
  });

  return app;
}
