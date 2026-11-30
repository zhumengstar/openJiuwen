// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Preview & Anchor API Routes
// Layer preview (raw/structure/abstract), anchor details, and structure map.
// =============================================================================

import { Hono } from "hono";
import { readFile } from "node:fs/promises";
import { join } from "node:path";
import { getRepos } from "../../store/repos/index.js";
import { getPool } from "../../store/pg.js";
import { DisplayResolver } from "../../services/display-resolver.js";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { tenantOf } from "../utils/tenant.js";
import { authBridge } from "../middleware/auth-bridge.js";

export function createPreviewRoutes(): Hono {
  const app = new Hono();

  // 跨派发边界还原认证上下文（SEC-003 M2）：生产装配中本子应用经
  // previewRoutes.fetch(newRequest) 惰性派发（app.ts），user 由派发器总是
  // 覆盖/删除的 x-da-auth-user 头桥接进来，这里在所有路由之前还原——
  // 否则 tenantOf(c) 恒取 default-user，hub 模式 org 用户访问自己的 KB
  // 也 fail-closed 404。authBridge 仅在 c.get("user") 为空时还原：直接
  // 挂载（app.route 测试）下外层 c.set("user") 优先生效。
  app.use("*", authBridge);

  // =====================================================================
  // GET /kbs/:kbId/documents/:docId/preview/:layer
  // Layer preview: raw / structure / abstract
  // =====================================================================

  app.get("/kbs/:kbId/documents/:docId/preview/:layer", async (c) => {
    const { kbId, docId, layer } = c.req.param();
    const repos = await getRepos();

    // SEC-003 M2：租户门禁 —— KB 必须属于认证租户，跨租户 kbId 一律 404
    // （任何 layer 的读盘/枚举都在门禁之后）
    const tenant = repos.forTenant(tenantOf(c));
    const kb = await tenant.knowledgeBase.get(kbId);
    if (!kb) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    // SEC-003 M2（终审遗留）：doc 级门禁 —— KB 门只看 URL kbId，docId 与 kbId
    // 无绑定，跨租户 docId 可借自有 kbId 越门读 L0/L1。doc 先经基类解析，再按
    // doc.kb_id 过 KB 血缘门（形状对齐 knowledge.ts 的 expand 门）；doc 解析
    // 不到时保持既有下游行为，不新增"doc 不存在"错误（避免存在性 oracle）。
    const doc = await repos.document.getById(docId);
    if (doc) {
      const docKb = await tenant.knowledgeBase.get(doc.kb_id);
      if (!docKb) {
        return c.json({ error: "Document not found" }, 404);
      }
    }

    switch (layer) {
      case "raw": {
        try {
          const rawPath = join(DEEPANALYZE_CONFIG.dataDir, "wiki", kbId, "documents", docId, "raw", "docling.json");
          const rawJson = await readFile(rawPath, "utf-8");
          const parsed = JSON.parse(rawJson);
          const elementCount = countElements(parsed);
          return c.json({ content: parsed, summary: { elementCount } });
        } catch {
          return c.json({ error: "Raw data not found" }, 404);
        }
      }

      case "structure": {
        const chunkId = c.req.query("chunkId");
        if (chunkId) {
          const page = await repos.wikiPage.getById(chunkId);
          if (!page) { return c.json({ error: "Chunk not found" }, 404); }
          // SEC-003 M2（终审遗留）：page 级门禁 —— chunkId 同样与 URL kbId 无
          // 绑定，按 page.kb_id 过 KB 血缘门（形状对齐 knowledge.ts 的 expand
          // 门）；不可见时与"分块不存在"同形态 404，不新增存在性 oracle。
          const pageKb = await tenant.knowledgeBase.get(page.kb_id);
          if (!pageKb) { return c.json({ error: "Chunk not found" }, 404); }
          const anchors = await repos.anchor.getByStructurePageId(chunkId);
          return c.json({ chunk: page, anchors });
        }

        // List all structure pages for this document (matches structure_md and structure_dt)
        const pages = await repos.wikiPage.getManyByDocAndTypePrefix(docId, "structure");
        const summaries = pages.map((p) => ({
          id: p.id,
          title: p.title,
          sectionPath: p.metadata?.sectionPath,
          anchorIds: p.metadata?.anchorIds,
          pageRange: p.metadata?.pageRange ?? p.metadata?.timeRange,
          hasTable: Array.isArray(p.metadata?.elementTypes) && (p.metadata?.elementTypes as string[]).includes("table"),
          hasImage: Array.isArray(p.metadata?.elementTypes) && (p.metadata?.elementTypes as string[]).includes("image"),
          modality: p.metadata?.modality,
        }));
        return c.json({ chunks: summaries });
      }

      case "abstract": {
        const page = await repos.wikiPage.getByDocAndType(docId, "abstract");
        if (!page) { return c.json({ error: "Abstract not found" }, 404); }
        return c.json({
          content: page.content,
          metadata: {
            documentType: page.metadata?.documentType,
            tags: page.metadata?.tags,
            keyDates: page.metadata?.keyDates,
            toc: page.metadata?.toc,
          },
        });
      }

      default:
        return c.json({ error: `Invalid layer: ${layer}` }, 400);
    }
  });

  // =====================================================================
  // GET /anchors/:anchorId
  // Anchor detail: definition + structure snippet + raw context
  // =====================================================================

  app.get("/anchors/:anchorId", async (c) => {
    const { anchorId } = c.req.param();
    const repos = await getRepos();

    const anchor = await repos.anchor.getById(anchorId);
    if (!anchor) { return c.json({ error: "Anchor not found" }, 404); }

    // SEC-003 M2：租户门禁 —— 锚点按 kb_id 血缘归属过租户门：
    // anchor 本身无租户列，先解析锚点，再以 anchor.kb_id 查租户可见性，
    // 不可见一律 404（fail-closed），任何 snippet/raw 读取都在门禁之后。
    // 终审遗留：404 形态与"锚点不存在"分支统一 —— 回 "Knowledge base not
    // found" 会构成跨租户锚点存在性 oracle。
    const tenant = repos.forTenant(tenantOf(c));
    const anchorKb = await tenant.knowledgeBase.get(anchor.kb_id);
    if (!anchorKb) {
      return c.json({ error: "Anchor not found" }, 404);
    }

    // Structure layer snippet
    let structureSnippet: string | null = null;
    if (anchor.structure_page_id) {
      const page = await repos.wikiPage.getById(anchor.structure_page_id);
      if (page) {
        structureSnippet = extractSnippet(page.content, anchor.content_preview ?? "");
      }
    }

    // Raw layer context
    let rawContext: unknown = null;
    if (anchor.raw_json_path) {
      try {
        const rawPath = join(DEEPANALYZE_CONFIG.dataDir, "wiki", anchor.kb_id, "documents", anchor.doc_id, "raw", "docling.json");
        const rawJson = JSON.parse(await readFile(rawPath, "utf-8"));
        rawContext = resolveJsonPointer(rawJson, anchor.raw_json_path);
      } catch {
        // Raw file not found or path invalid
      }
    }

    // Display names
    const displayResolver = new DisplayResolver();
    const displayInfo = await displayResolver.resolve(anchor.doc_id);

    return c.json({
      anchor,
      structureSnippet,
      rawContext,
      display: displayInfo,
    });
  });

  // =====================================================================
  // GET /kbs/:kbId/documents/:docId/structure-map
  // Flat list of all structure chunks with anchors (for navigation sidebar)
  // =====================================================================

  app.get("/kbs/:kbId/documents/:docId/structure-map", async (c) => {
    const { kbId, docId } = c.req.param();
    const repos = await getRepos();

    // SEC-003 M2：租户门禁 —— KB 必须属于认证租户，跨租户 kbId 一律 404
    // （结构图枚举在门禁之后）
    const tenant = repos.forTenant(tenantOf(c));
    const kb = await tenant.knowledgeBase.get(kbId);
    if (!kb) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    // SEC-003 M2（终审遗留）：doc 级门禁 —— 同 preview/:layer，docId 与 URL
    // kbId 无绑定，按 doc.kb_id 过 KB 血缘门（不可见 404），结构图/锚点枚举
    // 在门禁之后；doc 解析不到时保持既有下游行为，不新增存在性 oracle。
    const doc = await repos.document.getById(docId);
    if (doc) {
      const docKb = await tenant.knowledgeBase.get(doc.kb_id);
      if (!docKb) {
        return c.json({ error: "Document not found" }, 404);
      }
    }

    const pages = await repos.wikiPage.getManyByDocAndTypePrefix(docId, "structure");
    const anchors = await repos.anchor.getByDocId(docId);

    const map = pages.map((page) => ({
      id: page.id,
      title: page.title,
      sectionPath: page.metadata?.sectionPath,
      pageRange: page.metadata?.pageRange ?? page.metadata?.timeRange,
      modality: page.metadata?.modality,
      anchors: anchors
        .filter((a) => a.structure_page_id === page.id)
        .map((a) => ({
          id: a.id,
          type: a.element_type,
          preview: a.content_preview,
          lineStart: a.line_start,
          sectionTitle: a.section_title,
        })),
    }));

    return c.json({ structureMap: map });
  });

  // =====================================================================
  // GET /evidence/:anchorId
  // Evidence preview: returns preview data for an evidence anchor
  // =====================================================================

  app.get("/evidence/:anchorId", async (c) => {
    const { anchorId } = c.req.param();
    const repos = await getRepos();

    let anchor = await repos.anchor.getById(anchorId);

    // Fallback: fuzzy match (short UUID prefix + tolerant element_type)
    if (!anchor) {
      anchor = await repos.anchor.getByFuzzyId(anchorId);
    }

    if (!anchor) {
      // Extract docId from anchorId for client-side fallback navigation.
      // #367(2): also return the doc's kb_id — most evidence link patterns
      // carry no kbId, so the frontend needs this to select the right KB for
      // the document-mode fallback preview.
      const fallback = await resolveDocIdPrefix(repos, anchorId);
      if (fallback) {
        // SEC-003 M2（fail-closed）：fallback 会披露 docId/kbId（跨租户文档
        // 的存在性信息），披露前同样过租户门——KB 不可见时不回传 fallback
        // 信息，响应形态与"锚点不存在"完全一致。
        const tenant = repos.forTenant(tenantOf(c));
        const fallbackKb = await tenant.knowledgeBase.get(fallback.kbId);
        if (!fallbackKb) {
          return c.json({ error: "Anchor not found", anchorId }, 404);
        }
        return c.json({
          error: "Anchor not found",
          fallbackDocId: fallback.docId,
          fallbackKbId: fallback.kbId,
          anchorId,
        }, 404);
      }
      return c.json({ error: "Anchor not found", anchorId }, 404);
    }

    // SEC-003 M2：租户门禁 —— 锚点按 kb_id 血缘归属过租户门（不可见 404）。
    // 本路径是 /api/files 媒体 URL 的发出口（image/audio/video 的
    // imageUrl/mediaUrl 由 anchor.kb_id 拼出），门禁必须在其之前。
    // 终审遗留：404 形态与"锚点不存在"（含 #367 fallback 分支）统一 ——
    // 回 "Knowledge base not found" 会构成跨租户锚点存在性 oracle。
    const tenant = repos.forTenant(tenantOf(c));
    const anchorKb = await tenant.knowledgeBase.get(anchor.kb_id);
    if (!anchorKb) {
      return c.json({ error: "Anchor not found", anchorId }, 404);
    }

    const displayResolver = new DisplayResolver();
    const displayInfo = await displayResolver.resolve(anchor.doc_id);

    const baseResult: Record<string, unknown> = {
      anchor,
      kbId: anchor.kb_id,
      docId: anchor.doc_id,
      display: { originalName: displayInfo.originalName, kbName: displayInfo.kbName },
    };

    switch (anchor.element_type) {
      case "image": {
        baseResult.previewType = "image";
        baseResult.imageUrl = `/api/files/${anchor.kb_id}/documents/${anchor.doc_id}/original`;
        baseResult.imageCaption = anchor.content_preview || anchor.section_title || "";
        return c.json(baseResult);
      }

      case "table": {
        baseResult.previewType = "table";
        if (anchor.structure_page_id) {
          const page = await repos.wikiPage.getById(anchor.structure_page_id);
          if (page) {
            const tableData = parseTableFromContent(page.content, anchor.element_index);
            baseResult.tableData = tableData;
          }
        }
        if (!baseResult.tableData) {
          baseResult.tableData = { headers: [], rows: [], highlightRowIndex: anchor.element_index, caption: anchor.section_title };
        }
        return c.json(baseResult);
      }

      case "audio":
      case "video": {
        baseResult.previewType = anchor.element_type;
        baseResult.mediaUrl = `/api/files/${anchor.kb_id}/documents/${anchor.doc_id}/original`;
        return c.json(baseResult);
      }

      default: {
        // text, paragraph, heading, etc.
        baseResult.previewType = "document";
        if (anchor.structure_page_id) {
          const page = await repos.wikiPage.getById(anchor.structure_page_id);
          if (page) {
            baseResult.sectionContent = page.content;
            baseResult.sectionTitle = anchor.section_title || page.title || "";
          }
        }
        // Fallback: load L1 content by docId when anchor has no structure_page_id
        // or when the structure page was not found
        if (!baseResult.sectionContent && anchor.doc_id) {
          for (const pt of ["structure_md", "structure_dt", "structure", "overview"]) {
            const page = await repos.wikiPage.getByDocAndType(anchor.doc_id, pt);
            if (page?.content) {
              baseResult.sectionContent = page.content;
              baseResult.sectionTitle = (baseResult.sectionTitle as string) || page.title || "";
              break;
            }
          }
        }
        baseResult.highlightText = anchor.content_preview || "";
        baseResult.lineStart = anchor.line_start ?? null;
        return c.json(baseResult);
      }
    }
  });

  return app;
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/**
 * Parse a table from markdown content at the given table index.
 * Returns headers, rows, and highlightRowIndex.
 */
function parseTableFromContent(content: string, tableIndex: number): {
  headers: string[];
  rows: string[][];
  highlightRowIndex?: number;
  caption?: string;
} {
  const lines = content.split("\n");
  const tables: { headers: string[]; rows: string[][]; startLine: number }[] = [];

  let i = 0;
  while (i < lines.length) {
    // Look for a separator line (|---|---| pattern) which marks a table
    if (/^\|?\s*[-:]+[-|\s:]*$/.test(lines[i].trim())) {
      // The line above should be the header
      if (i > 0 && lines[i - 1].includes("|")) {
        const headerLine = lines[i - 1];
        const headers = headerLine.split("|").map((c) => c.trim()).filter(Boolean);
        const rows: string[][] = [];
        let j = i + 1;
        while (j < lines.length && lines[j].includes("|")) {
          const rowCells = lines[j].split("|").map((c) => c.trim()).filter(Boolean);
          // Only add if it's not a separator line
          if (!/^\|?\s*[-:]+[-|\s:]*$/.test(lines[j].trim())) {
            rows.push(rowCells);
          }
          j++;
        }
        tables.push({ headers, rows, startLine: i - 1 });
        i = j;
        continue;
      }
    }
    i++;
  }

  if (tables.length === 0) {
    return { headers: [], rows: [], highlightRowIndex: tableIndex };
  }

  const targetTable = tables[Math.min(tableIndex, tables.length - 1)];
  return {
    headers: targetTable.headers,
    rows: targetTable.rows,
    highlightRowIndex: tableIndex >= targetTable.rows.length ? undefined : tableIndex,
  };
}

function countElements(obj: unknown): number {
  if (!obj || typeof obj !== "object") { return 0; }
  const o = obj as Record<string, unknown>;
  if (Array.isArray(o["main-text"])) { return (o["main-text"] as unknown[]).length; }
  if (Array.isArray(o["body"])) { return (o["body"] as unknown[]).length; }
  return Object.keys(o).length;
}

function extractSnippet(content: string, preview: string): string {
  if (!preview) { return content.slice(0, 200); }
  const idx = content.indexOf(preview);
  if (idx === -1) { return content.slice(0, 200); }
  const start = Math.max(0, idx - 50);
  const end = Math.min(content.length, idx + preview.length + 50);
  return content.slice(start, end);
}

function resolveJsonPointer(obj: unknown, pointer: string): unknown {
  if (!pointer || pointer === "#") { return obj; }
  const path = pointer.startsWith("#/") ? pointer.slice(2).split("/") : pointer.split("/");
  let current: unknown = obj;
  for (const key of path) {
    if (current && typeof current === "object") {
      current = (current as Record<string, unknown>)[key];
    } else {
      return null;
    }
  }
  return current;
}

/**
 * Extract docId from anchorId and try to resolve short UUID prefix to full UUID.
 * AnchorId format: "{docId}:{elementType}:{index}".
 * Returns the full docId plus its kb_id if the document exists, null otherwise.
 */
async function resolveDocIdPrefix(
  _repos: Awaited<ReturnType<typeof getRepos>>,
  anchorId: string,
): Promise<{ docId: string; kbId: string } | null> {
  const colonIdx = anchorId.indexOf(':');
  const rawPrefix = colonIdx > 0 ? anchorId.slice(0, colonIdx) : anchorId;
  if (!rawPrefix) { return null; }

  // Always verify the document actually exists before returning a fallback
  try {
    const pool = await getPool();

    // If it's a full UUID (36 chars), do exact match
    if (rawPrefix.length === 36) {
      const { rows } = await pool.query(
        'SELECT id, kb_id FROM documents WHERE id = $1 LIMIT 1',
        [rawPrefix],
      );
      if (rows.length > 0) { return { docId: rows[0].id, kbId: rows[0].kb_id }; }
      return null; // Full UUID but no matching document — hallucinated
    }

    // Short UUID prefix: LIKE match
    const { rows } = await pool.query(
      'SELECT id, kb_id FROM documents WHERE id::text LIKE $1 LIMIT 1',
      [`${rawPrefix}%`],
    );
    if (rows.length > 0) { return { docId: rows[0].id, kbId: rows[0].kb_id }; }
  } catch {
    // DB lookup failed
  }

  // No matching document found — do not return a fake fallback
  return null;
}
