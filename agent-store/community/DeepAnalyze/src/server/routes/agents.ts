import { createAgentDraftWrites } from './agent-draft-writes.js';
import { agentRunSlots } from './agent-run-slots.js';
import { backfillFinalToolCalls, finalizeIncompleteToolCalls, type AgentToolCallRecord } from '../agent-tool-calls.js';
import { buildPushedContentCard, buildPushedContentCardFromEvent, buildPushedFileCard, parseJsonRecord } from './agent-push-content.js';
import { isToolResultError } from '../../services/agent/tool-result-status.js';
import { attachKbDocStats, normalizeKbScope, type NormalizedKbScope } from '../../services/agent/kb-doc-stats.js';
import { createSessionAttachmentKnowledgeBase } from '../knowledge-service.js';
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Preserve remote-only request ownership, task identity and replay state.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号、合并重复导入；日志输出统一收口到 logger；为 switch 补充显式 default 分支

// =============================================================================
// Remote-only execution preserves request ownership and event state.
// DeepAnalyze - Agent API Routes
// =============================================================================
// Hono routes for agent task management. Provides endpoints for running
// single agent tasks, coordinated multi-agent workflows, querying task status,
// and cancelling running tasks.
//
// Context management (session memory, auto-compaction) is now handled
// internally by the Java Agent — no TS local Agent context loading is needed.
// =============================================================================

import { Hono } from "hono";
import { stream } from "hono/streaming";
import { randomUUID, createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, copyFileSync } from "node:fs";
import { join } from "node:path";
import { EventEmitter } from "events";
import type { AgentEngine } from "../../services/agent/engine/agent-engine.js";
import type { AgentEvent, AgentResult, AgentTask } from "../../services/agent/types.js";
import type { AgentTask as RepoAgentTask } from "../../store/repos/interfaces.js";
import { getRepos } from "../../store/repos/index.js";
import type { TenantRepoSet } from "../../store/repos/index.js";
import { tenantOf } from "../utils/tenant.js";
import { authBridge } from "../middleware/auth-bridge.js";
import { MediaStore } from "../../services/session/media-store.js";
import { taskEventBuffer } from "../../services/agent/task-event-buffer.js";
import { projectRemoteTerminal } from '../../services/agent/engine/remote-terminal-projection.js';
import { getPool } from '../../store/pg.js';
import { agentFailureDisposition } from './agent-failure-disposition.js';
import { buildTimelineFromBuffer } from "../event-builder.js";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { materializePushedContentCard } from "../../services/session/pushed-content-store.js";
import { proxyRemoteStream } from "./agent-stream-adapter.js";
import { getUploadLimits } from "../../services/upload-limits.js";
import { errorMessage } from "../../utils/errors.ts";
import { AGENT_ENGINE_ERROR_CODES, getAgentEngineErrorInfo } from "../../services/agent/engine/agent-engine-errors.js";
import { admitNewTask } from "../degraded-state.js";
import { logErrorOutput, logInfo, logWarn } from '../../utils/logger.js';


// Ensure global workflow event bus exists (shared with ws.ts)
declare global {
  var __workflowEvents: EventEmitter | undefined;
}
if (!globalThis.__workflowEvents) {
  globalThis.__workflowEvents = new EventEmitter();
}

// ---------------------------------------------------------------------------
// Concurrency control
// ---------------------------------------------------------------------------


/**
 * Task-starting endpoints gated by degraded mode (REL-003). While the process
 * is degraded (uncaught-error storm), these return 503; read-only paths
 * (GET /task/:id, GET /tasks/:sessionId), cancellation, and in-flight runs
 * stay available so operators can observe and wind down.
 */
const NEW_TASK_PATHS = new Set(["/run", "/run-stream", "/run-coordinated", "/run-skill"]);

// ---------------------------------------------------------------------------
// Request / Response types
// ---------------------------------------------------------------------------

interface RunRequest {
  sessionId: string;
  input: string;
  mediaIds?: string[];  // Remote-only execution preserves request ownership and event state.
  agentType?: string;
  maxTurns?: number;
  scope?: Record<string, unknown>;
  teamId?: string;
  settingsRef?: string;
  sessionMemoryRef?: string;
}

interface RunCoordinatedRequest {
  sessionId: string;
  input: string;
  teamId: string;
}

interface RunSkillRequest {
  sessionId: string;
  skillId: string;
  /** Required for legacy skills (used to resolve template variables). Ignored when useAgentSkills=true. */
  variables?: Record<string, string>;
  /** Optional user input to append to the resolved prompt. */
  input?: string;
  /** Optional knowledge base ID to scope the skill execution. */
  kbId?: string;
  /** If true, look up skillId in agent_skills table instead of the old skills table. */
  useAgentSkills?: boolean;
}

// ---------------------------------------------------------------------------
// Route factory
// ---------------------------------------------------------------------------

/**
 * Create agent API routes, receiving an AgentEngine instance.
 *
 * Routes:
 *   POST /run              - Run a single agent task
 *   POST /run-stream       - Run agent with SSE streaming
 *   POST /run-coordinated  - Run a coordinated multi-agent workflow
 *   POST /run-skill        - Run a skill as an agent task
 *   GET  /tasks/:sessionId - List agent tasks for a session
 *   GET  /task/:taskId     - Get a single task status
 *   POST /cancel/:taskId   - Cancel a running task
 */
// ---------------------------------------------------------------------------
// Tool-call summary for historical context (anti-hallucination)
// ---------------------------------------------------------------------------

/**
 * Regex matching the legacy "Used tools: [...]" compression artifact.
 * Matches any tool name (not just finish), so legacy transcripts that
 * contain `Used tools: [bash(...)] → ];` etc. are cleaned on read.
 *
 * Used by the sanitize step to strip these patterns from historical assistant
 * messages before feeding them back into the model. This breaks the feedback
 * loop where the model sees and reproduces this pseudo-tool-call text.
 */
const USED_TOOLS_ARTIFACT_RE = /Used tools:\s*\[[^\]]*\][\s;]*/g;

/**
 * Extract a basename from a path, handling both / and \ separators.
 */
function basenameFromPath(p: string): string {
  if (!p) { return ""; }
  const parts = p.replace(/\\/g, "/").split("/").filter(Boolean);
  return parts[parts.length - 1] || p;
}

/**
 * Produce a short natural-language summary of a single historical tool call.
 *
 * Why natural language instead of `[toolName(json) → output]`:
 * The old `Used tools: [bash(...)]` format visually resembles a real
 * function-call site. When the model sees enough of these in its context,
 * statistical pattern-matching drives it to *reproduce* this syntax as text
 * output instead of emitting real tool_use blocks — a feedback loop that
 * causes hallucinated "tool calls" (see DA v0.9.4 hallucination incident).
 *
 * Natural language ("执行命令: wc -l 万古") preserves the key identifying
 * parameter (what command ran, what was searched, which file was read) so the
 * model retains situational awareness of prior work, without mimicking
 * function-call syntax. The suffix "完整参数和返回值见会话存档" reminds the
 * model that full details live in the session archive, not in this summary.
 */
function summarizeToolCall(tc: { toolName: string; input: Record<string, unknown> }): string {
  const inp = tc.input || {};
  const s = (v: unknown, n = 30): string => String(v ?? "").slice(0, n);
  switch (tc.toolName) {
    case "bash":
    case "execute_command":
    case "run_command": {
      const cmd = s(inp.command ?? inp.cmd, 40).trim();
      const brief = cmd.split(/[\s|;&]+/).slice(0, 3).join(" ");
      return `执行命令: ${brief || "(空)"}`;
    }
    case "grep":
    case "ripgrep":
      return `搜索: "${s(inp.pattern ?? inp.query)}"`;
    case "read_file":
    case "read":
      return `读取: ${basenameFromPath(s(inp.file_path ?? inp.path, 120))}`;
    case "write_file":
    case "write":
      return `写入: ${basenameFromPath(s(inp.file_path ?? inp.path, 120))}`;
    case "edit_file":
    case "str_replace_editor":
    case "edit":
      return `编辑: ${basenameFromPath(s(inp.file_path ?? inp.path, 120))}`;
    case "web_search":
      return `搜索: "${s(inp.query ?? inp.q, 40)}"`;
    case "web_fetch":
    case "fetch":
      return `抓取: ${s(inp.url, 50)}`;
    case "skill_invoke":
      return `调用技能: ${s(inp.skill ?? inp.skillId, 30) || "(未知)"}`;
    case "kb_search":
      return `知识库搜索: "${s(inp.query, 30)}"`;
    case "expand":
      return `展开文档: ${s(inp.docId ?? inp.documentId, 40)}`;
    case "doc_grep":
      return `文档搜索: "${s(inp.pattern ?? inp.query)}"`;
    case "push_content":
      return "推送内容卡片";
    case "think":
      return "推理思考";
    default:
      return tc.toolName;
  }
}

// ---------------------------------------------------------------------------
// Helper: detect file type from extension (mirrors knowledge.ts logic)
// ---------------------------------------------------------------------------
function detectFileType(filename: string): string {
  // Issue #259: Strip variant suffixes from the EXTENSION (not the filename).
  //   "image.jpg@h_1280" → ext="jpg@h_1280" → strip @ → "jpg" (CDN variant)
  //   "avatar.png@2x"    → ext="png@2x"    → strip @ → "png" (retina variant)
  //   "doc.pdf?v=2"      → ext="pdf?v=2"   → strip ? → "pdf" (query string)
  // See knowledge.ts detectFileType for full rationale.
  let ext = filename.split(".").pop()?.toLowerCase() ?? "";
  const atIdx = ext.indexOf("@");
  if (atIdx > 0) { ext = ext.slice(0, atIdx); }
  const qIdx = ext.indexOf("?");
  if (qIdx > 0) { ext = ext.slice(0, qIdx); }
  const hashIdx = ext.indexOf("#");
  if (hashIdx > 0) { ext = ext.slice(0, hashIdx); }
  const typeMap: Record<string, string> = {
    pdf: "pdf", docx: "docx", doc: "doc", xlsx: "xlsx", xls: "xls",
    pptx: "pptx", ppt: "ppt", txt: "txt", md: "markdown", csv: "csv",
    json: "json", html: "html", xml: "xml", rtf: "rtf", odt: "odt",
    epub: "epub", png: "png", jpg: "jpg", jpeg: "jpeg", gif: "gif",
    bmp: "bmp", tiff: "tiff", tif: "tif", webp: "webp", svg: "svg",
    mp3: "mp3", wav: "wav", mp4: "mp4", yaml: "yaml", yml: "yml",
  };
  return typeMap[ext] ?? ext;
}

