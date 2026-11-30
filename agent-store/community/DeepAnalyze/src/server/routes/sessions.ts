import { cancelDeletedSessionExecutions, deleteSessionOwnedData, retrySessionDeletion, type DeletedSessionExecution } from '../../services/session/session-data-deletion.js';
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；合入 923 版本租户隔离基线；日志输出统一收口到 logger；Phase 8: 工作流查询改用 engine.listWorkflows() 统一委托

// =============================================================================
// DeepAnalyze - Session Management API Routes
// =============================================================================

import { Hono } from "hono";
import { getRepos } from "../../store/repos/index.js";
import { tenantOf } from "../utils/tenant.js";
import { getPool, transaction } from "../../store/pg.js";
import { SessionReader } from "../../services/session/session-reader.js";
import { existsSync, statSync, createReadStream, rmSync } from "fs";
import { join, resolve, extname, basename } from "path";

/** Build a Content-Disposition header value that handles non-ASCII filenames (RFC 5987). */
function contentDispositionValue(disposition: string, fileName: string): string {
  // If the filename is pure ASCII, use the simple form
  if (/^[\x00-\x7F]*$/.test(fileName)) {
    return `${disposition}; filename="${fileName}"`;
  }
  // RFC 5987: provide both an ASCII fallback and a UTF-8 encoded filename*
  const encoded = encodeURIComponent(fileName);
  const asciiFallback = fileName.replace(/[^\x00-\x7F]/g, "_");
  return `${disposition}; filename="${asciiFallback}"; filename*=UTF-8''${encoded}`;
}
import { MediaStore } from "../../services/session/media-store.js";
import { getUploadLimits } from "../../services/upload-limits.js";
import { getSessionDir, getSessionOutputDir, getTranscriptPath } from "../../services/session/session-paths.js";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { logErrorOutput } from '../../utils/logger.js';
import {
  buildPersistedTaskTranscript,
  readPersistedMessageMetadata,
} from '../../services/session/persisted-transcript.js';
import { repairPersistedReplayMetadata } from './replay-metadata.js';


export const sessionRoutes = new Hono();

/**
 * Normalize kbScope to canonical {knowledgeBases: [{kbId, mode, documentIds?}], webSearch} format.
 * Accepts both canonical {kbId, mode} and legacy {id, type} entry formats.
 * Drops entries missing a valid kbId (prevents "undefined" from poisoning scope resolution).
 */
function normalizeKbScope(scope: unknown): Record<string, unknown> {
  // Accept bare string KB ID → wrap in canonical format
  if (typeof scope === "string" && scope.trim()) {
    return { knowledgeBases: [{ kbId: scope.trim(), mode: "all" }], webSearch: false };
  }
  if (!scope || typeof scope !== "object") {
    return { knowledgeBases: [], webSearch: false };
  }

  const s = scope as Record<string, unknown>;
  const rawKbs = s.knowledgeBases;
  const kbIds = s.kbIds as string[] | undefined;
  const kbIdSingular = s.kbId as string | undefined; // accept singular too
  const webSearch = s.webSearch ?? false;

  if (Array.isArray(rawKbs)) {
    const normalized = rawKbs
      .map((kb) => {
        if (!kb || typeof kb !== "object") { return null; }
        const r = kb as Record<string, unknown>;
        const kbId = (typeof r.kbId === "string" && r.kbId) || (typeof r.id === "string" && r.id) || "";
        if (!kbId) { return null; }
        const mode = (typeof r.mode === "string" && (r.mode === "all" || r.mode === "selected"))
          ? r.mode
          : (typeof r.type === "string" && r.type === "selected" ? "selected" : "all");
        const documentIds = Array.isArray(r.documentIds) ? r.documentIds.filter((d): d is string => typeof d === "string") : undefined;
        return { kbId, mode, ...(documentIds && documentIds.length > 0 ? { documentIds } : {}) };
      })
      .filter((kb): kb is { kbId: string; mode: "all" | "selected"; documentIds?: string[] } => kb !== null);
    return { knowledgeBases: normalized, webSearch };
  }

  if (Array.isArray(kbIds) && kbIds.length > 0) {
    const normalized = kbIds
      .filter((id): id is string => typeof id === "string" && id !== "")
      .map(kbId => ({ kbId, mode: "all" as const }));
    return { knowledgeBases: normalized, webSearch };
  }

  // Accept singular kbId (string)
  if (typeof kbIdSingular === "string" && kbIdSingular.trim()) {
    return { knowledgeBases: [{ kbId: kbIdSingular.trim(), mode: "all" }], webSearch };
  }

  return { knowledgeBases: [], webSearch };
}

