// SPDX-License-Identifier: Apache-2.0
// BFF control plane only: Java executes preprocessing; knowledge-service owns parsing/indexing.
import { Hono } from "hono";
import { join } from "node:path";
import { readFile, stat } from "node:fs/promises";
import { getRepos } from "../../store/repos/index.js";
import { tenantOf } from "../utils/tenant.js";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { knowledgeServiceHeaders } from "../knowledge-service-auth.js";
import { errorMessage } from "../../utils/errors.ts";
import { logErrorOutput, logInfo } from "../../utils/logger.js";
export const knowledgePreprocessRoutes = new Hono();
const STATUS_ACTIVE = new Set(["running", "pending", "awaiting_answer"]);
const ACTIVE_RESUME_STATES = new Set(["awaiting_answer", "resume_in_flight"]);

function isActivePreprocessTask(task: { status?: string; resumeState?: unknown }): boolean {
  return STATUS_ACTIVE.has(task.status ?? "") || ACTIVE_RESUME_STATES.has(String(task.resumeState ?? ""));
}

knowledgePreprocessRoutes.use("*", async (c, next) => {
  if (!DEEPANALYZE_CONFIG.knowledgeServiceUrl) return c.json({ error: "Knowledge service is not configured", retryable: true }, 503);
  const kbId = c.req.param("kbId");
  if (kbId && !/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(kbId)) return c.json({ error: "Knowledge base not found" }, 404);
  return next();
});
async function updatePreprocessState(kbId: string, tenantId: string, fields: Record<string, unknown>): Promise<void> {
  const response = await fetch(DEEPANALYZE_CONFIG.knowledgeServiceUrl.replace(/\/$/, "") + "/api/knowledge/kbs/" + encodeURIComponent(kbId), {
    method: "PUT", headers: (() => { const h = knowledgeServiceHeaders(tenantId); h.set("Content-Type", "application/json"); return h; })(),
    body: JSON.stringify(fields), redirect: "error", signal: AbortSignal.timeout(15_000),
  });
  if (!response.ok) throw new Error("Knowledge preprocessing state update failed: " + response.status);
}

/**
 * Extract the last ```json:stats fenced block from a preprocessing report and
 * parse it as JSON. Uses brace-balanced extraction (not a non-greedy regex) so
 * nested objects in the stats payload don't truncate the match prematurely.
 *
 * Returns null if no block is found or the JSON is unparseable.
 */
function extractBalancedJsonObject(text: string): Record<string, unknown> | null {
  if (!text) { return null; }
  // Find all ```json:stats fenced blocks.
  const blocks = text.match(/```json:stats\s*\n([\s\S]*?)```/g);
  if (!blocks || blocks.length === 0) { return null; }
  const lastBlock = blocks[blocks.length - 1];
  const fenceStart = lastBlock.indexOf("\n");
  const fenceEnd = lastBlock.lastIndexOf("```");
  if (fenceStart < 0 || fenceEnd <= fenceStart) { return null; }
  const raw = lastBlock.slice(fenceStart + 1, fenceEnd).trim();
  // Brace-balanced extraction of the first complete top-level object.
  let depth = 0;
  let start = -1;
  let inString = false;
  let escape = false;
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (inString) {
      if (escape) { escape = false; continue; }
      if (ch === "\\") { escape = true; continue; }
      if (ch === '"') { inString = false; }
      continue;
    }
    if (ch === '"') { inString = true; continue; }
    if (ch === "{") {
      if (depth === 0) { start = i; }
      depth++;
    } else if (ch === "}") {
      depth--;
      if (depth === 0 && start >= 0) {
        try {
          return JSON.parse(raw.slice(start, i + 1));
        } catch {
          return null;
        }
      }
    }
  }
  return null;
}

/** Truncate to N chars with an ellipsis marker, used for activity/error previews. */
function truncateText(s: string | undefined | null, max = 120): string | undefined {
  if (!s) { return undefined; }
  const trimmed = s.trim().replace(/\s+/g, " ");
  if (trimmed.length <= max) { return trimmed; }
  return trimmed.slice(0, max) + "…";
}