// ---------------------------------------------------------------------------
// Auto-create session KB for document attachments (Track 2: background)
// ---------------------------------------------------------------------------
async function addKbToSessionScope(
  tenant: TenantRepoSet,
  sessionId: string,
  kbId: string,
): Promise<void> {
  const session = await tenant.session.get(sessionId);
  let scope: Record<string, unknown> = {};
  if (session?.kbScope) {
    try {
      scope = typeof session.kbScope === "string"
        ? JSON.parse(session.kbScope)
        : session.kbScope;
    } catch {
      scope = {};
    }
  }

  const knowledgeBases = (scope as Record<string, unknown>).knowledgeBases as Array<Record<string, unknown>> ?? [];
  const alreadyIncluded = knowledgeBases.some((kb) => kb.kbId === kbId);
  if (alreadyIncluded) {
    return;
  }

  knowledgeBases.push({ kbId, mode: "all" });
  await tenant.session.updateKbScope(sessionId, {
    knowledgeBases,
    webSearch: (scope as Record<string, unknown>).webSearch ?? false,
  });
}

async function ensureSessionKbForDocuments(
  sessionId: string,
  mediaIds: string[],
  dataDir: string,
  tenantId: string,
): Promise<void> {
  if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(sessionId) || mediaIds.length > 50 || new Set(mediaIds).size !== mediaIds.length || mediaIds.some(id => !/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(id))) throw new Error("Invalid session media references");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantId);

  // Filter to non-media files only
  const docMediaIds: Array<{ mediaId: string; meta: Awaited<ReturnType<typeof MediaStore.getMeta>> & {} }> = [];
  for (const mediaId of mediaIds) {
    const meta = await MediaStore.getMeta(dataDir, sessionId, mediaId);
    if (!meta) throw new Error("Session media not found");
    const isMedia = meta.mimeType.startsWith("image/")
                 || meta.mimeType.startsWith("video/")
                 || meta.mimeType.startsWith("audio/");
    if (!isMedia) { docMediaIds.push({ mediaId, meta }); }
  }
  if (docMediaIds.length === 0) { return; }

  if (!DEEPANALYZE_CONFIG.knowledgeServiceUrl) throw new Error("Knowledge service is required for document attachments");
  const result = await createSessionAttachmentKnowledgeBase(DEEPANALYZE_CONFIG.knowledgeServiceUrl, sessionId, docMediaIds.map(item => item.mediaId), tenantId);
  await addKbToSessionScope(tenant, sessionId, result.kbId);

}

/**
 * Auto-name a session from its first user message when the session has no title yet.
 *
 * Every endpoint that persists a user message calls this, so conversations started
 * via any entry path — single agent, streaming, coordinated multi-agent workflow, or
 * skill — get a recognizable sidebar title instead of lingering as an untitled
 * "新对话" entry indistinguishable from every other conversation.
 *
 * Best-effort and non-blocking: a naming failure must never break or delay the run.
 * The title is derived from the raw user input (media-only payloads fall back to
 * the literal input string), truncated to 30 chars with an ellipsis when longer.
 */
async function autoNameSession(
  tenant: TenantRepoSet,
  sessionId: string,
  rawInput: string,
): Promise<void> {
  try {
    const existing = await tenant.session.get(sessionId);
    if (!existing || existing.title) { return; } // Remote-only execution preserves request ownership and event state.
    let firstMsg = rawInput;
    try {
      const parsed = JSON.parse(firstMsg);
      if (typeof parsed.text === "string") { firstMsg = parsed.text; }
    } catch { /* Not JSON: keep the plain text message. */ }
    const autoTitle =
      firstMsg.replace(/\n/g, " ").trim().slice(0, 30) +
      (firstMsg.length > 30 ? "..." : "");
    if (autoTitle) {
      await tenant.session.updateTitle(sessionId, autoTitle);
    }
  } catch {
    // Best-effort — never block the run on naming.
  }
}

/**
 * Resolve scope from request body, falling back to the session's kbScope.
 * Supports both { knowledgeBases: [...] } and { kbIds: [...] } formats.
 */
export function resolveScope(body: RunRequest, session: { kbScope?: string | null }): NormalizedKbScope | undefined {
  if (body.scope) {
    return normalizeKbScope(body.scope);
  }
  const raw = session.kbScope;
  if (!raw) { return undefined; }
  try {
    const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
    return normalizeKbScope(parsed);
  } catch { /* ignore parse errors */ }
  return undefined;
}

async function resolveEffectiveScope(
  body: RunRequest,
  session: { kbScope?: string | null },
  tenantId: string,
): Promise<Record<string, unknown> | undefined> {
  const scope = resolveScope(body, session);
  if (!scope) {
    return scope as unknown as Record<string, unknown> | undefined;
  }
  return await attachKbDocStats({ scope, sessionId: body.sessionId, tenantId }) as unknown as Record<string, unknown>;
}