// ---------------------------------------------------------------------------
// Enriched messages cache — avoids repeated DB + JSONL processing
// ---------------------------------------------------------------------------

const enrichedMessagesCache = new Map<string, {
  updatedAt: string;
  messages: any[];
}>();
const CACHE_MAX_SIZE = 50;

function cacheGet(sessionId: string, updatedAt: string): any[] | null {
  const entry = enrichedMessagesCache.get(sessionId);
  if (entry && entry.updatedAt === updatedAt) {
    // Move to end (LRU refresh)
    enrichedMessagesCache.delete(sessionId);
    enrichedMessagesCache.set(sessionId, entry);
    return entry.messages;
  }
  if (entry) { enrichedMessagesCache.delete(sessionId); }
  return null;
}

function cacheSet(sessionId: string, updatedAt: string, messages: any[]): void {
  // Evict oldest if at capacity
  if (enrichedMessagesCache.size >= CACHE_MAX_SIZE) {
    const oldest = enrichedMessagesCache.keys().next().value;
    if (oldest) { enrichedMessagesCache.delete(oldest); }
  }
  enrichedMessagesCache.set(sessionId, { updatedAt, messages });
}

const sessionReader = new SessionReader();

// GET / - List all sessions (excludes internal/preprocessing sessions)
sessionRoutes.get("/", async (c) => {
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const sessions = await tenant.session.list();
  // Filter out internal system sessions (preprocessing, etc.) to avoid
  // polluting the user-facing session list
  const filtered = sessions.filter(
    (s) => {
      const title = s.title || "";
      return !title.startsWith("[预处理]");
    },
  );
  return c.json(filtered);
});

// POST / - Create a new session
sessionRoutes.post("/", async (c) => {
  const body = await c.req.json<{ title?: string; kbScope?: unknown; kb_scope?: unknown }>();
  const repos = await getRepos();
  // Accept both camelCase kbScope and snake_case kb_scope
  const rawScope = body.kbScope ?? body.kb_scope;
  const normalizedScope = rawScope ? normalizeKbScope(rawScope) : undefined;
  // SEC-003：租户来自服务端认证上下文（none 模式下为 default-user）
  const session = await repos.session.create(
    body.title,
    normalizedScope,
    tenantOf(c),
  );
  return c.json(session, 201);
});

// POST /:id/media - Upload media file for a session
sessionRoutes.post("/:id/media", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }

  const formData = await c.req.formData();
  const file = formData.get("file");
  if (!file || !(file instanceof File)) {
    return c.json({ error: "No file provided" }, 400);
  }

  // SEC-003 M3：单文件硬上限（DA_UPLOAD_MAX_MEDIA_MB，缺省 500MB）。
  // 在 arrayBuffer() 读入内存之前拒绝 —— 超限请求不产生第二次内存拷贝（arrayBuffer）
  // 与任何磁盘副作用；请求体本身仍被运行时整体读入（流式解析为后续独立工作）。
  const { maxMediaFileBytes } = getUploadLimits();
  if (file.size > maxMediaFileBytes) {
    return c.json({ error: "file exceeds size limit", limitBytes: maxMediaFileBytes, fileSize: file.size }, 413);
  }

  const arrayBuffer = await file.arrayBuffer();
  const buffer = Buffer.from(arrayBuffer);

  const meta = await MediaStore.save(DEEPANALYZE_CONFIG.dataDir, id, {
    name: file.name,
    type: file.type,
    data: buffer,
  });

  return c.json({
    mediaId: meta.mediaId,
    fileName: meta.fileName,
    mimeType: meta.mimeType,
    size: meta.size,
  }, 201);
});

