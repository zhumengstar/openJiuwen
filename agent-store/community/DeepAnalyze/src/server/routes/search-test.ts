// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Search Test API Routes
// Compare different search methods (vector, BM25, grep) with RRF fusion.
// =============================================================================

import { Hono } from "hono";
import { getRepos } from "../../store/repos/index.js";
import { getEmbeddingManager } from "../../models/embedding.js";
import { DisplayResolver } from "../../services/display-resolver.js";
import { tenantOf } from "../utils/tenant.js";
import { authBridge } from "../middleware/auth-bridge.js";

interface SearchTestRequest {
  query: string;
  kbIds: string[];
  docIds?: string[];
  methods: ("vector" | "bm25" | "grep")[];
  layer: "abstract" | "structure";
  topK: number;
}

export function createSearchTestRoutes(): Hono {
  const app = new Hono();

  // 跨派发边界还原认证上下文（SEC-003 M2）：生产装配中本子应用经
  // searchTestRoutes.fetch(newRequest) 惰性派发（app.ts），user 由派发器
  // 总是覆盖/删除的 x-da-auth-user 头桥接进来，这里在所有路由之前还原——
  // 否则 tenantOf(c) 恒取 default-user，hub 模式 org 用户提交自己的 kbIds
  // 也全部 fail-closed 404。authBridge 仅在 c.get("user") 为空时还原：
  // 直接挂载（app.route 测试）下外层 c.set("user") 优先生效。
  app.use("*", authBridge);

  // =====================================================================
  // POST /test - Execute search with multiple methods and fuse results
  // =====================================================================

  app.post("/test", async (c) => {
    const body = await c.req.json<SearchTestRequest>();
    const { query, methods, layer, topK } = body;
    const repos = await getRepos();

    // SEC-003 M2：租户门禁 —— 客户端提交的 kbIds 先逐个过租户可见性过滤
    // （tenant.knowledgeBase.get），不可见的剔除后才进任何搜索方法；
    // 全部不可见（含空/缺省 kbIds，fail-closed）→ 404，不执行任何搜索。
    const tenant = repos.forTenant(tenantOf(c));
    const requestedKbIds = Array.isArray(body.kbIds) ? body.kbIds : [];
    const kbIds: string[] = [];
    for (const id of requestedKbIds) {
      const kb = await tenant.knowledgeBase.get(id);
      if (kb) { kbIds.push(id); }
    }
    if (kbIds.length === 0) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    const results: Record<string, SearchResultItem[]> = {};

    // Execute each method independently
    if (methods.includes("vector")) {
      try {
        const embeddingManager = getEmbeddingManager();
        const queryVector = await embeddingManager.embed(query);
        const vectorResults = await repos.vectorSearch.searchByVector(queryVector.embedding, kbIds, {
          topK,
          pageTypes: [layer],
        });
        results.vector = vectorResults.map((r) => ({
          pageId: r.page_id,
          docId: r.doc_id ?? "",
          title: r.title,
          score: r.similarity,
          snippet: r.text_chunk?.slice(0, 200),
        }));
      } catch {
        results.vector = [];
      }
    }

    if (methods.includes("bm25")) {
      try {
        const ftsResults = await repos.ftsSearch.searchByText(query, kbIds, { topK });
        results.bm25 = ftsResults.map((r) => ({
          pageId: r.id,
          docId: r.doc_id ?? "",
          title: r.title,
          score: r.rank,
        }));
      } catch {
        results.bm25 = [];
      }
    }

    if (methods.includes("grep")) {
      // Grep search: return empty for now (needs file system access)
      results.grep = [];
    }

    // RRF fusion if multiple methods
    let fused: SearchResultItem[] | null = null;
    if (methods.length > 1) {
      fused = reciprocalRankFusion(results, topK);
    }

    // Inject display names
    const displayResolver = new DisplayResolver();
    const allDocIds = new Set<string>();
    Object.values(results).forEach((arr) =>
      arr.forEach((r) => { if (r.docId) { allDocIds.add(r.docId); } }),
    );
    const displayMap = await displayResolver.resolveBatch([...allDocIds]);

    const enrich = (r: SearchResultItem) => ({
      ...r,
      originalName: displayMap[r.docId]?.originalName ?? r.docId,
      kbName: displayMap[r.docId]?.kbName ?? "",
    });

    return c.json({
      results: Object.fromEntries(
        Object.entries(results).map(([k, v]) => [k, v.map(enrich)]),
      ),
      fused: fused?.map(enrich) ?? null,
    });
  });

  return app;
}

// ---------------------------------------------------------------------------
// Types & Helpers
// ---------------------------------------------------------------------------

interface SearchResultItem {
  pageId: string;
  docId: string;
  title: string;
  score: number;
  snippet?: string;
  rrfScore?: number;
}

function reciprocalRankFusion(
  results: Record<string, SearchResultItem[]>,
  topK: number,
  k = 60,
): SearchResultItem[] {
  const scores = new Map<string, { item: SearchResultItem; score: number }>();

  for (const items of Object.values(results)) {
    items.forEach((item, rank) => {
      const key = item.pageId;
      const prev = scores.get(key);
      const rrfScore = 1 / (k + rank + 1);
      if (prev) {
        prev.score += rrfScore;
      } else {
        scores.set(key, { item, score: rrfScore });
      }
    });
  }

  return [...scores.values()]
    .sort((a, b) => b.score - a.score)
    .slice(0, topK)
    .map(({ item, score }) => ({ ...item, rrfScore: score }));
}