export function createAgentRoutes(
  engine: AgentEngine,
): Hono {
  const router = new Hono();

  // 跨派发边界还原认证上下文（SEC-003 M2）：生产装配中本子应用经
  // agentRoutes.fetch(newRequest) 惰性派发（app.ts），user 由派发器总是
  // 覆盖/删除：x-da-auth-user 头桥接进来，这里在所有路由之前还原——
  // 否则 tenantOf(c) 恒取 default-user，api/agents/* 的会话门禁与任务
  // 读写全部坍缩 default-user。authBridge 仅在 c.get("user") 为空时还原：
  // 直接挂载（app.route 测试）下外层 c.set("user") 优先生效，
  router.use("*", authBridge);

  // -------------------------------------------------------------------------
  // Degraded-mode gate (REL-003)
  // -------------------------------------------------------------------------
  // After a crash storm (see src/server/degraded-state.ts) the process state
  // is untrustworthy — in-flight tasks are left to finish, but NEW task
  // starts are rejected with 503. Half-open (R3): after PROBE_QUIET_MS of
  // silence probe tasks are admitted; a full quiet window self-recovers.
  router.use("*", async (c, next) => {
    if (NEW_TASK_PATHS.has(c.req.path) && !admitNewTask()) {
      return c.json(
        {
          error:
            "服务处于降级状态（进程内未捕获错误过多），已拒绝新任务。" +
            "在途任务不受影响；请查看 /api/health 的 process.recentCrashes 并重启服务。",
          degraded: true,
        },
        503,
      );
    }
    await next();
  });

  // -----------------------------------------------------------------------
  // GET /tools - List all registered agent tools (4.2.1)
  // -----------------------------------------------------------------------
  router.get("/tools", async (c) => {
    try {
      const tools = await engine.listTools();
      return c.json({ tools });
    } catch (err) {
      return c.json(
        { error: err instanceof Error ? err.message : String(err) },
        500,
      );
    }
  });

  // -----------------------------------------------------------------------
  // POST /run - Run a single agent task
  // -----------------------------------------------------------------------
  router.post("/run", async (c) => {
    const body = await c.req.json<RunRequest>();

    if (!body.sessionId || !body.input) {
      if (!body.input && body.mediaIds?.length) {
        return c.json(
          { error: "Sync entry requires text input; use stream entry for media-only requests" },
          400,
        );
      }
      return c.json(
        { error: "sessionId and input are required" },
        400,
      );
    }

    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    let session = await tenant.session.get(body.sessionId);
    if (!session) {
      return c.json({ error: "Session not found" }, 404);
    }

    if (body.mediaIds?.length) {
      try {
        await ensureSessionKbForDocuments(body.sessionId, body.mediaIds, DEEPANALYZE_CONFIG.dataDir, tenantOf(c));
        session = await tenant.session.get(body.sessionId) ?? session;
      } catch (err) {
        logWarn("[Agent] Required attachment ingestion failed", err);
        return c.json({ error: "Document attachment ingestion failed", code: "ATTACHMENT_INGESTION_FAILED", retryable: true }, 503);
      }
    }

    // Build message content — include media references if present
    let runMessageContent: string = body.input;
    if (body.mediaIds && body.mediaIds.length > 0) {
      const mediaRefs: Array<{ mediaId: string; mimeType: string; fileName: string; size: number }> = [];
      for (const mediaId of body.mediaIds) {
        const meta = await MediaStore.getMeta(DEEPANALYZE_CONFIG.dataDir, body.sessionId, mediaId);
        if (!meta) {
          return c.json({ error: `Media file not found: ${mediaId}` }, 400);
        }
        mediaRefs.push({
          mediaId: meta.mediaId,
          mimeType: meta.mimeType,
          fileName: meta.fileName,
          size: meta.size,
        });
      }
      runMessageContent = JSON.stringify({ text: body.input, media: mediaRefs });
    }

    // Save user message to the chat session
    await repos.message.create(body.sessionId, "user", runMessageContent);

    // Auto-name the session from this first user message (fire-and-forget)
    void autoNameSession(tenant, body.sessionId, body.input);

    try {
      const result = await engine.runSingle({
        input: body.input,
        mediaIds: body.mediaIds,
        agentType: body.agentType || "general",
        sessionId: body.sessionId,
        tenantId: tenantOf(c),
        maxTurns: body.maxTurns,
        scope: await resolveEffectiveScope(body, session, tenantOf(c)),
        teamId: body.teamId,
        settingsRef: body.settingsRef,
        sessionMemoryRef: body.sessionMemoryRef,
      });

      // Save assistant response to the chat session with metadata.
      // Persist toolCalls array + taskId in the same format as the streaming
      // path (POST /run-stream) so the frontend can render tool call bars and
      // enrich from JSONL transcripts for both paths uniformly.
      const resultContent = result.output || result.question;
      if (resultContent) {
        const meta: Record<string, unknown> = { draft: false, taskId: result.taskId };
        if (result.status === "awaiting_answer") {
          meta.awaitingAnswer = true;
          if (result.options?.length) {
            meta.options = result.options;
          }
        }
        if (result.toolCalls && result.toolCalls.length > 0) {
          meta.toolCalls = result.toolCalls.map((tc) => ({
            id: tc.id,
            toolName: tc.toolName,
            status: tc.status,
            inputSummary: JSON.stringify(tc.input).slice(0, 200),
            outputSummary: (tc.output || "").slice(0, 200),
          }));
        }
        if (result.toolCallsCount && result.toolCallsCount > 0) {
          meta.toolCallsCount = result.toolCallsCount;
        }
        await repos.message.create(
          body.sessionId,
          "assistant",
          resultContent,
          meta,
        );
      }

      return c.json({
        taskId: result.taskId,
        status: result.status ?? "completed",
        output: result.output,
        question: result.question,
        options: result.options,
        questions: result.questions,
        kind: result.kind,
        toolName: result.toolName,
        toolCallId: result.toolCallId,
        turnsUsed: result.turnsUsed,
        usage: result.usage,
        compactionEvents: result.compactionEvents,
        estimatedCostUsd: result.estimatedCostUsd,
      });
    } catch (err) {
      const errInfo = getAgentEngineErrorInfo(err);
      return c.json(
        {
          taskId: null,
          status: "failed",
          error: errInfo.message,
          ...(errInfo.code ? { code: errInfo.code } : {}),
        },
        errInfo.httpStatus,
      );
    }
  });

  // -----------------------------------------------------------------------
  // POST /run-stream - Run agent with SSE streaming (persistent)
  // -----------------------------------------------------------------------
  // The agent runs in the background (fire-and-forget). SSE is an optional
  // event viewer — client disconnect does NOT cancel the task. Events are
  // buffered in TaskEventBuffer so clients can reconnect later.
  // -----------------------------------------------------------------------
  router.post("/run-stream", async (c) => {
    const body = await c.req.json<RunRequest>();

    if (!body.sessionId || (!body.input && (!body.mediaIds || body.mediaIds.length === 0))) {
      return c.json({ error: "sessionId and input (or mediaIds) are required" }, 400);
    }

    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    let session = await tenant.session.get(body.sessionId);
    if (!session) {
      return c.json({ error: "Session not found" }, 404);
    }

    if (body.mediaIds?.length) {
      try {
        await ensureSessionKbForDocuments(body.sessionId, body.mediaIds, DEEPANALYZE_CONFIG.dataDir, tenantOf(c));
        session = await tenant.session.get(body.sessionId) ?? session;
      } catch (err) {
        logWarn("[Agent] Required attachment ingestion failed", err);
        return c.json({ error: "Document attachment ingestion failed", code: "ATTACHMENT_INGESTION_FAILED", retryable: true }, 503);
      }
    }

    // Build message content — include media references if present
    let messageContent: string = body.input;
    if (body.mediaIds && body.mediaIds.length > 0) {
      // Validate all mediaIds exist
      const mediaRefs: Array<{ mediaId: string; mimeType: string; fileName: string; size: number }> = [];
      for (const mediaId of body.mediaIds) {
        const meta = await MediaStore.getMeta(DEEPANALYZE_CONFIG.dataDir, body.sessionId, mediaId);
        if (!meta) {
          return c.json({ error: `Media file not found: ${mediaId}` }, 400);
        }
        mediaRefs.push({
          mediaId: meta.mediaId,
          mimeType: meta.mimeType,
          fileName: meta.fileName,
          size: meta.size,
        });
      }
      messageContent = JSON.stringify({ text: body.input, media: mediaRefs });
    }
    await repos.message.create(body.sessionId, "user", messageContent);

    // Auto-name the session from this first user message (fire-and-forget)
    void autoNameSession(tenant, body.sessionId, body.input);

    // Pre-generate taskId so we can buffer events before the stream starts
    const taskId = randomUUID();

    // Create a draft assistant message for incremental updates
    const draftMsg = await repos.message.create(body.sessionId, "assistant", "", { draft: true, taskId });

    // Set up SSE response
    c.header("Content-Type", "text/event-stream");
    c.header("Cache-Control", "no-cache");
    c.header("Connection", "keep-alive");
    c.header("X-Accel-Buffering", "no");

    // Persist scope to session (fire-and-forget) so it's available as fallback
    if (body.scope && (body.scope as Record<string, unknown>).knowledgeBases) {
      tenant.session.updateKbScope(body.sessionId, body.scope as Record<string, unknown>).catch(() => {});
    }

    // Collect tool calls for the final message
    const toolCalls: AgentToolCallRecord[] = [];
    const receivedToolResultIds = new Set<string>();

    let fullContent = "";
    let thinkingContent = "";  // Accumulates thinking_delta events for persistence
    const pushedContents: Array<{ type: string; title: string; data?: string; format?: string; timestamp?: string; fileName?: string; fileSize?: number; mimeType?: string; downloadUrl?: string; dataLength?: number; filePath?: string }> = [];

    // Dedup helper: prevent the same push_content card from being added twice
    // (both workflow event handler and direct onEvent can fire for the same push,
    //  or agent may push inline then again via write_file+push_content)
    // Returns true if the item was added, false if it was a duplicate.
    function addPushedContent(item: typeof pushedContents[number]): boolean {
      const materialized = materializePushedContentCard(item, body.sessionId, DEEPANALYZE_CONFIG.dataDir);
      if (!materialized.downloadUrl) {
        delete item.downloadUrl;
        delete item.fileSize;
      }
      Object.assign(item, materialized);
      const isDuplicate = pushedContents.some(existing => {
        // File cards can legitimately share a title; identify them by their
        // file path, name, or download URL before falling back to content.
        const fileIdentity = (card: typeof item) =>
          card.downloadUrl || card.fileName || card.filePath || "";
        if (existing.type === "file" && item.type === "file") {
          const existingIdentity = fileIdentity(existing);
          const itemIdentity = fileIdentity(item);
          if (existingIdentity && itemIdentity) {
            if (existingIdentity === itemIdentity) { return true; }
          } else if (!existingIdentity && !itemIdentity && existing.title === item.title) {
            return true;
          }
        }
        // Exact match on title+type+data
        if (
          existing.title === item.title &&
          existing.type === item.type &&
          existing.data !== undefined &&
          item.data !== undefined &&
          existing.data === item.data
        ) { return true; }
        // Normalize titles for fuzzy matching: remove emoji, special chars, collapse whitespace
        const normalizeTitle = (t: string) => t.replace(/[\s—\-–_·]/g, "").replace(/[\u{1F300}-\u{1F9FF}]/gu, "").trim();
        const normExisting = normalizeTitle(existing.title);
        const normItem = normalizeTitle(item.title);
        // Same normalized title and overlapping content
        if (normExisting === normItem && normExisting.length > 5 && existing.data && item.data) {
          const shorterLen = Math.min(existing.data.length, item.data.length);
          if (shorterLen > 50) {
            const shorter = existing.data.length <= item.data.length ? existing.data : item.data;
            const longer = existing.data.length > item.data.length ? existing.data : item.data;
            if (longer.includes(shorter.slice(0, Math.min(200, shorter.length)))) { return true; }
          }
        }
        // Same title (exact) and overlapping content
        if (existing.title === item.title && existing.data && item.data) {
          const shorterLen = Math.min(existing.data.length, item.data.length);
          if (shorterLen > 50) {
            const shorter = existing.data.length <= item.data.length ? existing.data : item.data;
            const longer = existing.data.length > item.data.length ? existing.data : item.data;
            if (longer.includes(shorter.slice(0, Math.min(200, shorter.length)))) { return true; }
          }
        }
        return false;
      });
      if (isDuplicate) {
        logInfo(`[Agent] Dedup: skipping duplicate push_content "${item.title}"`);
        return false;
      }
      // Warn about empty data
      if (!item.data || item.data.length === 0) {
        logWarn(`[Agent] push_content "${item.title}" has empty data`);
      }
      pushedContents.push(item);
      return true;
    }
    const sessionWorkflowIds = new Set<string>();

    // Debounce timer for incremental draft updates
    const draftWrites = createAgentDraftWrites((flushErr) => { logWarn(`[Agent] flushDraftUpdate failed for task ${taskId}:`, flushErr instanceof Error ? flushErr.message : String(flushErr)); });
    const DEBOUNCE_MS = 5000;

    // Broader regex: strips "Used tools: [...]" for ALL tool names (not just
    // finish) to prevent any pseudo-call text from being persisted to the DB
    // and fed back into future context.
    const finishArtifactRe = USED_TOOLS_ARTIFACT_RE;
    const flushDraftUpdate = () => {

      // Persist whenever ANY content exists — not just text. Event-only runs
      // Tool-only runs also need draft persistence (tool calls, pushed contents).
      const hasContent = fullContent || thinkingContent || toolCalls.length > 0 || pushedContents.length > 0;
      if (!hasContent) { return; }

      const clean = fullContent.replace(finishArtifactRe, "").trimEnd();
      const contentSnapshot = clean || fullContent || "";
      // Include pushedContents in incremental updates so data survives disconnects.
      const meta: Record<string, unknown> = { draft: true, taskId };
      if (pushedContents.length > 0) { meta.pushedContents = pushedContents.map((item) => ({ ...item })); }
      if (thinkingContent) { meta.thinkingContent = thinkingContent; }
      // Persist tool calls incrementally so they survive server crashes
      if (toolCalls.length > 0) {
        meta.toolCalls = toolCalls.map((tc) => ({
          id: tc.id,
          toolName: tc.toolName,
          status: tc.status,
          inputSummary: JSON.stringify(tc.input).slice(0, 200),
          outputSummary: (tc.output || "").slice(0, 200),
        }));
      }
      // v0.9.4+: 每次 draft 更新也构建并保存 events[]，确保任何时刻断开
      // （崩溃/刷新/重启）都能恢复完整的 TAOR 循环时间线。
      try {
        const buffered = taskEventBuffer.getEvents(taskId);
        if (buffered.length > 0) {
          const timeline = buildTimelineFromBuffer(buffered);
          if (timeline.length > 0) {
            meta.events = timeline;
          }
        }
      } catch { /* non-critical */ }
      // Chain every write: a slower earlier flush cannot outlive the barrier.
      draftWrites.enqueue(() => repos.message.updateContent(draftMsg.id, contentSnapshot, meta));
    };

    const scheduleDraftUpdate = () => {
      draftWrites.schedule(flushDraftUpdate, DEBOUNCE_MS);
    };

    // Subscribe to workflow sub-agent events and forward relevant ones to buffer.
    //
    // Filter strategy (revised 2026-06-26, see plan floating-swimming-hopper.md RR2):
    //   Primary filter: event.sessionId === handlerSessionId
    //     - sessionId is written by WorkflowEngine from this.input.sessionId (stable,
    //       not dependent on ALS propagation), making it more reliable than parentTaskId.
    //     - Cross-session isolation is the actual safety requirement.
    //   Secondary filter: sessionWorkflowIds whitelist
    //     - Used when event.sessionId is missing (legacy events or malformed).
    //     - Allows tolerance for workflow_start race conditions (registered late via
    //       the tool_result dispatched fallback at line ~1036).
    //
    // Why not filter by parentTaskId anymore:
    //   - parentTaskId comes from ALS and can be undefined when ALS context is lost
    //     (e.g., delegate_task called inside a sub-agent whose runner.run() doesn't
    //     re-enter ALS). Hard-filtering on parentTaskId caused valid workflow_start
    //     events to be silently dropped, never reaching taskEventBuffer for replay.
    //   - Same-session multi-task scenarios: seeing all session workflows on each SSE
    //     is acceptable — the frontend dedupes workflow cards by workflowId.
    const handlerSessionId = body.sessionId as string;
    const workflowEventHandler = (event: Record<string, unknown>) => {
      const etype = event.type as string;

      const eventWfId = event.workflowId as string | undefined;
      const eventSessionId = event.sessionId as string | undefined;

      // Primary filter: cross-session isolation (hard filter)
      // If event has sessionId and it doesn't match handler's session, drop.
      // Missing sessionId → fall through to secondary filter.
      if (eventSessionId && eventSessionId !== handlerSessionId) {
        return;
      }

      if (etype === "workflow_start" && eventWfId) {
        // Register workflowId (no parentTaskId check anymore).
        // Logs the parentTaskId (if present) for diagnostics.
        sessionWorkflowIds.add(eventWfId);
        logInfo(
          `[SSE ${taskId}] registered workflow ${eventWfId} (parent=${(event.parentTaskId as string) ?? "(none)"})`,
        );
      } else if (eventWfId && sessionWorkflowIds.size > 0 && !sessionWorkflowIds.has(eventWfId)) {
        // Secondary filter: known workflows exist, but this wfId isn't registered AND
        // event has no sessionId (otherwise primary filter above already handled it).
        // This protects against eventSessionId-missing cross-session leakage.
        return;
      }
      // Note: empty sessionWorkflowIds with missing eventSessionId is allowed through
      // to tolerate the race where workflow_start arrives before tool_result dispatched
      // registers the workflowId.

      if (etype === "workflow_agent_tool_result") {
        const toolName = String(event.toolName || event.tool || "");
        const result = event.result;

        if (toolName === "push_content" && typeof result === "object" && result !== null) {
          const r = result as Record<string, unknown>;
          if (r.pushed && !r.error) {
            const dataStr = String(r.data || "");
            if (!dataStr) {
              logWarn(`[Agent] push_content card "${r.title}" has empty data, filePath=${r.filePath || "(none)"}`);
            }
            const pcItem = {
              type: String(r.type || ""),
              title: String(r.title || ""),
              data: dataStr,
              dataLength: typeof r.dataLength === "number" ? r.dataLength : dataStr.length,
              format: r.format ? String(r.format) : undefined,
              timestamp: r.timestamp ? String(r.timestamp) : undefined,
              filePath: r.filePath ? String(r.filePath) : undefined,
            };
            // Dedup BEFORE pushing to SSE — prevents the frontend from
            // showing duplicate cards that get removed on persistence.
            if (addPushedContent(pcItem)) {
              taskEventBuffer.push(taskId, "push_content", pcItem);
              scheduleDraftUpdate();
            }
          }
        }
      }

      taskEventBuffer.push(taskId, "workflow_event", event);
      logInfo(
        `[SSE ${taskId}] push workflow_event type=${etype} wfId=${eventWfId ?? "(none)"} parent=${(event.parentTaskId as string) ?? "(none)"}`,
      );
    };
    globalThis.__workflowEvents?.on("workflow", workflowEventHandler);
    logInfo(`[SSE ${taskId}] workflow listener attached; session=${body.sessionId}`);

    // Agent onEvent callback — pushes events to buffer AND forwards to SSE if connected
    // v0.9.4+: 跟踪 thinking/content 段落状态，自动补发 start/end 边界事件，
    // 让前端 EventTimeline 能精确分组（不需要从 delta 流反推段落边界）。
    let currentSegment: "none" | "thinking" | "content" = "none";
    let segmentStartedAt = 0;
    let currentTurnSeen = -1;
    const endCurrentSegment = (reason: "tool_call" | "turn_end" | "segment_switch" | "complete") => {
      if (currentSegment === "thinking") {
        taskEventBuffer.push(taskId, "thinking_end", {
          taskId,
          turn: currentTurnSeen,
          durationMs: Date.now() - segmentStartedAt,
          reason,
        });
      } else if (currentSegment === "content") {
        taskEventBuffer.push(taskId, "content_end", {
          taskId,
          turn: currentTurnSeen,
          durationMs: Date.now() - segmentStartedAt,
          reason,
        });
      }
      currentSegment = "none";
    };
    const onEvent = (event: AgentEvent) => {
      const frames: Array<{ id: string; type: string; data: unknown }> = [];
      const pushEvent = (id: string, type: string, data: unknown) => { frames.push({ id, type, data }); };
      switch (event.type) {
        case 'ask_user':
          pushEvent(taskId, 'ask_user', event);
          break;

        case 'ask_user_answered':
          pushEvent(taskId, 'ask_user_answered', event);
          break;

        case 'todo_update':
          pushEvent(taskId, 'todo_update', event);
          break;

        case 'push_content': {
          const card = buildPushedContentCardFromEvent(event);
          if (card && addPushedContent(card)) { pushEvent(taskId, 'push_content', card); scheduleDraftUpdate(); }
          break;
        }

        case "start":
          pushEvent(taskId, "start", { taskId: event.taskId, agentType: event.agentType });
          break;

        case "thinking_start":
          currentSegment = "thinking";
          segmentStartedAt = Date.now();
          currentTurnSeen = event.turn;
          pushEvent(taskId, "thinking_start", { taskId, turn: event.turn });
          break;

        case "thinking_end":
          currentSegment = "none";
          pushEvent(taskId, "thinking_end", { taskId, turn: event.turn, durationMs: event.durationMs });
          break;

        case "content_start":
          currentSegment = "content";
          segmentStartedAt = Date.now();
          currentTurnSeen = event.turn;
          pushEvent(taskId, "content_start", { taskId, turn: event.turn });
          break;

        case "content_end":
          currentSegment = "none";
          pushEvent(taskId, "content_end", { taskId, turn: event.turn, durationMs: event.durationMs });
          break;

        case "text_delta":
          // 段落切换：thinking → content 时先关闭思考段，再开正文段
          if (currentSegment === "thinking") {
            pushEvent(taskId, "thinking_end", {
              taskId,
              turn: event.turn,
              durationMs: Date.now() - segmentStartedAt,
              reason: "segment_switch",
            });
          }
          if (currentSegment !== "content") {
            pushEvent(taskId, "content_start", { taskId, turn: event.turn });
            segmentStartedAt = Date.now();
            currentSegment = "content";
          }
          currentTurnSeen = event.turn;
          pushEvent(taskId, "content_delta", { delta: event.delta, taskId: event.taskId, turn: event.turn });
          fullContent += event.delta;
          scheduleDraftUpdate();
          break;

        case "thinking_delta":
          // 段落切换：content → thinking 时先关闭正文段
          if (currentSegment === "content") {
            pushEvent(taskId, "content_end", {
              taskId,
              turn: event.turn,
              durationMs: Date.now() - segmentStartedAt,
              reason: "segment_switch",
            });
          }
          if (currentSegment !== "thinking") {
            pushEvent(taskId, "thinking_start", { taskId, turn: event.turn });
            segmentStartedAt = Date.now();
            currentSegment = "thinking";
          }
          currentTurnSeen = event.turn;
          // Store in eventBuffer for debugging/future use, but do NOT push to content_delta
          // or accumulate into fullContent — thinking must not leak into user-visible output.
          // Persist thinking content separately so it survives page reloads.
          pushEvent(taskId, "thinking_delta", { delta: event.delta, taskId: event.taskId, turn: event.turn });
          thinkingContent += event.delta;
          break;

        case "content_reset":
          // Recovery retry (max_tokens or tool_call_truncation) is about to re-stream
          // the current turn. Discard the accumulated fullContent from the failed first
          // attempt so savedContent is not polluted with duplicated/concatenated text.
          // Forward to frontend so the UI also clears the partial render.
          // 同时关闭当前段落，让前端把不完整段标记为 cancelled
          endCurrentSegment("segment_switch");
          fullContent = "";
          pushEvent(taskId, "content_reset", { taskId: event.taskId, turn: event.turn, reason: event.reason });
          break;

        case "turn":
          // 每个 turn 结束时关闭任何进行中的段
          endCurrentSegment("turn_end");
          pushEvent(taskId, "turn", { turn: event.turn, taskId: event.taskId });
          if (event.content) {
            pushEvent(taskId, "content", { content: event.content, accumulated: fullContent });
          }
          break;

        case "turn_usage":
          pushEvent(taskId, "turn_usage", { taskId: event.taskId, turn: event.turn, usage: event.usage });
          break;

        case "tool_call": {
          // v0.9.4+: 关闭任何进行中的 thinking/content 段，确保 tool_call 之前
          // 的推理/文字被正确标记为 complete（否则前端会显示无限"streaming"状态）。
          // 这修复了模型从 thinking 直接跳到 tool_call（不经过 text_delta）时
          // thinking 段永远不关闭的问题。
          endCurrentSegment("tool_call");
          // Use a unique id per tool call to handle multiple calls of the same
          // tool within a single turn (e.g., multiple push_content calls).
          const tcIdx = toolCalls.filter((tc) => tc.toolName === event.toolName).length;
          const nativeCallId = (event as unknown as Record<string, unknown>).toolCallId ?? (event as unknown as Record<string, unknown>).id;
          const tcId = typeof nativeCallId === 'string' ? nativeCallId : `${event.taskId}-tc-${event.turn}-${tcIdx}-${event.toolName}`;
          const tc = {
            id: tcId,
            toolName: event.toolName,
            input: event.input,
            status: "running" as const,
          };
          toolCalls.push(tc);
          pushEvent(taskId, "tool_call", tc);
          break;
        }

        case "tool_result": {
          // Find the earliest "running" entry for this toolName to match the
          // corresponding tool_call.  This pairs each result with the correct
          // call even when the same tool is invoked multiple times per turn.
          const nativeCallId = (event as unknown as Record<string, unknown>).toolCallId ?? (event as unknown as Record<string, unknown>).id;
          const existingTc = toolCalls.find((tc) => typeof nativeCallId === 'string'
            ? tc.id === nativeCallId
            : tc.toolName === event.toolName && tc.status === "running");
          const tcId = existingTc?.id ?? (typeof nativeCallId === 'string' ? nativeCallId : `${event.taskId}-tc-${event.turn}-${event.toolName}`);
          const outputStr = typeof event.result === "string"
            ? event.result
            : JSON.stringify(event.result);
          if (existingTc) {
            existingTc.status = isToolResultError(event.result, event.status, event.isError) ? "error" : "completed";
            // Strip PG-incompatible chars from tool output to prevent
            // "invalid input syntax for type json" when metadata is persisted to jsonb.
            // JSON.stringify converts \x00 to \u0000 escape sequences; we remove those here
            // because PG's jsonb parser rejects \u0000.
            // Only replace LONE surrogates, not valid surrogate pairs (emoji etc.).
            existingTc.output = outputStr.replace(/\\u0000/g, '')
              .replace(/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/g, '\uFFFD');
          }
          pushEvent(taskId, "tool_result", { id: tcId, toolName: event.toolName, output: outputStr, status: isToolResultError(event.result, event.status, event.isError) ? "error" : "complete" });
          receivedToolResultIds.add(tcId);

          const specialResult = parseJsonRecord(event.result);

          if (event.toolName === "push_content" && specialResult) {
            const pcItem = buildPushedContentCard(specialResult);
            // Dedup BEFORE pushing to SSE — prevents duplicate cards in the live stream.
            if (pcItem && addPushedContent(pcItem)) {
              pushEvent(taskId, "push_content", pcItem);
            }
          }

          if (event.toolName === "push_file" && specialResult) {
            const pfItem = buildPushedFileCard(specialResult);
            if (pfItem && addPushedContent(pfItem)) {
              pushEvent(taskId, "push_content", pfItem);
            }
          }

          if (event.toolName === "agent_todo" && specialResult) {
            pushEvent(taskId, "todo_update", specialResult);
          }

          if (event.toolName === "ask_user" && specialResult) {
            const r = specialResult;
            const answeredToolCallId = typeof r.toolCallId === "string" && r.toolCallId
              ? r.toolCallId
              : (typeof event.id === "string" && event.id ? event.id : undefined);
            pushEvent(taskId, "ask_user_answered", {
              taskId: event.taskId,
              answer: r.answer,
              ...(answeredToolCallId ? { toolCallId: answeredToolCallId } : {}),
            });
          }

          if (event.toolName === "workflow_run" && typeof event.result === "object" && event.result !== null) {
            const r = event.result as Record<string, unknown>;
            if (r.status === "completed" && r.results) {
              pushEvent(taskId, "workflow_complete", {
                status: r.status,
                goal: r.goal,
                totalAgents: (r.results as unknown[]).length,
                results: r.results,
              });
            }
            // Background mode: register the workflowId so subsequent workflow_*
            // events from this background workflow are accepted by the SSE filter.
            if (r.status === "dispatched" && typeof r.workflowId === "string") {
              sessionWorkflowIds.add(r.workflowId);
              logInfo(`[SSE ${taskId}] registered background workflow ${r.workflowId}`);
            }
          }
          // Sync finish summary into fullContent when the agent put its real answer
          // in the finish summary instead of the conversation text. This ensures
          // the answer is immediately visible in the SSE stream and not just in the
          // final persisted record.
          // NOTE: We append rather than replace to avoid losing previously streamed content
          // (which causes "content disappearing" when the agent loop runs multiple rounds).
          if (event.toolName === "finish" && typeof event.result === "object" && event.result !== null) {
            const r = event.result as Record<string, unknown>;
            const summary = typeof r.summary === "string" ? r.summary : "";
            const cleanStream = fullContent.replace(finishArtifactRe, "").trimEnd();
            if (summary.trim().length > cleanStream.length * 2 && summary.trim().length > 100) {
              // Append summary instead of replacing — preserves all streamed content
              fullContent = fullContent + "\n\n" + summary;
              pushEvent(taskId, "content_delta", {
                delta: summary,
                taskId,
                turn: event.turn,
                synthetic: true,  // Flag: this is a backfill, not live streaming
              });
              pushEvent(taskId, "content", { content: summary, accumulated: fullContent.replace(finishArtifactRe, "").trimEnd() });
              logInfo(`[Agent] Appended finish summary to content (${summary.length} chars, total stream now ${fullContent.length} chars)`);
            }
          }

          // Trigger draft persistence so tool call results survive server crashes
          scheduleDraftUpdate();
          break;
        }

        case "progress":
          pushEvent(taskId, "progress", event.progress);
          break;

        case "compaction":
          pushEvent(taskId, "compaction", {
            taskId: event.taskId,
            turn: event.turn,
            method: event.method,
            tokensSaved: event.tokensSaved,
          });
          break;

        case "advisory_limit_reached":
          pushEvent(taskId, "advisory_limit_reached", {
            taskId: event.taskId,
            turn: event.turn,
          });
          break;

        case "complete":
          pushEvent(taskId, "complete", { taskId: event.taskId, output: event.output, toolCalls });
          break;

        case "error":
          pushEvent(taskId, "error", {
            taskId: event.taskId,
            error: event.error,
            ...(event.code ? { code: event.code } : {}),
          });
          break;

        case "cancelled":
          pushEvent(taskId, "cancelled", { taskId: event.taskId });
          break;
        case 'subagent_start':
        case 'subagent_end':
          pushEvent(taskId, event.type, event);
          break;
      default:
        if (String(event.type).startsWith('workflow_')) {
          pushEvent(taskId, 'workflow_event', event);
        }
        break;
      }
      // A Java event can produce several UI frames. Advance its resume cursor
      // only on the last frame, after all earlier derived frames were delivered.
      frames.forEach((frame, index) => taskEventBuffer.push(frame.id, frame.type, frame.data, index === frames.length - 1 ? event.sseId : undefined));
    };

    // Fire-and-forget the agent run in the background (with concurrency limit)
    const useGenerator = process.env.DA_GENERATOR_RUN === "true";
    const publishCanonicalTerminal = async (canonical: RepoAgentTask): Promise<void> => {
      await projectRemoteTerminal(await getPool(), canonical, tenantOf(c));
      const hasCanonicalDone = taskEventBuffer.getEvents(taskId).some(event =>
        event.event === 'done'
        && (event.data as { status?: string })?.status === canonical.status
      );
      if (!hasCanonicalDone) {
        taskEventBuffer.push(taskId, 'done', {
          taskId,
          status: canonical.status,
          recovered: true,
          ...(canonical.output ? { output: canonical.output } : {}),
          ...(canonical.error ? { error: canonical.error } : {}),
        });
      }
      taskEventBuffer.markCompleted(taskId);
    };
    const runPromise = (async () => {
      const slotTicket = await agentRunSlots.acquire(tenantOf(c) + ':' + body.sessionId, {
        onQueueUpdate: update => taskEventBuffer.push(taskId, 'run_queued', update),
      });
      try {
        const runOptions = {
          input: body.input,
          mediaIds: body.mediaIds,
          agentType: body.agentType || "general",
          taskId,
          sessionId: body.sessionId,
          tenantId: tenantOf(c),
          maxTurns: body.maxTurns,
          scope: await resolveEffectiveScope(body, session, tenantOf(c)),
          teamId: body.teamId,
          settingsRef: body.settingsRef,
          sessionMemoryRef: body.sessionMemoryRef,
        };

        const result = useGenerator
          ? await (async () => {
              const gen = engine.runSingleGenerator({ ...runOptions });
              let genResult: AgentResult | undefined;
              while (true) {
                const next = await gen.next();
                if (next.done) {
                  genResult = next.value;
                  break;
                }
                onEvent(next.value as AgentEvent);
              }
              return genResult!;
            })()
          : await engine.runSingle({ ...runOptions, onEvent });

        // ── Final save (inside IIFE, guaranteed to execute) ──
        draftWrites.cancelTimer();

        // Wait for any in-flight flushDraftUpdate to complete before the final save
        // to prevent concurrent writes to the same message row.
        if (draftWrites.tail) { await draftWrites.tail; }

        const agentFailed = result.output?.startsWith("Agent failed:") ?? false;
        const resultStatus = agentFailed ? "failed" : (result.status ?? "completed");
        const canonical = await repos.agentTask.get(taskId);
        if (canonical
          && ['completed', 'failed', 'cancelled'].includes(canonical.status)
          && canonical.status !== resultStatus) {
          await publishCanonicalTerminal(canonical);
          return result;
        }
        const terminalToolCalls = [
          ...backfillFinalToolCalls(toolCalls, result.toolCalls, receivedToolResultIds),
          ...finalizeIncompleteToolCalls(toolCalls, resultStatus, receivedToolResultIds),
        ];
        for (const call of terminalToolCalls) { taskEventBuffer.push(taskId, 'tool_result', { id: call.id, toolName: call.toolName, output: call.output ?? '', status: call.status === 'error' ? 'error' : 'complete' }); }

        // result.output is the agent's final answer (selected by bestOutput priority:
        // pushedContent > accumulatedContent > lastAssistantContent > finishSummary).
        // fullContent is the running total of ALL streamed text across ALL turns.
        // result.output is authoritative — it is assembled by AgentRunner from
        // accumulatedContent/lastAssistantContent, which already handles multi-turn
        // continuation correctly. Only fall back to fullContent when result.output is
        // empty (e.g. agent crashed before producing any final answer).
        // NOTE: fullContent can be polluted by recovery retries (max_tokens / tool_call
        // truncation) that re-stream the same turn. content_reset events mitigate this,
        // but preferring result.output avoids any residual risk of duplicated content.
        let savedContent = result.output || result.question || fullContent || "";

        // Strip legacy "Used tools: [...]" artifacts from persisted output
        // (covers all tool names, not just finish).
        savedContent = savedContent.replace(USED_TOOLS_ARTIFACT_RE, "").trimEnd();

        if (!savedContent && pushedContents.length > 0) {
          savedContent = `[${pushedContents.length}个内容卡片已推送]`;
        }

        // Fallback: ensure the message always has visible content so the
        // response doesn't appear to "disappear" after an abnormal run.
        if (!savedContent) {
          savedContent = "[本次执行未产生文本输出]";
        }

        // Preserve taskId in metadata so the frontend can match the streaming
        // message (temp ID) to this persisted message (UUID) during reload.
        const metadata: Record<string, unknown> = { draft: false, taskId };
        if (pushedContents.length > 0) {
          metadata.pushedContents = pushedContents;
        }

        // Process trace: combine model thinking + all streaming text into the gray section.
        // - thinkingContent: <think/> blocks + API reasoning (always included)
        // - fullContent: all visible streaming text (included only if different from savedContent
        //   to avoid duplicating the final answer in simple Q&A scenarios)
        const processTrace: string[] = [];
        if (thinkingContent) { processTrace.push(thinkingContent); }
        if (fullContent) {
          const cleanedStream = fullContent.replace(finishArtifactRe, "").trimEnd();
          if (cleanedStream && cleanedStream !== savedContent) {
            processTrace.push(cleanedStream);
          }
        }
        if (processTrace.length > 0) {
          metadata.thinkingContent = processTrace.join("\n\n---\n\n");
        }

        if (toolCalls.length > 0) {
          metadata.toolCalls = toolCalls.map((tc) => ({
            id: tc.id,
            toolName: tc.toolName,
            status: tc.status,
            inputSummary: JSON.stringify(tc.input).slice(0, 200),
            outputSummary: (tc.output || "").slice(0, 200),
          }));
        }

        // v0.9.4+: 从 taskEventBuffer 构建精确的 timeline events[] 并持久化。
        try {
          const bufferedEvents = taskEventBuffer.getEvents(taskId);
          logInfo(`[Agent] Building timeline events for task ${taskId}: ${bufferedEvents.length} buffered events`);
          if (bufferedEvents.length > 0) {
            const timelineEvents = buildTimelineFromBuffer(bufferedEvents);
            logInfo(`[Agent] Built ${timelineEvents.length} timeline events from buffer`);
            if (timelineEvents.length > 0) {
              metadata.events = timelineEvents;
            }
          }
        } catch (eventsErr) {
          logWarn(`[Agent] Failed to build timeline events for task ${taskId}:`, eventsErr instanceof Error ? eventsErr.message : String(eventsErr));
        }

        // Update draft message with final content
        await repos.message.updateContent(draftMsg.id, savedContent || "", metadata);

        // Mark the buffer as completed and push the done event
        taskEventBuffer.markCompleted(taskId);
        taskEventBuffer.push(taskId, "done", {
          taskId: result.taskId,
          status: resultStatus,
          output: result.output || savedContent || undefined,
          ...(result.error ? { error: result.error } : {}),
          ...(result.code ? { code: result.code } : {}),
          turnsUsed: result.turnsUsed,
          usage: result.usage,
          compactionEvents: result.compactionEvents,
          estimatedCostUsd: result.estimatedCostUsd,
        });

        return result;
      } catch (err) {
        draftWrites.cancelTimer();
        const errInfo = getAgentEngineErrorInfo(err);
        const errorMsg = errInfo.message;
        logErrorOutput(`[Agent] Task ${taskId} failed in session ${body.sessionId}: ${errorMsg}`, err instanceof Error ? err.stack : '');
        // A pending draft write must never land after the terminal projection.
        const disposition = await agentFailureDisposition(draftWrites.tail, () => repos.agentTask.get(taskId));
        const canonical = disposition.canonical;
        let lookupFailed = disposition.kind === 'recovering';
        if (canonical && disposition.kind === 'terminal') {
          try {
            await publishCanonicalTerminal(canonical);
            return;
          } catch { lookupFailed = true; }
        }
        if (lookupFailed || canonical?.engineTaskId) {
          // Preserve real cards, tool results and partial output. A transport
          // failure says nothing about the remote execution's outcome.
          try {
            const existing = (await repos.message.list(body.sessionId)).find(message => message.id === draftMsg.id);
            if (existing) {
              const meta = parseJsonRecord(existing.metadata) ?? {};
              await repos.message.updateContent(draftMsg.id, fullContent || existing.content || '', {
                ...meta, draft: true, taskId,
                ...(thinkingContent ? { thinkingContent } : {}),
                ...(pushedContents.length ? { pushedContents } : {}),
                ...(toolCalls.length ? { toolCalls } : {}),
                recovery: { state: 'recovering', diagnostic: errorMsg, toolResults: 'unavailable' },
              });
            }
          } catch { /* Recovery worker retains canonical ownership. */ }
          taskEventBuffer.push(taskId, "done", { taskId, status: "recovering", recovery: true });
          return;
        }
        taskEventBuffer.markCompleted(taskId);
        taskEventBuffer.push(taskId, "error", {
          taskId, error: errorMsg, ...(errInfo.code ? { code: errInfo.code } : {}),
        });
        taskEventBuffer.push(taskId, "done", {
          taskId, status: "failed", error: errorMsg, ...(errInfo.code ? { code: errInfo.code } : {}),
        });
        // v0.9.4+: 即使失败也保存 events（让用户能看到失败前的完整推理过程）
        for (const call of finalizeIncompleteToolCalls(toolCalls, 'failed', receivedToolResultIds)) {
          taskEventBuffer.push(taskId, 'tool_result', {id:call.id,toolName:call.toolName,output:call.output ?? '',status:'error'});
        }
        const errMeta: Record<string, unknown> = { draft: false, taskId };
        if (thinkingContent) { errMeta.thinkingContent = thinkingContent; }
        if (toolCalls.length > 0) {
          errMeta.toolCalls = toolCalls.map((tc) => ({
            id: tc.id, toolName: tc.toolName, status: tc.status,
            inputSummary: JSON.stringify(tc.input).slice(0, 200),
            outputSummary: (tc.output || "").slice(0, 200),
          }));
        }
        try {
          const buffered = taskEventBuffer.getEvents(taskId);
          if (buffered.length > 0) {
            const timeline = buildTimelineFromBuffer(buffered);
            if (timeline.length > 0) { errMeta.events = timeline; }
          }
        } catch { /* non-critical */ }
        const errContent = fullContent || `Agent failed: ${errorMsg}`;
        await repos.message.updateContent(draftMsg.id, errContent, errMeta).catch(() => {});
        throw err;
      } finally {
        slotTicket.release();
        // Remote-only mode: the TS route no longer owns workflow lifecycle state,
        // so detach the listener as soon as the delegated task finishes.
        globalThis.__workflowEvents?.off("workflow", workflowEventHandler);
      }
    })();

    // The background run reports failures through the buffered SSE contract;
    // observe its rejection so disconnected clients cannot cause an unhandled
    // promise rejection in the server process.
    void runPromise.catch(() => {});

    // SSE stream: subscribe to buffer events and forward to client
    return stream(c, async (s) => {
      const sendEvent = (event: string, data: unknown, id?: string) => {
        try {
          // SSE 多行 data 规范：JSON.stringify 已转义换行，所以单行即可。
          // 加 id: 字段让客户端 EventSource / 手动 fetch 都能 Last-Event-ID 重连。
          const idLine = id ? `id: ${id}\n` : "";
          s.write(`${idLine}event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
        } catch (writeErr) {
          logWarn(`[SSE] write failed for event ${event}: ${writeErr instanceof Error ? writeErr.message : String(writeErr)}`);
        }
      };

      let aborted = false;
      let segmentEnded = false;

      // Keepalive heartbeat
      let keepaliveTimer: ReturnType<typeof setInterval> | null = setInterval(() => {
        if (!aborted) {
          s.write(": keepalive\n\n");
        }
      }, 15_000);

      // On client disconnect: do NOT cancel the task, just stop forwarding
      s.onAbort(() => {
        aborted = true;
        if (keepaliveTimer) {
          clearInterval(keepaliveTimer);
          keepaliveTimer = null;
        }
      });

      // Subscribe to live events from the buffer (callback now receives id)
      const sentIds = new Set<string>();
      const unsubscribe = taskEventBuffer.subscribe(taskId, (event, data, id, externalId) => {
        if (!aborted && !sentIds.has(id)) {
          sentIds.add(id);
          sendEvent(event, data, externalId ?? undefined);
          if (event === 'done') { segmentEnded = true; }
        }
      });
      for (const event of taskEventBuffer.getEvents(taskId)) {
        if (!aborted && !sentIds.has(event.id)) {
          sentIds.add(event.id);
          sendEvent(event.event, event.data, event.externalId ?? undefined);
          if (event.event === 'done') { segmentEnded = true; }
        }
      }

      try {
        // Wait until the buffer is marked completed (done event pushed)
        await new Promise<void>((resolve) => {
          const check = () => {
            if (aborted || segmentEnded || taskEventBuffer.isCompleted(taskId)) {
              resolve();
            } else {
              setTimeout(check, 500);
            }
          };
          check();
        });
      } finally {
        unsubscribe();
        if (keepaliveTimer) {
          clearInterval(keepaliveTimer);
          keepaliveTimer = null;
        }
      }
    });
  });

  // -----------------------------------------------------------------------
  // GET /stream/:taskId - Reconnect to a running (or completed) agent task
  // -----------------------------------------------------------------------
  // Replays all buffered events, then subscribes to live events if the task
  // is still running. If completed, replays and sends done immediately.
  // Returns 404 if the taskId is not found in the buffer (server restarted).
  //
  // v0.9.4+ 支持 Last-Event-ID 重连：客户端可通过 `Last-Event-ID` header
  // 或 `?lastEventId=` query 传入上次收到的最大事件 ID，服务端从该 ID
  // 之后开始重放（已发送过的不重发），减少重复事件。
  // -----------------------------------------------------------------------
  router.get("/stream/:taskId", async (c) => {
    const taskId = c.req.param("taskId");
    const ownedTask = await engine.getTaskStatus(taskId, undefined, tenantOf(c));
    if (!ownedTask) { return c.json({ error: "Task not found" }, 404); }

    if (!taskEventBuffer.has(taskId) && ['completed', 'failed', 'cancelled'].includes(ownedTask.status)) {
      // A resumed task can finish before the browser reconnects. Try Java's
      // authoritative stream first so a fast MCP/plugin turn still returns its
      // tool_call/tool_result frames instead of collapsing to only `done`.
      const proxyLastEventId = c.req.header("Last-Event-ID") || c.req.query("lastEventId") || null;
      const proxied = await proxyRemoteStream(
        c,
        taskId,
        proxyLastEventId,
        ownedTask.sessionId ?? undefined,
        tenantOf(c),
      );
      if (proxied.status !== 404) { return proxied; }

      // The in-memory replay expires before the canonical task record. A late
      // reconnect still needs a terminal frame when Java has already dropped
      // its stream; the persisted session messages own the full timeline.
      c.header("Content-Type", "text/event-stream");
      c.header("Cache-Control", "no-cache");
      c.header("Connection", "keep-alive");
      c.header("X-Accel-Buffering", "no");
      return stream(c, async (s) => {
        await s.write(`event: done\ndata: ${JSON.stringify({
          taskId,
          status: ownedTask.status,
          ...(typeof ownedTask.output === 'string' ? { output: ownedTask.output } : {}),
          ...(typeof ownedTask.error === 'string' ? { error: ownedTask.error } : {}),
          recovered: true,
        })}\n\n`);
        await s.write("event: reconnect_done\ndata: {}\n\n");
      });
    }

    const recoveringSegment = taskEventBuffer.getEvents(taskId).some(event =>
      event.event === 'done' && (event.data as { status?: string }).status === 'recovering');
    if (!taskEventBuffer.has(taskId) || (recoveringSegment && !taskEventBuffer.isCompleted(taskId))) {
      // Remote-only execution preserves request ownership and event state.
      // This handles the case where the TS server restarted (in-memory buffer lost)
      // but the Java service still has the task's event stream available.
      const proxyLastEventId = c.req.header("Last-Event-ID") || c.req.query("lastEventId") || null;
      const proxySessionId = ownedTask.sessionId ?? undefined;
      return proxyRemoteStream(c, taskId, proxyLastEventId, proxySessionId, tenantOf(c));
    }

    // Last-Event-ID 优先从 header 取，回退到 query 参数
    const lastEventId = c.req.header("Last-Event-ID") || c.req.query("lastEventId") || null;

    c.header("Content-Type", "text/event-stream");
    c.header("Cache-Control", "no-cache");
    c.header("Connection", "keep-alive");
    c.header("X-Accel-Buffering", "no");

    return stream(c, async (s) => {
      const sendEvent = (event: string, data: unknown, id?: string) => {
        const idLine = id ? `id: ${id}\n` : "";
        s.write(`${idLine}event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
      };

      let aborted = false;

      s.onAbort(() => { aborted = true; });

      // Keepalive heartbeat
      const keepaliveTimer = setInterval(() => {
        if (!aborted) { s.write(": keepalive\n\n"); }
      }, 15_000);

      // Replay buffered events (since lastEventId if provided, otherwise all)
      const history = lastEventId
        ? taskEventBuffer.getEventsSince(taskId, lastEventId)
        : taskEventBuffer.getEvents(taskId);
      for (const evt of history) {
        if (aborted) { break; }
        sendEvent(evt.event, evt.data, evt.externalId ?? undefined);
      }

      if (taskEventBuffer.isCompleted(taskId)) {
        // Task already done — replay included the done event, just close
        if (!aborted) { s.write("event: reconnect_done\ndata: {}\n\n"); }
      } else {
        // Task still running — subscribe to live events
        const unsubscribe = taskEventBuffer.subscribe(taskId, (event, data, _id, externalId) => {
          if (!aborted) { sendEvent(event, data, externalId ?? undefined); }
        });

        // Wait until the task completes or the client disconnects
        await new Promise<void>((resolve) => {
          const check = () => {
            if (aborted || taskEventBuffer.isCompleted(taskId)) {
              resolve();
            } else {
              setTimeout(check, 500);
            }
          };
          check();
        });

        unsubscribe();
      }

      clearInterval(keepaliveTimer);
    });
  });

  // -----------------------------------------------------------------------
  // POST /run-coordinated - Run a coordinated multi-agent workflow
  // -----------------------------------------------------------------------
  router.post("/run-coordinated", async (c) => {
    const body = await c.req.json<RunCoordinatedRequest>();

    if (!body.sessionId || !body.input || !body.teamId) {
      return c.json(
        { error: "sessionId, input and teamId are required" },
        400,
      );
    }

    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    const session = await tenant.session.get(body.sessionId);
    if (!session) {
      return c.json({ error: "Session not found" }, 404);
    }

    const team = await repos.agentTeam.get(body.teamId);
    if (!team || team.isActive === false) {
      return c.json({ error: "Agent team not found" }, 404);
    }

    // Save user message to the chat session
    await repos.message.create(body.sessionId, "user", body.input);

    // Auto-name the session from this first user message (fire-and-forget)
    void autoNameSession(tenant, body.sessionId, body.input);

    // Run the coordinated workflow in the background. We return the parent
    // task ID immediately and let the client poll for results.
    const parentTaskId = await startCoordinatedRun(
      engine,
      body.input,
      body.sessionId,
      body.teamId,
      tenantOf(c),
    );

    return c.json({
      taskId: parentTaskId,
      status: "running",
    });
  });

  // -----------------------------------------------------------------------
  // POST /run-skill - Run a skill as an agent task
  // -----------------------------------------------------------------------
  router.post("/run-skill", async (c) => {
    const body = await c.req.json<RunSkillRequest>();

    if (!body.sessionId || !body.skillId) {
      return c.json(
        { error: "sessionId and skillId are required" },
        400,
      );
    }

    if (!body.useAgentSkills && (!body.variables || typeof body.variables !== "object")) {
      return c.json(
        { error: "variables must be a non-null object" },
        400,
      );
    }

    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    const session = await tenant.session.get(body.sessionId);
    if (!session) {
      return c.json({ error: "Session not found" }, 404);
    }

    try {
      let skillName: string;

      if (body.useAgentSkills) {
        // Look up skill from agent_skills table — tenant-scoped (SEC-003 M2):
        // cross-tenant manual skillIds are invisible here and fall into the 404
        // branch below; shared rows (builtin/plugin/hub) remain visible.
        const agentSkill = await tenant.agentSkill.get(body.skillId);
        if (!agentSkill) {
          return c.json({ error: `Agent skill "${body.skillId}" not found.` }, 404);
        }
        if (agentSkill.isActive === false) {
          return c.json({ error: `Agent skill "${body.skillId}" is disabled.` }, 409);
        }
        skillName = agentSkill.name;
      } else {
        // Fetch the display name from the remote Java skill catalog.
        const skill = await engine.getSkill(body.skillId, tenantOf(c));
        if (!skill) {
          return c.json({ error: `Skill "${body.skillId}" not found.` }, 404);
        }

        skillName = skill.name;
      }

      // Build the full user input
      const userInput = body.input ?? "Execute the skill task.";

      // Save user message to the chat session
      await repos.message.create(
        body.sessionId,
        "user",
        `[Skill: ${skillName}] ${userInput}`,
      );

      // Auto-name the session from the skill input (fire-and-forget)
      void autoNameSession(tenant, body.sessionId, userInput);

      // Delegate the complete skill contract to the remote Java engine.
      const generator = engine.runSkill({
        sessionId: body.sessionId,
        tenantId: tenantOf(c),
        skillId: body.skillId,
        variables: body.variables,
        input: userInput,
        kbId: body.kbId,
        useAgentSkills: body.useAgentSkills,
      });
      let next = await generator.next();
      while (!next.done) {
        next = await generator.next();
      }
      const result = next.value;

      // Save assistant response to the chat session
      if (result.output) {
        await repos.message.create(
          body.sessionId,
          "assistant",
          result.output,
        );
      }

      return c.json({
        taskId: result.taskId,
        status: result.status ?? "completed",
        question: result.question,
        options: result.options,
        output: result.output,
        turnsUsed: result.turnsUsed,
        usage: result.usage,
        estimatedCostUsd: result.estimatedCostUsd,
        skillName: skillName,
      });
    } catch (err) {
      const errInfo = getAgentEngineErrorInfo(err);
      return c.json(
        {
          taskId: null,
          status: "failed",
          error: errInfo.message,
          ...(errInfo.code ? { code: errInfo.code } : {}),
        },
        errInfo.httpStatus,
      );
    }
  });

  // -----------------------------------------------------------------------
  // GET /usage/:sessionId - Query OTel-derived usage for a session or one task
  // -----------------------------------------------------------------------
  router.get("/usage/:sessionId", async (c) => {
    const sessionId = c.req.param("sessionId");
    const taskId = c.req.query("taskId");
    const tenantId = tenantOf(c);
    const repos = await getRepos();
    const session = await repos.forTenant(tenantId).session.get(sessionId);
    if (!session) {
      return c.json({ error: "Session not found" }, 404);
    }
    try {
      if (taskId) {
        const task = await engine.getTaskStatus(taskId, sessionId, tenantId);
        if (!task || task.sessionId !== sessionId) {
          return c.json({ error: "Task not found" }, 404);
        }
      }
    } catch {
      return c.json({
        available: false,
        code: "METRICS_QUERY_UNAVAILABLE",
      });
    }
    if (!DEEPANALYZE_CONFIG.telemetry.metricsQueryUrl) {
      return c.json({
        available: false,
        code: "METRICS_NOT_CONFIGURED",
      });
    }

    try {
      const { queryLlmUsage } = await import("../../services/telemetry/prometheus-usage.js");
      return c.json(await queryLlmUsage({ sessionId, ...(taskId ? { taskId } : {}) }));
    } catch {
      return c.json({
        available: false,
        code: "METRICS_QUERY_UNAVAILABLE",
      });
    }
  });

  // -----------------------------------------------------------------------
  // GET /tasks/:sessionId - List agent tasks for a session
  // -----------------------------------------------------------------------
  router.get("/tasks/:sessionId", async (c) => {
    const sessionId = c.req.param("sessionId");

    const tasks = await engine.listSessionTasks(sessionId, tenantOf(c));

    return c.json(tasks.map(taskToResponse));
  });

  // -----------------------------------------------------------------------
  // GET /task/:taskId - Get a single task status
  // -----------------------------------------------------------------------
  router.get("/task/:taskId", async (c) => {
    const taskId = c.req.param("taskId");

    const sessionId = c.req.query("sessionId");
    const task = await engine.getTaskStatus(taskId, sessionId, tenantOf(c));
    if (!task) {
      return c.json({ error: "Task not found" }, 404);
    }

    return c.json(taskToResponse(task));
  });

  // -----------------------------------------------------------------------
  // POST /cancel/:taskId - Cancel a running task
  // -----------------------------------------------------------------------
  router.post("/cancel/:taskId", async (c) => {
    const taskId = c.req.param("taskId");
    const tenantId = tenantOf(c);
    const task = await engine.getTaskStatus(taskId, undefined, tenantId);
    if (!task) { return c.json({ error: "Task not found" }, 404); }
    const cancelled = await engine.cancel(taskId, task.sessionId ?? undefined, tenantId);
    if (!cancelled) {
      return c.json(
        { error: "Task not found or not running" },
        404,
      );
    }

    return c.json({ taskId, status: "cancelled" });
  });

  // -----------------------------------------------------------------------
  // POST /message/:taskId - Send user reply to a pending ask_user question
  // -----------------------------------------------------------------------
  router.post("/message/:taskId", async (c) => {
    const taskId = c.req.param("taskId");
    const body = await c.req.json<{ answer?: string; toolCallId?: string }>().catch(() => ({} as { answer?: string; toolCallId?: string }));

    if (!body.answer) {
      return c.json({ error: "answer is required" }, 400);
    }

    const tenantId = tenantOf(c);
    const task = await engine.getTaskStatus(taskId, undefined, tenantId);
    if (!task) { return c.json({ error: "Task not found" }, 404); }
    const resolved = await engine.resolveUserAnswer(
      taskId,
      body.answer,
      task.sessionId ?? undefined,
      tenantId,
      body.toolCallId,
    );
    if (!resolved) {
      return c.json({ error: "No pending question for this task" }, 404);
    }

    taskEventBuffer.clearCompleted(taskId);

    return c.json({ taskId, status: "answered" });
  });

  // -----------------------------------------------------------------------
  // POST /resume/:taskId - Resume an interrupted task with a user's answer
  // -----------------------------------------------------------------------
  router.post("/resume/:taskId", async (c) => {
    const taskId = c.req.param("taskId");
    const body = await c.req.json<{ answer?: string; toolCallId?: string }>().catch(
      () => ({} as { answer?: string; toolCallId?: string }),
    );
    const idempotencyKey = c.req.header("Idempotency-Key")?.trim();
    if (!idempotencyKey) {
      return c.json({ error: "Idempotency-Key header is required", code: "ENGINE_VALIDATION" }, 400);
    }
    if (!body.answer?.trim()) {
      return c.json({ error: "answer is required", code: "ENGINE_VALIDATION" }, 400);
    }
    if (body.toolCallId !== undefined && (!body.toolCallId || body.toolCallId.trim() !== body.toolCallId)) {
      return c.json({ error: "toolCallId must be trimmed and non-empty", code: "ENGINE_VALIDATION" }, 400);
    }

    const tenantId = tenantOf(c);
    const task = await engine.getTaskStatus(taskId, c.req.query("sessionId"), tenantId);
    if (!task) {
      return c.json({ error: "Task not found" }, 404);
    }
    if (!engine.resumeTask) {
      return c.json({ error: "Task resume requires the remote agent engine", code: "ENGINE_TASK_NOT_RESUMABLE" }, 409);
    }

    try {
      const result = await engine.resumeTask(
        taskId,
        body.answer,
        idempotencyKey,
        task.sessionId ?? undefined,
        tenantId,
        body.toolCallId,
      );
      taskEventBuffer.clearCompleted(taskId);
      return c.json(result, result.duplicate ? 200 : 202);
    } catch (err) {
      const errInfo = getAgentEngineErrorInfo(err);
      return c.json(
        { error: errInfo.message, ...(errInfo.code ? { code: errInfo.code } : {}) },
        errInfo.httpStatus,
      );
    }
  });

  // -----------------------------------------------------------------------
  // POST /inject/:taskId - Inject a follow-up user message into a running task
  // This enables the coordinator to receive new instructions mid-execution.
  // The message is queued in the execution context and injected between turns.
  // -----------------------------------------------------------------------
  router.post("/inject/:taskId", async (c) => {
    const taskId = c.req.param("taskId");
    const body = await c.req.json<{ message?: string }>().catch(() => ({} as { message?: string }));

    if (!body.message) {
      return c.json({ error: "message is required" }, 400);
    }

    const tenantId = tenantOf(c);
    const task = await engine.getTaskStatus(taskId, undefined, tenantId);
    if (!task) { return c.json({ error: "Task not found" }, 404); }
    const result = await engine.injectMessage(taskId, body.message, task.sessionId ?? undefined, tenantId);
    if (!result.success) {
      return c.json({ error: "Task not found or already completed" }, 404);
    }

    return c.json({ taskId, status: "injected", queueLength: result.queueLength });
  });

  // -----------------------------------------------------------------------
  // POST /transcribe - Transcribe audio via ASR
  // Accepts both multipart/form-data (with "file" field) and raw audio body.
  // -----------------------------------------------------------------------
  router.post("/transcribe", async (c) => {
    const contentType = c.req.header("Content-Type") ?? "";
    if (!contentType.includes("multipart/form-data") && !contentType.startsWith("audio/") && !contentType.includes("octet-stream")) {
      return c.json({ error: "Expected multipart/form-data or audio/* content type" }, 400);
    }

    try {
      let audioBuf: ArrayBuffer;
      let audioFilename: string;

      if (contentType.includes("multipart/form-data")) {
        const body = await c.req.parseBody();
        const file = body["file"];
        if (!file || !(file instanceof Blob)) {
          return c.json({ error: "No 'file' field in multipart body" }, 400);
        }
        audioFilename = file instanceof File ? file.name : "recording.webm";
        audioBuf = await file.arrayBuffer();
      } else {
        audioBuf = await c.req.arrayBuffer();
        const ext = contentType.split("/").pop() ?? "webm";
        audioFilename = `recording.${ext}`;
      }

      if (audioBuf.byteLength === 0) {
        return c.json({ error: "Empty audio body" }, 400);
      }

      // SEC-003 M3：转写输入硬上限（DA_UPLOAD_MAX_TRANSCRIBE_MB，缺省 500MB）：
      // 在 CapabilityDispatcher（本地 Whisper / 远端 ASR）之前拒绝。
      const { maxTranscribeBytes } = getUploadLimits();
      if (audioBuf.byteLength > maxTranscribeBytes) {
        return c.json({ error: "file exceeds size limit", limitBytes: maxTranscribeBytes, fileSize: audioBuf.byteLength }, 413);
      }

      // CapabilityDispatcher.transcribeAudio() always tries local Whisper first
      const { CapabilityDispatcher } = await import("../../models/capability-dispatcher.js");
      const dispatcher = new CapabilityDispatcher();
      const result = await dispatcher.transcribeAudio(audioBuf, audioFilename);

      return c.json({
        text: result.text,
        language: result.language,
        duration: result.duration,
      });
    } catch (err) {
      const errorMsg = errorMessage(err);
      const { ASRConfigurationError } = await import("../../models/capability-dispatcher.js");
      if (err instanceof ASRConfigurationError) {
        return c.json(
          { error: `Transcription failed: ${errorMsg}`, code: "ASR_NOT_CONFIGURED" },
          400,
        );
      }
      return c.json(
        { error: `Transcription failed: ${errorMsg}`, code: AGENT_ENGINE_ERROR_CODES.internal },
        500,
      );
    }
  });

  return router;
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/**
 * Convert an AgentTask to a JSON-friendly response object.
 * Maps snake_case DB fields to camelCase for the API.
 */
function taskToResponse(task: AgentTask) {
  return {
    id: task.id,
    agentType: task.agentType,
    status: task.status,
    input: task.input,
    output: task.output,
    error: task.error,
    parentId: task.parentId,
    sessionId: task.sessionId,
    createdAt: task.createdAt,
    completedAt: task.completedAt,
    resumeState: task.resumeState,
    resumable: task.resumable,
    lastEventId: task.lastEventId,
  };
}

/**
 * Start a coordinated run in the background. Returns the parent task ID
 * immediately while the workflow continues executing.
 */
async function startCoordinatedRun(
  engine: AgentEngine,
  input: string,
  sessionId: string,
  teamId: string,
  tenantId?: string,
): Promise<string> {
  let resolveStarted!: (id: string) => void;
  let rejectStarted!: (error: unknown) => void;
  const started = new Promise<string>((resolve, reject) => { resolveStarted = resolve; rejectStarted = reject; });
  // Fire off the coordinated run without awaiting it.
  const runPromise = engine.runCoordinated(input, {
    sessionId,
    tenantId,
    teamId,
    onTaskStarted: resolveStarted,
  });
  void runPromise.then(result => resolveStarted(result.taskId), rejectStarted);

  // When it completes, save the synthesis as an assistant message.
  runPromise.then(async (result) => {
    if (result.synthesis) {
      try {
        const repos = await getRepos();
        await repos.message.create(sessionId, "assistant", result.synthesis);
      } catch { /* session may have been deleted */ }
    }
  }).catch(async (err) => {
    const errorMsg = errorMessage(err);
    try {
      const repos = await getRepos();
      await repos.message.create(
        sessionId,
        "assistant",
        `Coordinated workflow failed: ${errorMsg}`,
      );
    } catch { /* session may have been deleted */ }
  });

  return started;
}
