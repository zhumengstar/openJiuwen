// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 合入 923 版本原文件访问路由（/api/files）

// =============================================================================
// src/server/routes/files.ts
// Original-file serving routes. Mounted at /api/files.
// Auth: enforced by the global auth middleware (local mode additionally
// accepts ?token= for this path — <img>/<video> tags cannot set headers).
// =============================================================================

import { Hono } from "hono";
import { readFile } from "node:fs/promises";
import { resolve, extname } from "node:path";
import { getRepos } from "../../store/repos/index.js";
import { tenantOf } from "../utils/tenant.js";

// Simple MIME type lookup (avoids extra dependency)
const MIME_TYPES: Record<string, string> = {
  ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".gif": "image/gif",
  ".webp": "image/webp", ".svg": "image/svg+xml", ".bmp": "image/bmp",
  ".pdf": "application/pdf", ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  ".mp3": "audio/mpeg", ".wav": "audio/wav", ".ogg": "audio/ogg",
  ".mp4": "video/mp4", ".avi": "video/x-msvideo", ".mov": "video/quicktime",
  ".txt": "text/plain", ".csv": "text/csv", ".html": "text/html",
};

export function createFileRoutes(): Hono {
  const app = new Hono();

  // GET /api/files/:kbId/documents/:docId/original — stream the uploaded
  // original file. The :kbId segment must match the document's actual KB
  // (SEC-008): without the check, any authenticated caller who knows a docId
  // can fetch the original file regardless of which KB it belongs to.
  // SEC-003 M2：租户门禁先行 —— KB 必须属于认证租户（与 knowledge.ts 的
  // /kbs/:kbId/documents/:docId/download 下载门同模式）。本路径经 app.route
  // 挂载（/api/files），authMiddleware 的 user 直接可用；local 模式的 ?token=
  // 认证也在该中间件完成，门禁读其结果（无 orgId → default-user）。
  app.get("/:kbId/documents/:docId/original", async (c) => {
    const { kbId, docId } = c.req.param();
    try {
      const repos = await getRepos();

      // SEC-003 M2：租户门禁 —— KB 必须属于认证租户，跨租户 kbId 一律 404
      const tenant = repos.forTenant(tenantOf(c));
      const kb = await tenant.knowledgeBase.get(kbId);
      if (!kb) {
        return c.json({ error: "Knowledge base not found" }, 404);
      }

      const doc = await repos.document.getById(docId);
      if (!doc) return c.json({ error: "Document not found" }, 404);

      if (doc.kb_id !== kbId) {
        return c.json({ error: "Document not found" }, 404);
      }

      const filePath = doc.file_path;
      if (!filePath) return c.json({ error: "File path not available" }, 404);

      const fullPath = resolve(filePath);
      const data = await readFile(fullPath);

      const ext = extname(fullPath).toLowerCase();
      const mimeType = MIME_TYPES[ext] || "application/octet-stream";

      return new Response(data, {
        headers: {
          "Content-Type": mimeType,
          "Content-Length": data.length.toString(),
          "Cache-Control": "private, max-age=3600",
        },
      });
    } catch {
      return c.json({ error: "File not found" }, 404);
    }
  });

  return app;
}