// GET /:id/media/:mediaId - Serve media file
sessionRoutes.get("/:id/media/:mediaId", async (c) => {
  const sessionId = c.req.param("id");
  const mediaId = c.req.param("mediaId");
  const type = c.req.query("type") || "original";

  if (type === "thumbnail") {
    const thumbnail = await MediaStore.readThumbnail(DEEPANALYZE_CONFIG.dataDir, sessionId, mediaId);
    if (!thumbnail) {
      return c.json({ error: "Thumbnail not found" }, 404);
    }
    return new Response(thumbnail as unknown as BodyInit, {
      headers: {
        "Content-Type": "image/webp",
        "Cache-Control": "public, max-age=86400",
      },
    });
  }

  const result = await MediaStore.readOriginal(DEEPANALYZE_CONFIG.dataDir, sessionId, mediaId);
  if (!result) {
    return c.json({ error: "Media not found" }, 404);
  }

  return new Response(result.data as unknown as BodyInit, {
    headers: {
      "Content-Type": result.mimeType,
      "Cache-Control": "public, max-age=86400",
      "Content-Disposition": contentDispositionValue("inline", result.fileName),
    },
  });
});

// GET /:id/output/:fileName - Serve session output file for download
sessionRoutes.get("/:id/output/:fileName", async (c) => {
  const sessionId = c.req.param("id");
  const fileName = c.req.param("fileName");

  // Security: prevent path traversal
  const safeName = basename(fileName);
  if (safeName !== fileName || safeName.includes("..")) {
    return c.json({ error: "Invalid file name" }, 400);
  }

  const outputDir = getSessionOutputDir(DEEPANALYZE_CONFIG.dataDir, sessionId);
  const filePath = join(outputDir, safeName);

  // Ensure resolved path is under output dir
  if (!resolve(filePath).startsWith(resolve(outputDir))) {
    return c.json({ error: "Access denied" }, 403);
  }

  if (!existsSync(filePath)) {
    return c.json({ error: "File not found" }, 404);
  }

  try {
    const fileStat = statSync(filePath);
    if (!fileStat.isFile()) {
      return c.json({ error: "Not a file" }, 400);
    }

    // Infer Content-Type from extension
    const ext = extname(safeName).toLowerCase().slice(1);
    const mimeMap: Record<string, string> = {
      pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      ppt: "application/vnd.ms-powerpoint",
      docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
      doc: "application/msword",
      xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      xls: "application/vnd.ms-excel",
      pdf: "application/pdf",
      zip: "application/zip",
      "7z": "application/x-7z-compressed",
      rar: "application/vnd.rar",
      tar: "application/x-tar",
      gz: "application/gzip",
      png: "image/png",
      jpg: "image/jpeg",
      jpeg: "image/jpeg",
      gif: "image/gif",
      webp: "image/webp",
      svg: "image/svg+xml",
      mp3: "audio/mpeg",
      wav: "audio/wav",
      ogg: "audio/ogg",
      flac: "audio/flac",
      mp4: "video/mp4",
      webm: "video/webm",
      avi: "video/x-msvideo",
      mov: "video/quicktime",
      mkv: "video/x-matroska",
      txt: "text/plain",
      csv: "text/csv",
      json: "application/json",
      xml: "application/xml",
      html: "text/html",
      md: "text/markdown",
    };
    const mimeType = mimeMap[ext] || "application/octet-stream";

    // Use inline for multimedia, attachment for everything else
    const isInline = mimeType.startsWith("image/") || mimeType.startsWith("audio/") || mimeType.startsWith("video/") || mimeType === "application/pdf";
    const disposition = isInline ? "inline" : "attachment";

    // Handle Range requests for video/audio
    const range = c.req.header("range");
    if (range && (mimeType.startsWith("video/") || mimeType.startsWith("audio/"))) {
      const fileSize = fileStat.size;
      const parts = range.replace(/bytes=/, "").split("-");
      const start = parseInt(parts[0], 10);
      const end = parts[1] ? parseInt(parts[1], 10) : fileSize - 1;
      const chunkSize = end - start + 1;

      const stream = createReadStream(filePath, { start, end });
      return new Response(stream as unknown as BodyInit, {
        status: 206,
        headers: {
          "Content-Range": `bytes ${start}-${end}/${fileSize}`,
          "Accept-Ranges": "bytes",
          "Content-Length": String(chunkSize),
          "Content-Type": mimeType,
          "Content-Disposition": contentDispositionValue(disposition, safeName),
          "Cache-Control": "private, max-age=3600",
        },
      });
    }

    const stream = createReadStream(filePath);
    return new Response(stream as unknown as BodyInit, {
      headers: {
        "Content-Type": mimeType,
        "Content-Length": String(fileStat.size),
        "Content-Disposition": contentDispositionValue(disposition, safeName),
        "Cache-Control": "private, max-age=3600",
        "Accept-Ranges": "bytes",
      },
    });
  } catch (err) {
    return c.json({ error: "Failed to read file" }, 500);
  }
});