// =============================================================================
// POST /kbs/:kbId/preprocess - Run knowledge base deep preprocessing
// Triggers the "知识库预处理" built-in skill as a background agent task.
// This generates overview documents, restores fragmented tables, audits image
// quality, detects handwritten annotations, retries parse failures, merges
// fragmented tables, and writes a final preprocessing report.
// =============================================================================

knowledgePreprocessRoutes.post("/kbs/:kbId/preprocess", async (c) => {
  const kbId = c.req.param("kbId");

  try {
    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    const kb = await tenant.knowledgeBase.get(kbId);
    if (!kb) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    // Check if preprocessing is already running for this KB
    // Use the agent engine to check for active tasks in preprocessing sessions.
    // Match by kbScope (robust to KB renames) plus "[预处理]" title prefix
    // (excludes user-visible analysis sessions that happen to share the same kbScope).
    const preprocessSessions = (await tenant.session.list()).filter((s) => {
      try {
        const scope = s.kbScope ? JSON.parse(s.kbScope) : null;
        return scope?.kbId === kbId && (s.title ?? "").startsWith("[预处理]");
      } catch {
        return false;
      }
    });    let preprocessingRunning = false;
    if (preprocessSessions.length > 0) {
      try {
        const { getAgentEngine } = await import("../../services/agent/engine/agent-engine-factory.js");
        const engine = await getAgentEngine();
        for (const ps of preprocessSessions) {
          const tasks = await engine.listSessionTasks(ps.id, tenantOf(c));
          const hasRunning = tasks.some(
            (t) => isActivePreprocessTask(t),
          );
          if (hasRunning) {
            preprocessingRunning = true;
            break;
          }
        }
      } catch {
        return c.json({ error: "Agent task state unavailable", retryable: true }, 503);
      }
    }
    if (preprocessingRunning) {
      return c.json({ error: "该知识库已有预处理任务正在运行" }, 409);
    }

    // Create a temporary session for the preprocessing task
    // SEC-003 M2：写入认证租户 —— 否则 hub 模式下 org 用户的预处理会话
    // 对其自身租户过滤的 running 检查（409 去重）与取消路径不可见
    const session = await repos.session.create(
      `[预处理] ${kb.name}`,
      { kbId },
      tenantOf(c),
    );

    // Save a user message to the session
    await repos.message.create(
      session.id,
      "user",
      `[预处理] 请对知识库 ${kb.name} (${kbId}) 执行全量深度预处理。`,
    );

    const runStartedAt = Date.now();
    // Run the agent in the background (non-blocking)
    const { getAgentEngine } = await import(
      "../../services/agent/engine/agent-engine-factory.js"
    );
    const engine = await getAgentEngine();
    const runPromise = engine.runSingle({
      input: `请对当前知识库执行全量深度预处理，生成全局概览文档、还原多页表格、校验图片VLM内容质量、检测手写批注。知识库名称: ${kb.name}`,
      agentType: "general",
      sessionId: session.id,
      tenantId: tenantOf(c),
      scope: { kbIds: [kbId] },
    });

    // Don't await — let it run in background, but save the assistant message when done.
    // Success/failure detection: the skill is required to write
    // `wiki/{kbId}/_preprocessing/preprocessing_report.md` as its final step.
    // If that file does not exist after the agent resolves, the run is treated
    // as failed (LLM provider error, API key invalid, agent interrupted, etc).
    runPromise.then(async (result) => {
      try {
        if (isActivePreprocessTask(result)) {
          logInfo(`[Preprocessing] Waiting for user interaction on KB ${kbId}`);
          return;
        }
        await repos.message.create(
          session.id,
          "assistant",
          result.output || "(预处理完成)",
        );
        const reportPath = join(
          DEEPANALYZE_CONFIG.dataDir,
          "wiki",
          kbId,
          "_preprocessing",
          "preprocessing_report.md",
        );
        const reportStat = await stat(reportPath).catch(() => null);
        if (reportStat && reportStat.mtimeMs >= runStartedAt) {
          await updatePreprocessState(kbId, tenantOf(c), {
            lastPreprocessedAt: new Date(),
            lastPreprocessStatus: "success",
            lastPreprocessError: null,
          });
          logInfo(`[Preprocessing] Completed for KB ${kbId}, report generated`);
        } else {
          // Report file missing = preprocessing did not finish cleanly.
          const reason = truncateText(result.output, 500) || "预处理未生成报告文件";
          await updatePreprocessState(kbId, tenantOf(c), {
            lastPreprocessStatus: "failed",
            lastPreprocessError: reason,
          });
          logErrorOutput(
            `[Preprocessing] Failed for KB ${kbId}: report file not generated`,
          );
        }
      } catch (err) {
        logErrorOutput(`[Preprocessing] Callback error for KB ${kbId}:`, err);
      }
    }).catch(async (err) => {
      const reason = truncateText(errorMessage(err), 500) || "Agent runtime error";
      try {
        await updatePreprocessState(kbId, tenantOf(c), {
          lastPreprocessStatus: "failed",
          lastPreprocessError: reason,
        });
      } catch {
        // Best-effort — don't mask the original error
      }
      logErrorOutput(
        `[Preprocessing] Background task failed for KB ${kbId}:`,
        errorMessage(err),
      );
    });

    return c.json({
      message: `预处理已启动，知识库: ${kb.name}`,
      sessionId: session.id,
      kbId,
    });
  } catch (err) {
    return c.json({
      error: "启动预处理失败",
      detail: errorMessage(err),
    }, 500);
  }
});

