import { mountKnowledgeServiceProxy } from './knowledge-service.js';
import { createWsTicketRoutes } from './ws-auth.js';
import { createReadinessRoutes, setupExecutionGuard } from './setup-profile.js';
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；合入 923 版本 /api/files 原文件访问路由；日志输出统一收口到 logger；Agent 路由改用 getAgentEngine() 替代 getOrchestrator()；

// =============================================================================
// DeepAnalyze - Hono Application Assembly
// Wires together middleware, routes, static file serving, and health endpoint.
// =============================================================================

import { Hono } from "hono";
import { cors } from "hono/cors";
import { serveStatic } from "@hono/node-server/serve-static";
import { readFileSync, existsSync } from "node:fs";
import { readFile as readFileAsync } from "node:fs/promises";
import { resolve, extname } from "node:path";
import { errorHandler, requestLogger, authMiddleware } from "./middleware/index.js";
import { delegationHeaders } from './middleware/auth-bridge.js';
import { getRepos } from "../store/repos/index.js";
import { DEEPANALYZE_CONFIG } from "../core/config.js";
import { logError, logInfo, logErrorOutput, logWarn } from '../utils/logger.ts';

import { isLocalEndpoint } from "./utils/local-endpoint.js";
import { admitNewTask, getRecentCrashEvents, isDegraded } from "./degraded-state.js";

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
import { sessionRoutes } from "./routes/sessions.js";
import { chatRoutes } from "./routes/chat.js";
import { createReportRoutes } from "./routes/reports.js";
import { knowledgePreprocessRoutes } from "./routes/knowledge-preprocess.js";
import { createSettingsRoutes } from "./routes/settings.js";
import { agentSkillRoutes } from "./routes/agent-skills.js";
import { mcpRoutes } from "./routes/mcp.js";
import { createAuthRoutes } from "./routes/auth.js";
import { createSetupRoutes } from "../setup/web-wizard-routes.js";
import { createModulesRoutes } from "./routes/modules.js";
import { FRONTEND_DIST } from "../core/paths.js";