// GET /:id - Get session by id
sessionRoutes.get("/:id", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }
  return c.json(session);
});

// GET /:id/messages - Get messages for a session
sessionRoutes.get("/:id/messages", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }

  // Check cache first — lightweight freshness check via updated_at
  const updatedAt = session.updatedAt;
  const cached = cacheGet(id, updatedAt);
  if (cached) {
    return c.json(cached);
  }

  const messages = await repos.message.list(id);

  // Older remote replays could be persisted with a newer segment before an
  // overlapping older one. Repair those messages once without touching the
  // session timestamp; the metadata version makes subsequent reads cheap.
  const repairedMessages = await Promise.all(messages.map(async (msg) => {
    if (msg.role !== 'assistant' || !msg.metadata
        || (typeof msg.metadata === 'string' && !msg.metadata.includes('"remoteReplayFrames"'))) {
      return msg;
    }
    try {
      const metadata = typeof msg.metadata === 'string' ? JSON.parse(msg.metadata) : msg.metadata;
      const repair = repairPersistedReplayMetadata(metadata);
      if (!repair.changed) { return msg; }
      const repaired = { ...msg, metadata: JSON.stringify(repair.metadata) };
      try {
        return await repos.message.repairReplayMetadata(msg.id, repair.metadata, repair.targetVersion) ?? repaired;
      } catch (error) {
        logErrorOutput(`[Session] Failed to persist replay repair for message ${msg.id}:`, error);
        return repaired;
      }
    } catch {
      return msg;
    }
  }));

  // Filter out internal system markers (compact boundaries) that should never be user-visible
  const filtered = repairedMessages.filter(m => !m.content?.startsWith('[COMPACT_BOUNDARY:'));

  // Batch collect report IDs from all assistant messages (avoids N+1 queries)
  // Enrich assistant messages with tool calls and pushed contents from metadata
  const enriched = filtered.map((msg) => {
    if (msg.role !== "assistant" || !msg.metadata) {
      // For user messages, try to parse media from content
      if (msg.role === "user" && msg.content && typeof msg.content === "string") {
        try {
          const parsed = JSON.parse(msg.content);
          if (parsed.media && Array.isArray(parsed.media)) {
            return {
              ...msg,
              content: parsed.text || msg.content,
              media: parsed.media,
            };
          }
        } catch { /* not JSON — plain text message */ }
      }
      return msg;
    }
    try {
      const meta = typeof msg.metadata === "string" ? JSON.parse(msg.metadata) : msg.metadata;
      const result: Record<string, unknown> = {};

      // Tool call enrichment
      if (meta?.toolCalls && Array.isArray(meta.toolCalls)) {
        result.toolCalls = meta.toolCalls;
      }

      // Pushed contents enrichment
      if (meta?.pushedContents && Array.isArray(meta.pushedContents)) {
        result.pushedContents = meta.pushedContents;
      }

      // Thinking content enrichment (persisted from thinking_delta events)
      if (meta?.thinkingContent && typeof meta.thinkingContent === "string") {
        result.thinkingContent = meta.thinkingContent;
      }

      return Object.keys(result).length > 0 ? { ...msg, ...result } : msg;
    } catch {
      return msg;
    }
  });

  // If JSONL transcripts exist, enrich with full data from JSONL
  const transcriptDir = join(getSessionDir(DEEPANALYZE_CONFIG.dataDir, id), "transcripts");
  if (existsSync(transcriptDir)) {
    try {
      const reconstructed = await sessionReader.readSession(DEEPANALYZE_CONFIG.dataDir, id);
      // Add thinking content and full tool call data to enriched messages
      for (const msg of enriched) {
        if (msg.role !== "assistant") { continue; }

        // Enrich toolCalls (the mapped array from first pass) with full JSONL data
        const msgToolCalls = (msg as Record<string, unknown>).toolCalls;
        if (Array.isArray(msgToolCalls) && msgToolCalls.length > 0) {
          for (const tc of msgToolCalls) {
            const matchingTurn = reconstructed.turns.find(t =>
              t.toolCalls.some(jtc => jtc.toolName === (tc as Record<string, unknown>).toolName)
            );
            if (matchingTurn) {
              const fullTc = matchingTurn.toolCalls.find(
                jtc => jtc.toolName === (tc as Record<string, unknown>).toolName
              );
              if (fullTc) {
                (tc as Record<string, unknown>).fullInput = fullTc.input;
                (tc as Record<string, unknown>).fullOutput = fullTc.output;
                (tc as Record<string, unknown>).hasFullOutput = true;
              }
            }
          }
        }

        // Add thinking content if available
        if (msg.metadata && msg.content && typeof msg.content === "string") {
          const msgTurn = reconstructed.turns.find(t =>
            t.assistantContent &&
            msg.content!.includes(t.assistantContent.substring(0, 50))
          );
          if (msgTurn && msgTurn.thinkingContent) {
            (msg as Record<string, unknown>).thinkingContent = msgTurn.thinkingContent;
          }
        }
      }
    } catch { /* JSONL enrichment is best-effort */ }
  }

  // Store in cache
  cacheSet(id, updatedAt, enriched);

  return c.json(enriched);
});