// =============================================================================
// GET /kbs/:kbId/preprocess/status - Check preprocessing status
// =============================================================================

knowledgePreprocessRoutes.get("/kbs/:kbId/preprocess/status", async (c) => {
  const kbId = c.req.param("kbId");

  try {
    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    const kb = await tenant.knowledgeBase.get(kbId);
    if (!kb) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    // Match by kbScope (robust to KB renames) plus "[预处理]" title prefix
    // (excludes user-visible analysis sessions that happen to share the same kbScope).
    const preprocessSessions = (await tenant.session.list()).filter((s) => {
      try {
        const scope = s.kbScope ? JSON.parse(s.kbScope) : null;
        return scope?.kbId === kbId && (s.title ?? "").startsWith("[预处理]");
      } catch {
        return false;
      }
    });

    let running = false;
    let sessionId: string | undefined;
    let startedAt: string | undefined;

    if (preprocessSessions.length > 0) {
      try {
        const { getAgentEngine } = await import("../../services/agent/engine/agent-engine-factory.js");
        const engine = await getAgentEngine();
        for (const ps of preprocessSessions) {
          const tasks = await engine.listSessionTasks(ps.id, tenantOf(c));
          const activeTask = tasks.find(
            (t) => isActivePreprocessTask(t),
          );
          if (activeTask) {
            running = true;
            sessionId = ps.id;
            startedAt = activeTask.createdAt || undefined;
            break;
          }
        }
      } catch {
        return c.json({ error: "Agent task state unavailable", retryable: true }, 503);
      }
    }

    // Live activity preview — newest assistant message in the running session,
    // truncated to 120 chars for the UI spinner subtitle.
    let currentActivity: string | undefined;
    if (running && sessionId) {
      try {
        const msgs = await repos.message.list(sessionId);
        const lastAssistant = [...msgs].reverse().find((m) => m.role === "assistant");
        currentActivity = truncateText(lastAssistant?.content, 120);
      } catch {
        // Best-effort — leave currentActivity undefined
      }
    }

    // Last report preview (content + parsed stats). Read from disk so the UI
    // can show a summary even on a fresh page load, without polling.
    let lastReport: { content: string; stats: Record<string, unknown> | null } | null = null;
    const reportPath = join(
      DEEPANALYZE_CONFIG.dataDir,
      "wiki",
      kbId,
      "_preprocessing",
      "preprocessing_report.md",
    );
    try {
      const content = await readFile(reportPath, "utf8");
      lastReport = {
        content,
        stats: extractBalancedJsonObject(content),
      };
    } catch {
      // Missing or unreadable report — leave lastReport null
    }

    return c.json({
      running,
      sessionId,
      startedAt,
      lastPreprocessedAt: kb.lastPreprocessedAt || undefined,
      lastStatus: kb.lastPreprocessStatus || undefined,
      lastError: kb.lastPreprocessError || undefined,
      lastReport,
      currentActivity,
    });
  } catch (err) {
    return c.json({
      error: "Failed to get preprocessing status",
      detail: errorMessage(err),
    }, 500);
  }
});