export async function createApp(): Promise<Hono> {
  const app = new Hono();

  // Binary-safe body cloning for sub-app delegation.
  // Reads the body as text for JSON payloads, ArrayBuffer for binary types
  // (audio/video/multipart/octet-stream) to avoid UTF-8 corruption.
  async function cloneBody(req: Request): Promise<ArrayBuffer | string | undefined> {
    if (!["POST", "PUT", "PATCH"].includes(req.method)) { return undefined; }
    const ct = req.headers.get("Content-Type") ?? "";
    if (ct.startsWith("audio/") || ct.startsWith("video/") || ct.includes("octet-stream") || ct.includes("multipart/")) {
      return req.clone().arrayBuffer();
    }
    return req.clone().text();
  }

  // Global error handler (must be registered before routes)
  app.onError(errorHandler);

  // Request logging and tracing
  app.use("*", requestLogger);

  // CORS
  app.use("*", cors());
  app.route('/api/ready', createReadinessRoutes());

  // Auth middleware (none mode = passthrough with default user)
  app.use("*", authMiddleware);
  app.use('*', setupExecutionGuard);
  app.route('/api/ws-ticket', createWsTicketRoutes());
  mountKnowledgeServiceProxy(app, DEEPANALYZE_CONFIG.knowledgeServiceUrl);

  // -----------------------------------------------------------------------
  // Core API routes (mounted with app.route — Hono's standard pattern)
  // -----------------------------------------------------------------------

  app.route("/api/sessions", sessionRoutes);
  app.route("/api/chat", chatRoutes);
  app.route("/api/reports", createReportRoutes());
  app.route("/api/knowledge", knowledgePreprocessRoutes);
  app.route("/api/settings", createSettingsRoutes());
  app.route("/api/agent-skills", agentSkillRoutes);
  app.route("/api/mcp", mcpRoutes);
  app.route("/api/auth", createAuthRoutes());
  app.route("/api/setup", createSetupRoutes());
  app.route("/api/modules", createModulesRoutes());

  // -----------------------------------------------------------------------
  // Agent routes — lazily initialized via middleware
  // -----------------------------------------------------------------------
  // The remote Java engine and route graph are initialized on the first
  // /api/agents/* request to keep application startup lightweight.

  let agentRoutes: Hono | null = null;
  let agentInitError: string | null = null;

  app.use("/api/agents/*", async (c, next) => {
    if (!agentRoutes) {
      try {
        logInfo("[AgentSystem] Initializing agent routes...");
        const { getAgentEngine } = await import("../services/agent/engine/agent-engine-factory.js");
        const { createAgentRoutes } = await import("./routes/agents.js");
        const engine = await getAgentEngine();
        agentRoutes = createAgentRoutes(engine);
        agentInitError = null;
        logInfo("[AgentSystem] Agent routes ready.");

        // Start Skill Curator (opt-in: only runs when evolution config enabled)
        try {
          const { startSkillCurator } = await import("../services/agent/skill-curator.js");
          startSkillCurator();
        } catch (curatorErr) {
          logWarn("[AgentSystem] Skill Curator start failed (non-critical):", curatorErr instanceof Error ? curatorErr.message : String(curatorErr));
        }
      } catch (err) {
        agentInitError = err instanceof Error ? err.message : String(err);
        logErrorOutput("[AgentSystem] Initialization failed:", agentInitError);
        logError(err);
        // Don't cache failure — retry on next request
      }
    }
    await next();
  });

  // Agent root — endpoint discovery (includes initialization status)
  app.get("/api/agents", (c) => c.json({
    status: agentRoutes ? "ok" : "initializing",
    message: "Agent API",
    initialized: !!agentRoutes,
    ...(agentInitError ? { error: agentInitError } : {}),
    endpoints: [
      "POST /run",
      "POST /run-stream",
      "POST /run-coordinated",
      "POST /run-skill",
      "GET  /tasks/:sessionId",
      "GET  /task/:taskId",
      "POST /cancel/:taskId",
    ],
  }));

  // Agent sub-routes — delegate to the lazily-created sub-app
  app.all("/api/agents/*", async (c) => {
    if (!agentRoutes) {
      return c.json({
        error: "Agent system not initialized",
        detail: agentInitError || "Initialization pending. Check server logs for details.",
      }, 503);
    }

    const fullPath = c.req.path; // e.g. "/api/agents/run"
    const subPath = fullPath.replace("/api/agents", "") || "/";

    const url = new URL(c.req.url);
    url.pathname = subPath;

    let body: ArrayBuffer | string | undefined;
    if (["POST", "PUT", "PATCH"].includes(c.req.method)) {
      body = await cloneBody(c.req.raw);
    }

    const newRequest = new Request(url.toString(), {
      method: c.req.method,
      headers: delegationHeaders(c),
      body,
    });

    return agentRoutes.fetch(newRequest);
  });

  // -----------------------------------------------------------------------
  // Plugin & Skill routes — lazily initialized via middleware
  // -----------------------------------------------------------------------

  let pluginRoutes: Hono | null = null;

  app.use("/api/plugins/*", async (c, next) => {
    if (!pluginRoutes) {
      try {
        const { createPluginRoutes } = await import("./routes/plugins.js");
        pluginRoutes = createPluginRoutes();
      } catch (err) {
        logErrorOutput("[PluginSystem] Initialization failed:", err);
        logError(err);
      }
    }
    await next();
  });

  // Plugin root — endpoint discovery
  app.get("/api/plugins", (c) => c.json({
    status: "ok",
    message: "Plugin & Skill API",
    endpoints: [
      "GET    /plugins",
      "GET    /plugins/:pluginId",
      "POST   /plugins/upload",
      "POST   /plugins/register",
      "POST   /plugins/:pluginId/enable",
      "POST   /plugins/:pluginId/disable",
      "DELETE /plugins/:pluginId",
      "PUT    /plugins/:pluginId/config",
      "GET    /skills",
      "POST   /skills",
      "DELETE /skills/:skillId",
    ],
  }));

  // Plugin sub-routes
  app.all("/api/plugins/*", async (c) => {
    if (!pluginRoutes) {
      return c.json({ error: "Plugin system not ready" }, 503);
    }

    const fullPath = c.req.path;
    const subPath = fullPath.replace("/api/plugins", "") || "/";

    const url = new URL(c.req.url);
    url.pathname = subPath;

    let body: ArrayBuffer | string | undefined;
    if (["POST", "PUT", "PATCH"].includes(c.req.method)) {
      body = await cloneBody(c.req.raw);
    }

    const newRequest = new Request(url.toString(), {
      method: c.req.method,
      headers: delegationHeaders(c),
      body,
    });

    return pluginRoutes.fetch(newRequest);
  });

  // -----------------------------------------------------------------------
  // Cron routes — lazily initialized via middleware
  // -----------------------------------------------------------------------

  let cronRoutes: Hono | null = null;

  app.use("/api/cron/*", async (c, next) => {
    if (!cronRoutes) {
      try {
        logInfo("[CronSystem] Initializing cron routes...");
        const { createCronRoutes } = await import("./routes/cron.js");
        cronRoutes = createCronRoutes();
        logInfo("[CronSystem] Cron routes ready.");
      } catch (err) {
        logErrorOutput("[CronSystem] Initialization failed:", err);
        logError(err);
      }
    }
    await next();
  });

  // Cron root — endpoint discovery
  app.get("/api/cron", (c) => c.json({
    status: "ok",
    message: "Cron Job API",
    endpoints: [
      "GET    /jobs",
      "GET    /jobs/:id",
      "POST   /jobs",
      "PUT    /jobs/:id",
      "DELETE /jobs/:id",
      "POST   /jobs/:id/run",
      "POST   /validate",
    ],
  }));

  // Cron sub-routes
  app.all("/api/cron/*", async (c) => {
    if (!cronRoutes) {
      return c.json({ error: "Cron system not ready" }, 503);
    }

    const fullPath = c.req.path;
    const subPath = fullPath.replace("/api/cron", "") || "/";

    const url = new URL(c.req.url);
    url.pathname = subPath;

    let body: ArrayBuffer | string | undefined;
    if (["POST", "PUT", "PATCH"].includes(c.req.method)) {
      body = await cloneBody(c.req.raw);
    }

    const newRequest = new Request(url.toString(), {
      method: c.req.method,
      headers: delegationHeaders(c),
      body,
    });

    return cronRoutes.fetch(newRequest);
  });

  // -----------------------------------------------------------------------
  // Channel routes — lazily initialized via middleware
  // -----------------------------------------------------------------------

  let channelRoutes: Hono | null = null;

  app.use("/api/channels/*", async (c, next) => {
    if (!channelRoutes) {
      try {
        logInfo("[ChannelSystem] Initializing channel routes...");
        const { createChannelRoutes } = await import("./routes/channels.js");
        channelRoutes = await createChannelRoutes();
        logInfo("[ChannelSystem] Channel routes ready.");
      } catch (err) {
        logErrorOutput("[ChannelSystem] Initialization failed:", err);
        logError(err);
      }
    }
    await next();
  });

  // Channel root — endpoint discovery
  app.get("/api/channels", (c) => c.json({
    status: "ok",
    message: "Channel Management API",
    endpoints: [
      "GET  /list",
      "GET  /configs",
      "GET  /:id/config",
      "POST /update",
      "POST /test",
      "POST /:id/start",
      "POST /:id/stop",
      "GET  /status",
    ],
  }));

  // Channel sub-routes
  app.all("/api/channels/*", async (c) => {
    if (!channelRoutes) {
      return c.json({ error: "Channel system not ready" }, 503);
    }

    const fullPath = c.req.path;
    const subPath = fullPath.replace("/api/channels", "") || "/";

    const url = new URL(c.req.url);
    url.pathname = subPath;

    let body: ArrayBuffer | string | undefined;
    if (["POST", "PUT", "PATCH"].includes(c.req.method)) {
      body = await cloneBody(c.req.raw);
    }

    const newRequest = new Request(url.toString(), {
      method: c.req.method,
      headers: delegationHeaders(c),
      body,
    });

    return channelRoutes.fetch(newRequest);
  });

  // -----------------------------------------------------------------------
  // Agent Teams — retired product surface (matches deep-analyze).
  // -----------------------------------------------------------------------
  app.all("/api/agent-teams", (c) => c.json({ error: "Agent teams API has been removed" }, 410));
  app.all("/api/agent-teams/*", (c) => c.json({ error: "Agent teams API has been removed" }, 410));

  // -----------------------------------------------------------------------
  // Health check & convenience routes
  // -----------------------------------------------------------------------

  // -----------------------------------------------------------------------
  // File serving route — provides access to uploaded original files
  // -----------------------------------------------------------------------

  app.get("/api/files/:kbId/documents/:docId/original", async (c) => {
    const { kbId, docId } = c.req.param();
    try {
      const repos = await getRepos();
      const doc = await repos.document.getById(docId);
      if (!doc) { return c.json({ error: "Document not found" }, 404); }

      const filePath = doc.file_path;
      if (!filePath) { return c.json({ error: "File path not available" }, 404); }

      const fullPath = resolve(filePath);
      const data = await readFileAsync(fullPath);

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

  // -----------------------------------------------------------------------
  // Health check & convenience routes
  // -----------------------------------------------------------------------

  app.get("/api/health", async (c) => {
    // Best-effort subsystem status. Failures default to "unknown" so the
    // endpoint itself never 500s — health checks must stay reliable.
    let embedding: unknown = { status: "unknown" };
    let llm: unknown = { status: "unknown" };

    try {
      const { getEmbeddingManager } = await import("../models/embedding.js");
      const uninitializedRuntime = {
        provider: null,
        dimension: null,
        degraded: false,
        cooldownRemainingMs: 0,
      };
      let runtime = uninitializedRuntime;
      try {
        const mgr = getEmbeddingManager();
        runtime = mgr.getStatus();
      } catch {
        // Remote-only may never initialize the local embedding manager.
        // DB-direct provider resolution below still reports the configured
        // embedding service.
      }

      // Delegate to the extracted embedding-status module. The DB-direct
      // resolution there mirrors EmbeddingManager.resolveProvider()'s
      // priority order, so health reflects the current settings row even
      // when the runtime manager's `this.provider` is still stale from a
      // recent hub sync (sync-from-hub bumps config version, but
      // EmbeddingManager only refreshes on the next embed() call — see
      // src/server/health/embedding-status.ts for the full bug writeup).
      const { computeEmbeddingHealth } = await import("./health/embedding-status.js");
      embedding = await computeEmbeddingHealth(runtime);
    } catch { /* module load issue — keep unknown */ }

    try {
      const { ModelRouter } = await import("../models/router.js");
      const router = new ModelRouter();
      await router.initialize();
      const providers = router.listProviderNames();
      const mainModel = router.getDefaultModel("main");

      // Check API key presence on the raw provider configs.
      //
      // A configured provider without an API key (and not on a local endpoint)
      // cannot actually serve requests — the LLM would 401 at call time. The
      // health endpoint must not mask this: previously we reported "ok" as long
      // as providers.length > 0 && mainModel, which let freshly-installed
      // deployments with preset key-less providers show a green light while
      // the first real chat would fail. See issue #73.
      //
      // Local endpoints (localhost/127.0.0.1/0.0.0.0) are exempt — providers
      // like Ollama legitimately run without an API key.
      let providersWithKey: Array<{ id: string; hasKey: boolean }> = providers.map(
        (id) => ({ id, hasKey: true }),
      );
      let mainModelHasKey = true;
      try {
        const { getRepos } = await import("../store/repos/index.js");
        const repos = await getRepos();
        const settings = await repos.settings.getProviderSettings();
        const cfgById = new Map<string, { apiKey: string; endpoint: string }>();
        for (const p of settings.providers ?? []) {
          if (p && p.id && p.enabled) {
            cfgById.set(p.id, { apiKey: p.apiKey ?? "", endpoint: p.endpoint ?? "" });
          }
        }
        providersWithKey = providers.map((id) => {
          const cfg = cfgById.get(id);
          const hasKey = !!cfg && (!!cfg.apiKey || isLocalEndpoint(cfg.endpoint));
          return { id, hasKey };
        });
        if (mainModel) {
          const mainCfg = cfgById.get(mainModel);
          mainModelHasKey = !!mainCfg && (!!mainCfg.apiKey || isLocalEndpoint(mainCfg.endpoint));
        } else {
          mainModelHasKey = false;
        }
      } catch {
        // Settings read failure — fall back to optimistic reporting so a transient
        // store issue does not flip the banner on. providersWithKey stays at the
        // optimistic all-true default set above.
      }

      const mainModelReady = !!mainModel && mainModelHasKey;
      llm = {
        status: providers.length > 0 && mainModelReady ? "ok" : "not_configured",
        providerCount: providers.length,
        providers,
        providersWithKey,
        mainModel: mainModel ?? null,
        mainModelHasKey,
      };
    } catch (err) {
      llm = {
        status: "error",
        error: err instanceof Error ? err.message : String(err),
      };
    }

    // Query module_states for all 4 infrastructure modules
    let moduleMap: Record<string, { status: string; mode: string; error?: string } | null> = {
      embedding: null,
      asr: null,
      mineru: null,
    };
    try {
      const { getPool } = await import("../store/pg.ts");
      const { PgModuleStatesRepo } = await import("../store/repos/module-states.ts");
      const moduleRepo = new PgModuleStatesRepo(await getPool());
      const moduleStates = await moduleRepo.list();
      for (const s of moduleStates) {
        moduleMap[s.moduleId] = {
          status: s.status,
          mode: s.mode,
          ...(s.lastError ? { error: s.lastError } : {}),
        };
      }
    } catch {
      // module_states unavailable — leave as all-null
    }

    const overallEmbedding = (embedding as Record<string, unknown> | null | undefined) ?? {};
    // Read version from package.json (single source of truth)
    const pkgVersion = (() => {
      try {
        const pkg = JSON.parse(readFileSync(resolve(process.cwd(), "package.json"), "utf-8"));
        return pkg.version ?? "unknown";
      } catch { return "unknown"; }
    })();
    const processDegraded = isDegraded();
    const admittingNewTasks = admitNewTask();
    let agentHealth: Record<string, unknown> = {};
    if (DEEPANALYZE_CONFIG.agent.engineMode === "remote") {
      try {
        const { AgentEngineClient } = await import("../services/agent/engine/agent-engine-client.js");
        const gate = await new AgentEngineClient().getDegradationGateHealth();
        agentHealth = { degradationGates: gate ? [gate] : [] };
      } catch {
        // An unreachable engine must not clear the last known per-instance
        // warning in the UI. Omitting the gate list distinguishes unknown from CLOSED.
        agentHealth = { status: "unknown" };
      }
    }
    return c.json({
      status: processDegraded ? "degraded" : "ok",
      version: pkgVersion,
      process: { status: processDegraded ? "degraded" : "ok", admittingNewTasks: admitNewTask(), recentCrashes: getRecentCrashEvents() },
      embedding: { ...overallEmbedding, module: moduleMap.embedding ?? null },
      llm,
      modules: moduleMap,
      agent: agentHealth,
    });
  });

  // System capabilities — derived from configured providers
  app.get("/api/capabilities", async (c) => {
    try {
      const { CapabilityDispatcher } = await import("../models/capability-dispatcher.js");
      const dispatcher = new CapabilityDispatcher();
      const capabilities = await dispatcher.getSystemCapabilities();
      return c.json(capabilities);
    } catch (err) {
      return c.json({
        text: false,
        vision: false,
        tts: false,
        audioTranscription: false,
        imageGeneration: false,
        videoGeneration: false,
        musicGeneration: false,
        embedding: false,
        webSearch: false,
      }, 200);
    }
  });

  app.get("/api/documents", (c) => c.json({
    message: "Documents are scoped to a knowledge base",
    hint: "Use GET /api/knowledge/kbs to list knowledge bases, then GET /api/knowledge/kbs/:kbId/documents",
  }));

  app.get("/api/knowledge", (c) => c.json({
    message: "Knowledge base API",
    hint: "Use GET /api/knowledge/kbs to list knowledge bases",
    endpoints: [
      "GET    /kbs — List all knowledge bases",
      "POST   /kbs — Create a knowledge base",
      "GET    /kbs/:kbId — Get knowledge base details",
      "DELETE /kbs/:kbId — Delete a knowledge base",
      "GET    /kbs/:kbId/documents — List documents",
      "POST   /kbs/:kbId/upload — Upload a document",
      "POST   /kbs/:kbId/process/:docId — Process a document",
      "GET    /search?query=...&kbIds=...&levels=L0,L1,L2 — Cross-KB search",
      "GET    /:kbId/search?query=... — Search wiki",
      "GET    /:kbId/wiki/* — Browse wiki pages",
      "POST   /:kbId/expand — Expand wiki content",
    ],
  }));

  app.get("/api/skills", (c) => c.json({
    message: "Skills are managed under the plugin system",
    hint: "Use GET /api/plugins/skills to list skills, or GET /api/plugins for the full plugin API",
  }));

  app.get("/api/tasks", (c) => c.json({
    message: "Tasks are scoped to an agent session",
    hint: "Use GET /api/agents/tasks/:sessionId to list tasks for a session",
  }));

  app.get("/api/wiki", (c) => c.json({
    message: "Wiki is scoped to a knowledge base",
    hint: "Use GET /api/knowledge/:kbId/wiki to browse wiki pages",
  }));

  // -----------------------------------------------------------------------
  // Hub routes — Worker mode only (config sync, marketplace, status)
  // -----------------------------------------------------------------------

  if (DEEPANALYZE_CONFIG.runMode === "worker") {
    const { createHubRoutes, createWorkerStatusRoutes } = await import("./routes/hub.js");
    const hubRoutes = createHubRoutes();
    const workerStatusRoutes = createWorkerStatusRoutes();
    app.route("/api/hub", hubRoutes);
    app.route("/api/worker", workerStatusRoutes);
    logInfo("[Hub] Hub API routes registered at /api/hub/* and /api/worker/*");
  } else {
    // Standalone mode: return "not configured" response for hub endpoints
    // instead of 404, so the frontend doesn't log noisy errors
    app.get("/api/hub/*", (c) => c.json({
      lastHeartbeat: null,
      lastConfigSync: null,
      configVersionCached: null,
      serverReachable: false,
      pendingNotifications: [],
    }));
  }

  // -----------------------------------------------------------------------
  // Frontend static file serving (production mode)
  // -----------------------------------------------------------------------

  app.use("/assets/*", serveStatic({ root: FRONTEND_DIST, rewriteRequestPath: (p) => p }));

  // SPA fallback
  app.get("*", (c) => {
    if (c.req.path.startsWith("/api/")) {
      return c.notFound();
    }

    const indexPath = resolve(FRONTEND_DIST, "index.html");
    if (!existsSync(indexPath)) {
      return c.json(
        { error: "Frontend not built. Run: cd frontend && npm run build" },
        404,
      );
    }

    const html = readFileSync(indexPath, "utf-8");
    return c.html(html);
  });

  return app;
}