// GET /:id/transcript - Get full session transcript from JSONL
sessionRoutes.get("/:id/transcript", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }

  const transcriptDir = join(getSessionDir(DEEPANALYZE_CONFIG.dataDir, id), "transcripts");
  if (!existsSync(transcriptDir)) {
    return c.json({ error: "No JSONL transcript available" }, 404);
  }

  try {
    const reconstructed = await sessionReader.readSession(DEEPANALYZE_CONFIG.dataDir, id);
    return c.json(reconstructed);
  } catch (err) {
    return c.json({ error: "Failed to read transcript", details: err instanceof Error ? err.message : String(err) }, 500);
  }
});

// GET /:id/transcript/:taskId - Get a specific task's transcript
sessionRoutes.get("/:id/transcript/:taskId", async (c) => {
  const id = c.req.param("id");
  const taskId = c.req.param("taskId");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }
  const task = await tenant.agentTask.get(taskId);
  if (!task || task.sessionId !== id) {
    return c.json({ error: "Transcript not found" }, 404);
  }

  const transcriptPath = getTranscriptPath(DEEPANALYZE_CONFIG.dataDir, id, taskId);
  if (existsSync(transcriptPath)) {
    try {
      const entries = await sessionReader.readTaskTranscript(DEEPANALYZE_CONFIG.dataDir, id, taskId);
      return c.json(entries);
    } catch (err) {
      return c.json({ error: "Failed to read transcript", details: err instanceof Error ? err.message : String(err) }, 500);
    }
  }

  try {
    // message.list is unscoped, so it is only read after tenant-owned session/task checks.
    const messages = await repos.message.list(id);
    const assistantMessage = messages.filter((message) =>
      message.role === "assistant"
      && message.sessionId === id
      && readPersistedMessageMetadata(message.metadata).taskId === taskId
    ).at(-1);
    if (!assistantMessage) {
      return c.json({ error: "Transcript not found" }, 404);
    }
    const userMessage = messages.filter((message) =>
      message.role === "user"
      && message.sessionId === id
      && message.createdAt <= assistantMessage.createdAt
    ).at(-1);
    const entries = buildPersistedTaskTranscript({
      sessionId: id,
      taskId,
      taskInput: task.input,
      taskOutput: task.output,
      taskCreatedAt: task.createdAt,
      userMessage,
      assistantMessage,
    });
    if (entries.length === 0) {
      return c.json({ error: "Transcript not found" }, 404);
    }
    return c.json(entries);
  } catch (err) {
    return c.json({ error: "Failed to read transcript", details: err instanceof Error ? err.message : String(err) }, 500);
  }
});