// =============================================================================
// POST /kbs/:kbId/preprocess/cancel - Cancel running preprocessing
// =============================================================================

knowledgePreprocessRoutes.post("/kbs/:kbId/preprocess/cancel", async (c) => {
  const kbId = c.req.param("kbId");

  try {
    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    const kb = await tenant.knowledgeBase.get(kbId);
    if (!kb) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    // Match by kbScope (robust to KB renames) plus "[预处理]" title prefix
    // (excludes user-visible analysis sessions that happen to share the same kbScope).
    const preprocessSessions = (await tenant.session.list()).filter((s) => {
      try {
        const scope = s.kbScope ? JSON.parse(s.kbScope) : null;
        return scope?.kbId === kbId && (s.title ?? "").startsWith("[预处理]");
      } catch {
        return false;
      }
    });

    let cancelled = false;
    for (const ps of preprocessSessions) {
      try {
        const { getAgentEngine } = await import("../../services/agent/engine/agent-engine-factory.js");
        const engine = await getAgentEngine();
        const tasks = await engine.listSessionTasks(ps.id, tenantOf(c));
        for (const task of tasks) {
          if (isActivePreprocessTask(task)) {
            cancelled = await engine.cancel(task.id, ps.id, tenantOf(c)) || cancelled;

          }
        }
      } catch {
        return c.json({ error: "Agent task state unavailable", retryable: true }, 503);
      }
    }

    return c.json({
      cancelled,
      message: cancelled ? "预处理任务已取消" : "没有正在运行的预处理任务",
    });
  } catch (err) {
    return c.json({
      error: "取消预处理失败",
      detail: errorMessage(err),
    }, 500);
  }
});

// =============================================================================
// GET /kbs/:kbId/preprocess/report - Fetch the last preprocessing report
// Returns the raw Markdown content plus the parsed JSON stats block. Used by
// the frontend report viewer modal.
// =============================================================================

knowledgePreprocessRoutes.get("/kbs/:kbId/preprocess/report", async (c) => {
  const kbId = c.req.param("kbId");

  try {
    const repos = await getRepos();
    const tenant = repos.forTenant(tenantOf(c));
    const kb = await tenant.knowledgeBase.get(kbId);
    if (!kb) {
      return c.json({ error: "Knowledge base not found" }, 404);
    }

    const reportPath = join(
      DEEPANALYZE_CONFIG.dataDir,
      "wiki",
      kbId,
      "_preprocessing",
      "preprocessing_report.md",
    );
    const reportStat = await stat(reportPath).catch(() => null);
    if (!reportStat) {
      return c.json({ error: "Report not generated yet" }, 404);
    }

    const content = await readFile(reportPath, "utf8");
    const stats = extractBalancedJsonObject(content);

    // generatedAt = file mtime (falls back to kb.lastPreprocessedAt)
    const generatedAt = reportStat.mtime.toISOString();

    return c.json({
      report: content,
      stats,
      generatedAt,
    });
  } catch (err) {
    return c.json({
      error: "Failed to fetch preprocessing report",
      detail: errorMessage(err),
    }, 500);
  }
});