// PATCH /:id/scope - Update session's KB scope persistence
sessionRoutes.patch("/:id/scope", async (c) => {
  const id = c.req.param("id");
  const body = await c.req.json<{ kbScope?: Record<string, unknown> }>();
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }
  if (body.kbScope) {
    await tenant.session.updateKbScope(id, normalizeKbScope(body.kbScope));
  }
  return c.json({ success: true });
});

// PATCH /:id/title - Rename a session
sessionRoutes.patch("/:id/title", async (c) => {
  const id = c.req.param("id");
  const body = await c.req.json<{ title?: string }>();
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }
  const title = (body.title ?? "").trim();
  if (!title) {
    return c.json({ error: "Title cannot be empty" }, 400);
  }
  await tenant.session.updateTitle(id, title.slice(0, 200));
  return c.json({ success: true });
});

// DELETE /:id - Delete a session
sessionRoutes.delete("/:id", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenantKey = tenantOf(c);
  const tenant = repos.forTenant(tenantKey);

  let deleted: boolean;
  const executions: DeletedSessionExecution[] = [];
  try {
    deleted = await retrySessionDeletion(() => {
      executions.length = 0;
      return transaction(async client => {
        await client.query("SELECT set_config('app.current_org', $1, true)", [tenantKey]);
        return deleteSessionOwnedData(client, id, tenantKey, executions);
      });
    });
  }
  catch (error) { logErrorOutput('[Session] Failed to delete session:', error); return c.json({ error: 'Failed to delete session' }, 500); }
  if (!deleted) { return c.json({ error: 'Session not found' }, 404); }
  // The commit has already installed the deletion fence. Do not roll it back or
  // pretend deletion failed when the remote engine is offline. Use the captured
  // engine IDs: resolving UI task IDs after deletion would lose their mappings.
  void cancelDeletedSessionExecutions(executions).catch(error => logErrorOutput('[Session] Deleted-session remote cancellation incomplete:', error));

  // 2. Clean up any session-scoped knowledge bases (named "session-{sessionId}")
  //    （防御纵深：租户谓词确保不会命中他租户的同名 KB 行）
  try {
    const pool = await getPool();
    const sessionKbs = await pool.query(
      `SELECT id FROM knowledge_bases WHERE name = $1 AND tenant_id = $2`,
      [`session-${id}`, tenantKey]
    );
    for (const kb of sessionKbs.rows) {
      for (const sub of ["original", "wiki", "generated"]) {
        try { rmSync(join(DEEPANALYZE_CONFIG.dataDir, sub, kb.id), { recursive: true, force: true }); } catch {}
      }
      await tenant.knowledgeBase.delete(kb.id);
    }
  } catch { /* best-effort */ }

  // 4. Clean up in-memory cache
  enrichedMessagesCache.delete(id);

  // 5. Clean up persisted tool results
  try {
    const { cleanupSessionToolResults } = await import("../../services/agent/tool-result-storage.js");
    await cleanupSessionToolResults(DEEPANALYZE_CONFIG.dataDir, id);
  } catch { /* best-effort */ }

  // 6. Clean up session directory (transcripts, media, output, tool-results)
  try {
    const sessionDir = getSessionDir(DEEPANALYZE_CONFIG.dataDir, id);
    if (existsSync(sessionDir)) {
      const { rm } = await import("fs/promises");
      await rm(sessionDir, { recursive: true, force: true });
    }
  } catch (err) {
    logErrorOutput(`[Session] Failed to remove session directory ${id}:`, err);
  }

  return c.json({ success: true }, 200);
});

// GET /:id/workflows - List workflows for a session (memory + DB)
// Memory: currently running workflows (newest state).
// DB: completed/failed/cancelled historical workflows (survives restarts).
sessionRoutes.get("/:id/workflows", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const session = await tenant.session.get(id);
  if (!session) {
    return c.json({ error: "Session not found" }, 404);
  }
  const { getAgentEngine } = await import(
    "../../services/agent/engine/agent-engine-factory.js"
  );
  const engine = await getAgentEngine();
  const workflows = await engine.listWorkflows(id, tenantOf(c));
  return c.json({ sessionId: id, workflows }, 200);
});
