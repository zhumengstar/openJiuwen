import { startKnowledgeEventsRelay, type KnowledgeEventsRelay } from './server/knowledge-service.js';
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger；preWarmAgentSystem 改用 getAgentEngine()；合入 923 版本 034~044 schema 迁移注册；6.3 方案一：TS 为 agent_tasks 唯一写方，所有模式均运行 recoverStaleAgentTasks

// =============================================================================
// DeepAnalyze - Server Entry Point
// =============================================================================

// Clear system HTTP proxy env vars before any fetch() calls.
// Bun's fetch() automatically routes through http_proxy/https_proxy,
// which can break API calls when the proxy is unreliable (e.g., VPN tools
// on WSL2).  DeepAnalyze providers have their own endpoint configuration;
// the web_fetch tool reads proxy config separately.
if (!process.env.DEEPANALYZE_KEEP_PROXY) {
  // Save proxy URL for web_fetch tool before deleting from env
  const savedProxy = process.env.HTTPS_PROXY || process.env.HTTP_PROXY || process.env.https_proxy || process.env.http_proxy;
  if (savedProxy) {
    process.env.DEEPANALYZE_WEB_PROXY = savedProxy;
  }
  delete process.env.http_proxy;
  delete process.env.HTTP_PROXY;
  delete process.env.https_proxy;
  delete process.env.HTTPS_PROXY;
}

// TLS certificate verification toggle.
// Enterprise internal networks often use corporate proxies with self-signed
// certificates that break standard TLS verification. DA_TLS_VERIFY provides
// a single config-driven switch (in .env) that works across all deployment
// modes (direct, Docker, Worker).
//
// Values:
//   auto (default): verify certificates (secure — Node.js built-in default)
//   0 / false / off: skip verification (for restricted corporate networks)
//   1 / true / on: force verification
//
// Restart required to change. Configure in .env or via docker -e.
{
  const tlsVerify = (process.env.DA_TLS_VERIFY ?? "auto").toLowerCase().trim();
  if (tlsVerify === "0" || tlsVerify === "false" || tlsVerify === "off") {
    process.env.NODE_TLS_REJECT_UNAUTHORIZED = "0";
    logInfo("[DA] TLS certificate verification DISABLED — DA_TLS_VERIFY=0");
    logInfo("[DA]   (for corporate proxy / self-signed cert environments)");
  } else if (tlsVerify === "1" || tlsVerify === "true" || tlsVerify === "on") {
    process.env.NODE_TLS_REJECT_UNAUTHORIZED = "1";
    logInfo("[DA] TLS certificate verification enabled — DA_TLS_VERIFY=1");
  }
  // 'auto' or unset: Node.js default (verify)
}

import { createApp } from "./server/app.ts";
import { DEEPANALYZE_CONFIG } from "./core/config.js";
import { getUploadLimits } from "./services/upload-limits.js";
import { recordCrashEvent } from "./server/degraded-state.js";
import { errorMessage } from "./utils/errors.ts";
import { logError, logInfo, logErrorOutput, logWarn } from './utils/logger.ts';
import {
  handleOpen,
  broadcastToKb,
  handleMessage,
  handleClose,
  type WsServerMessage,
} from "./server/ws.ts";
import { getAuthMode } from "./server/middleware/auth.js";
import { refreshHubJwks, startJwksRefreshTimer } from "./services/auth/hub-jwks.js";
import { getModelSupervisor } from "./server/model-supervisor.ts";
import { isSetupProfile } from './server/setup-profile.js';

// ---------------------------------------------------------------------------
// Generate recovery.key on first startup (for emergency-reset CLI)
// ---------------------------------------------------------------------------
try {
  const { existsSync, writeFileSync, mkdirSync } = await import("node:fs");
  const { randomBytes } = await import("node:crypto");
  const { resolve: resolvePath } = await import("node:path");
  const recoveryKeyPath = resolvePath(process.cwd(), "data/auth/recovery.key");
  if (!existsSync(recoveryKeyPath)) {
    mkdirSync(resolvePath(recoveryKeyPath, ".."), { recursive: true });
    writeFileSync(recoveryKeyPath, randomBytes(32).toString("hex"), { mode: 0o600 });
    logInfo("[startup] Generated recovery.key for emergency-reset CLI");
  }
} catch {
  // Non-critical — emergency reset is a recovery tool, not a core feature
}

// ---------------------------------------------------------------------------
// Application
// ---------------------------------------------------------------------------
const app = await createApp();
let knowledgeEventsRelay: KnowledgeEventsRelay | null = null;

// ---------------------------------------------------------------------------
// PostgreSQL initialization (must complete before accepting requests)
// ---------------------------------------------------------------------------
logInfo("[PG] Initializing PostgreSQL...");

const port = parseInt(process.env.PORT || "21000");

import { initDatabase } from "./store/migrate.js";

let remoteTaskRecovery: { stop(): Promise<void> } | undefined;
async function shutdown() {
  await remoteTaskRecovery?.stop();
  logInfo("\n[Server] Shutting down...");
  const { getRemoteEmbeddingReindexWorker } = await import("./services/knowledge/remote-embedding-reindex.js");
  getRemoteEmbeddingReindexWorker().stop();
  knowledgeEventsRelay?.stop();
  knowledgeEventsRelay = null;
  try {
    const { getCronScheduler } = await import("./services/cron/scheduler-lifecycle.js");
    getCronScheduler()?.stop();
  } catch { /* cron not initialized */ }
  try {
    const { runCleanupFunctions } = await import("./utils/cleanupRegistry.ts");
    await runCleanupFunctions();
  } catch { /* cleanup registry not available */ }
  try {
    const { closePool } = await import("./store/pg.ts");
    await closePool();
  } catch { /* PG not initialized */ }
  try {
    const { getModelSupervisor } = await import("./server/model-supervisor.ts");
    await getModelSupervisor().stopAll();
  } catch { /* supervisor not initialized */ }
  process.exit(0);
}

process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);

// Global error handlers to prevent silent crashes
process.on("uncaughtException", (err) => {
  recordCrashEvent("uncaughtException", err?.stack || err?.message || String(err));
  logErrorOutput("[Server] Uncaught exception:", err);
  // Don't exit immediately — let the server try to continue
  // The remote Agent Engine has per-task error isolation
});
process.on("unhandledRejection", (reason) => {
  recordCrashEvent("unhandledRejection", reason instanceof Error ? (reason.stack || reason.message) : String(reason));
  logErrorOutput("[Server] Unhandled promise rejection:", reason);
  // As of Node.js 15+, unhandled rejections terminate the process by default.
  // Override to log and continue — agent tasks have their own error handling.
});

// ---------------------------------------------------------------------------
// Start: init DB first, then auto-configure embedding, then start HTTP server
// ---------------------------------------------------------------------------
// Startup profiler helpers (no-op when DA_PROFILE_STARTUP is not set)
let profileCheckpoint: (name: string) => void = () => {};
let profileReport: () => void = () => {};
try {
  const sp = await import("./utils/startupProfiler.ts");
  profileCheckpoint = sp.profileCheckpoint;
  profileReport = sp.profileReport;
} catch { /* profiler not available */ }

Promise.resolve().then(() => (process.env.DA_SCHEMA_MODE === 'verify' ? Promise.resolve() : initDatabase()).then(async () => {
    const { verifyRemoteSchema } = await import("./store/schema-fence.js");
    await verifyRemoteSchema();
  })).then(async () => {
  profileCheckpoint("pg_ready");

  // --- CLI setup wizard (first-run gate) ---
  // Runs interactively when: stdout is a TTY, setup not yet complete,
  // and DA_SKIP_WIZARD env var is not set. Web wizard (G3) remains
  // available via /api/setup/* for non-TTY (e.g. Docker) environments.
  if (process.stdout.isTTY && !process.env.DA_SKIP_WIZARD) {
    const { isSetupComplete } = await import("./setup/wizard.js");
    if (!isSetupComplete()) {
      const { runCliWizard } = await import("./setup/cli-wizard.js");
      await runCliWizard();
    }
  }

  // #245: In Docker Compose mode, probe containerized services and transition
  // module_states to running before auto-configuration (services don't go through
  // the module-supervisor lifecycle in Docker).
  const { autoConfigureDockerServices } = await import("./server/docker-service-detector.js");
  await autoConfigureDockerServices();

  await autoConfigureEmbedding();
  profileCheckpoint("embedding_configured");
  await autoConfigureVLM();
  await autoConfigureASR();
  profileCheckpoint("providers_configured");
  logInfo("[Startup] Document execution and recovery are owned by the knowledge service");
  // 6.3: TS is sole writer of agent_tasks in all modes — always recover stale tasks
  if (!isSetupProfile()) { await recoverStaleAgentTasks(); }
  // Legacy knowledge original-file repair is owned by the knowledge service.
  await migrateProviderEndpoints();
  // Knowledge manifests are maintained by the remote knowledge service.
  if (!isSetupProfile()) {
    await ensureBuiltinSkills();
  }
  profileCheckpoint("data_ready");

  // JWKS preload (hub mode only)
  if (getAuthMode() === "hub") {
    await refreshHubJwks().catch(err =>
      logWarn(`[startup] JWKS refresh failed: ${err instanceof Error ? err.message : err}`),
    );
    startJwksRefreshTimer();
    logInfo("[startup] Hub JWKS preloaded, 6h refresh timer started");
  }

  // Model service supervisor: per-module start happens via /api/modules/:moduleId/start
  // (driven by module_states). Embedding/Whisper subprocesses are launched by start.py
  // based on module_states.mode='local' + status='running'. The supervisor instance is
  // initialized lazily by getModelSupervisor(); shutdown uses stopAll() below.
  getModelSupervisor();

  await startHttpServer();
  if (!isSetupProfile()) {
    const { getRemoteEmbeddingReindexWorker } = await import("./services/knowledge/remote-embedding-reindex.js");
    getRemoteEmbeddingReindexWorker().start();
  }
  profileCheckpoint("http_server_ready");
  profileReport();
}).catch((err) => {
  logErrorOutput(
    "[PG] Initialization failed:",
    errorMessage(err),
  );
  logError(err);
  process.exit(1);
});

/**
 * Auto-configure the local BGE-M3 embedding server as a provider if:
 * 1. The embedding server is reachable (started by start.py on EMBEDDING_PORT)
 * 2. No embedding default is already configured
 *
 * If the local server is not available, tries to fall back to a configured
 * remote embedding provider (e.g. MiniMax-embedding).
 */
async function autoConfigureEmbedding(): Promise<void> {
  const embeddingPort = process.env.EMBEDDING_PORT ?? "11435";
  // EMBEDDING_HOST is the address this TS backend uses for its health probe.
  const embeddingHost = process.env.EMBEDDING_HOST ?? "127.0.0.1";
  // Services in other containers may reach the same endpoint through a host
  // bridge address. Keep that deployment-specific address separate from the
  // backend's own probe address instead of writing 127.0.0.1 into shared config.
  const embeddingSharedHost = process.env.EMBEDDING_SHARED_HOST ?? embeddingHost;
  const embeddingSharedEndpoint = `http://${embeddingSharedHost}:${embeddingPort}/v1`;
  const embeddingEndpoint = `http://${embeddingHost}:${embeddingPort}/v1`;
  const { getRepos } = await import("./store/repos/index.ts");
  const repos = await getRepos();
  const settings = await repos.settings.getProviderSettings();

  // Check if the local embedding server is reachable.
  // Gate by module_states mode=local only — rely on the reachability probe
  // below rather than the status column (which can lag behind reality in
  // Docker Compose mode or after a supervisor restart).
  const { getPool } = await import("./store/pg.ts");
  const { PgModuleStatesRepo } = await import("./store/repos/module-states.ts");
  const moduleRepo = new PgModuleStatesRepo(await getPool());
  const embeddingState = await moduleRepo.get("embedding");
  const moduleAllowsLocal = embeddingState?.mode === "local";

  let localAvailable = false;
  if (moduleAllowsLocal) {
    try {
      const resp = await fetch(`http://${embeddingHost}:${embeddingPort}/health`, {
        signal: AbortSignal.timeout(3000),
      });
      localAvailable = resp.ok;
    } catch {
      localAvailable = false;
    }
  }

  if (localAvailable) {
    // Local embedding server is running — configure it
    try {
      // Check if a local embedding provider already exists
      const existingLocal = settings.providers.find(
        (p) => p.id === "local-bge-m3" || (p.endpoint && p.endpoint.includes(`:${embeddingPort}`)),
      );
      if (existingLocal && existingLocal.enabled) {
        // Update the endpoint to match the currently running server
        let needsSave = false;
        if (existingLocal.endpoint !== embeddingSharedEndpoint) {
          logInfo(`[Embedding] Updating endpoint: ${existingLocal.endpoint} -> ${embeddingSharedEndpoint}`);
          existingLocal.endpoint = embeddingSharedEndpoint;
          needsSave = true;
        }
        // Ensure it's set as the embedding default
        if (settings.defaults?.embedding !== existingLocal.id) {
          settings.defaults.embedding = existingLocal.id;
          needsSave = true;
        }
        if (needsSave) {
          await repos.settings.saveProviderSettings(settings);
          logInfo(`[Embedding] Updated local embedding config (default: ${existingLocal.id})`);
        }
        return;
      }

      // Register the local BGE-M3 embedding provider
      const localEmbeddingProvider = {
        id: "local-bge-m3",
        name: "BGE-M3 (本地嵌入)",
        type: "openai-compatible",
        endpoint: embeddingSharedEndpoint,
        apiKey: "",
        model: "bge-m3",
        maxTokens: 8192,
        supportsToolUse: false,
        enabled: true,
        dimension: 1024,
      };

      if (existingLocal) {
        const idx = settings.providers.findIndex((p) => p.id === existingLocal.id);
        if (idx >= 0) { settings.providers[idx] = localEmbeddingProvider; }
      } else {
        settings.providers.push(localEmbeddingProvider);
      }

      settings.defaults.embedding = "local-bge-m3";
      await repos.settings.saveProviderSettings(settings);
      logInfo("[Embedding] Auto-configured local BGE-M3 embedding (dim=1024)");
    } catch (err) {
      logWarn(
        "[Embedding] Failed to auto-configure BGE-M3:",
        errorMessage(err),
      );
    }
    return;
  }

  // Local server not available — clean up stale local config
  if (settings.defaults?.embedding === "local-bge-m3") {
    settings.defaults.embedding = "";
    await repos.settings.saveProviderSettings(settings);
    logInfo("[Embedding] Removed unavailable local-bge-m3 from defaults");
  }

  // Try to fall back to a remote embedding provider
  const remoteEmbedding = settings.providers.find(
    (p) =>
      p.enabled &&
      p.id !== "local-bge-m3" &&
      (p.id.toLowerCase().includes("embedding") || p.name.toLowerCase().includes("embedding")),
  );

  if (remoteEmbedding && settings.defaults?.embedding !== remoteEmbedding.id) {
    // Check if the remote provider is reachable before setting it as default
    try {
      const testResp = await fetch(`${remoteEmbedding.endpoint.replace(/\/+$/, "")}/models`, {
        headers: remoteEmbedding.apiKey ? { Authorization: `Bearer ${remoteEmbedding.apiKey}` } : {},
        signal: AbortSignal.timeout(5000),
      });
      if (testResp.ok) {
        settings.defaults.embedding = remoteEmbedding.id;
        await repos.settings.saveProviderSettings(settings);
        logInfo(`[Embedding] Fell back to remote provider: ${remoteEmbedding.id} (${remoteEmbedding.model})`);
      } else {
        logWarn(`[Embedding] Remote provider ${remoteEmbedding.id} returned ${testResp.status}, not setting as default`);
      }
    } catch (err) {
      logWarn(
        `[Embedding] Remote provider ${remoteEmbedding.id} unreachable:`,
        errorMessage(err),
      );
    }
  }

  if (!settings.defaults?.embedding) {
    logWarn("[Embedding] No embedding provider available. System will use hash fallback (no semantic search).");
    logWarn("[Embedding] To enable semantic search, start the local BGE-M3 service or configure a remote embedding provider in Settings.");
  }
}

/**
 * Migrate legacy documents from UUID-based directory structure to preserved
 * folder structure. Safe to call on every startup — idempotent.
 */
async function migrateFolderStructure(): Promise<void> {
  try {
    const { migrateFolderStructure: doMigrate } = await import("./services/folder-migration.js");
    await doMigrate();
  } catch (err) {
    logWarn(
      "[Startup] Folder structure migration failed:",
      errorMessage(err),
    );
  }
}

/**
 * Migrate legacy GLM provider endpoints from /api/paas/v4 (OpenAI protocol)
 * to /api/anthropic (official Anthropic-compatible protocol). Idempotent.
 */
async function migrateProviderEndpoints(): Promise<void> {
  try {
    const { migrateProviderEndpoints: doMigrate } = await import("./services/provider-endpoint-migration.js");
    const result = await doMigrate();
    if (result.checked > 0 && result.migrated === 0) {
      // Silent on no-op runs to avoid log noise on every startup.
    }
  } catch (err) {
    logWarn(
      "[Startup] Provider endpoint migration failed:",
      errorMessage(err),
    );
  }
}

/**
 * Backfill manifest.json for all existing knowledge bases.
 * Ensures KBs created before this feature get their manifests generated.
 */
async function backfillManifests(): Promise<void> {
  try {
    const { getRepos } = await import("./store/repos/index.ts");
    const repos = await getRepos();
    const kbs = await repos.knowledgeBase.list();
    if (kbs.length === 0) { return; }
    const { updateManifest } = await import("./wiki/manifest.js");
    for (const kb of kbs) {
      await updateManifest(kb.id);
    }
    logInfo(`[Startup] Backfilled manifests for ${kbs.length} knowledge base(s)`);
  } catch (err) {
    logWarn(
      "[Startup] Manifest backfill failed:",
      errorMessage(err),
    );
  }
}


/**
 * Auto-configure a local Ollama vision model (VLM) as provider if:
 * 1. Ollama is reachable at localhost:11434
 * 2. A vision-capable model is installed (minicpm-v, llava, gemma3, etc.)
 * 3. No VLM default is already configured
 */
async function autoConfigureVLM(): Promise<void> {
  const { getRepos } = await import("./store/repos/index.ts");
  const repos = await getRepos();
  const settings = await repos.settings.getProviderSettings();

  // Skip if VLM is already configured
  if (settings.defaults?.vlm) { return; }

  // Check if Ollama is reachable
  let ollamaTags: any = null;
  try {
    const resp = await fetch("http://localhost:11434/api/tags", {
      signal: AbortSignal.timeout(3000),
    });
    if (resp.ok) {
      ollamaTags = await resp.json();
    }
  } catch {
    return; // Ollama not available
  }

  if (!ollamaTags?.models || !Array.isArray(ollamaTags.models)) { return; }

  // Vision model name patterns (Ollama models with vision capability)
  const visionPatterns = [
    /minicpm-v/i,
    /llava/i,
    /gemma3/i,
    /qwen.*vl/i,
    /qwen2.*vl/i,
    /cogvlm/i,
    /llama.*vision/i,
    /pixtral/i,
    /bakllava/i,
    /moondream/i,
  ];

  const visionModel = ollamaTags.models.find((m: any) =>
    visionPatterns.some((pat) => pat.test(m.name || "")),
  );

  if (!visionModel) { return; }

  const modelName = (visionModel.name as string).split(":")[0]; // Remove tag like :latest

  // Register local Ollama VLM provider
  const localVlmProvider = {
    id: "local-ollama-vlm",
    name: `${modelName} (本地VLM)`,
    type: "openai-compatible",
    endpoint: "http://localhost:11434/v1",
    apiKey: "",
    model: visionModel.name,
    maxTokens: 4096,
    supportsToolUse: false,
    enabled: true,
  };

  // Check if provider already exists
  const existingIdx = settings.providers.findIndex((p: any) => p.id === "local-ollama-vlm");
  if (existingIdx >= 0) {
    settings.providers[existingIdx] = localVlmProvider;
  } else {
    settings.providers.push(localVlmProvider);
  }

  settings.defaults.vlm = "local-ollama-vlm";
  await repos.settings.saveProviderSettings(settings);
  logInfo(`[VLM] Auto-configured local Ollama VLM: ${visionModel.name}`);
}

/**
 * Auto-configure a local Whisper HTTP service as ASR provider if:
 * 1. The whisper HTTP service is reachable at localhost:WHISPER_HTTP_PORT
 * 2. No audio_transcribe default is already configured
 *
 * If the service is not available, the AudioProcessor will still fall back
 * to subprocess mode, so this is non-blocking.
 */
async function autoConfigureASR(): Promise<void> {
  const { getRepos } = await import("./store/repos/index.ts");
  const repos = await getRepos();
  const settings = await repos.settings.getProviderSettings();

  // Skip if ASR is already configured
  if (settings.defaults?.audio_transcribe) { return; }

  const whisperPort = process.env.WHISPER_HTTP_PORT ?? "9877";

  // Gate by module_states mode=local only — rely on the reachability probe
  // below rather than the status column (can lag behind in Docker Compose).
  const { getPool } = await import("./store/pg.ts");
  const { PgModuleStatesRepo } = await import("./store/repos/module-states.ts");
  const moduleRepo = new PgModuleStatesRepo(await getPool());
  const asrState = await moduleRepo.get("asr");
  const moduleAllowsLocal = asrState?.mode === "local";

  // Check if local whisper HTTP service is reachable
  const whisperHost = process.env.WHISPER_HOST ?? "127.0.0.1";
  let whisperAvailable = false;
  if (moduleAllowsLocal) {
    try {
      const resp = await fetch(`http://${whisperHost}:${whisperPort}/health`, {
        signal: AbortSignal.timeout(3000),
      });
      whisperAvailable = resp.ok;
    } catch {
      whisperAvailable = false;
    }
  }

  if (!whisperAvailable) { return; }

  // Register local Whisper ASR provider
  const localWhisperProvider = {
    id: "local-whisper",
    name: "Whisper (本地语音转写)",
    type: "openai-compatible",
    endpoint: `http://${whisperHost}:${whisperPort}/v1`,
    apiKey: "",
    model: "whisper",
    maxTokens: 0,
    supportsToolUse: false,
    enabled: true,
  };

  const existingIdx = settings.providers.findIndex((p: any) => p.id === "local-whisper");
  if (existingIdx >= 0) {
    settings.providers[existingIdx] = localWhisperProvider;
  } else {
    settings.providers.push(localWhisperProvider);
  }

  settings.defaults.audio_transcribe = "local-whisper";
  await repos.settings.saveProviderSettings(settings);
  logInfo(`[ASR] Auto-configured local Whisper HTTP service (port ${whisperPort})`);
}


/**
 * Ensure all built-in skills are registered in the agent_skills table.
 * Called eagerly at startup so skills are available in the UI immediately,
 * without waiting for the first agent request to trigger lazy initialization.
 */
async function ensureBuiltinSkills(): Promise<void> {
  try {
    const { getRepos } = await import("./store/repos/index.ts");
    const repos = await getRepos();
    const { ensureBuiltinSkills: doEnsure } = await import("./services/agent/builtin-skills.js");
    await doEnsure(repos);
  } catch (err) {
    logWarn(
      "[Startup] Built-in skills initialization failed:",
      errorMessage(err),
    );
  }
}

/**
 * Pre-warm the agent system by triggering the lazy initialization in the background.
 * This ensures the first real request to /api/agents/* doesn't block on expensive
 * initialization (ModelRouter, provider connections, etc.).
 * The initialization runs in parallel with normal server operation and is idempotent.
 */
function preWarmAgentSystem(): void {
  // Run in background — don't block server startup
  setImmediate(async () => {
    try {
      logInfo("[AgentSystem] Pre-warming agent system in background...");
      const { getAgentEngine } = await import("./services/agent/engine/agent-engine-factory.js");
      await getAgentEngine();
      logInfo("[AgentSystem] Pre-warming complete.");
    } catch (err) {
      logWarn(
        "[AgentSystem] Pre-warming failed (will retry on first request):",
        errorMessage(err),
      );
    }
  });
}

/**
 * Recover agent tasks stuck in "running" status from a previous server instance.
 * These are tasks that were in-progress when the server was killed/crashed.
 * Mark them as failed with a descriptive error so they don't remain stuck forever.
 */
async function recoverStaleAgentTasks(): Promise<void> {
  remoteTaskRecovery = await (await import('./services/agent/engine/remote-task-recovery-lifecycle.js')).startRemoteTaskRecovery();
}

async function startHttpServer() {
  const { consumeWsTicket } = await import('./server/ws-auth.js');
  if (typeof Bun !== "undefined") {
    // Bun.serve 默认只收 128MiB 请求体，与 DA_UPLOAD_MAX_DOC_MB（默认 2048MB）不一致，
    // 大文档会在进路由前被 Bun 直接断开。按上传策略给出请求体上限，另留 multipart 余量。
    const { maxDocFileBytes, maxMediaFileBytes } = getUploadLimits();
    const maxRequestBodySize = Math.max(maxDocFileBytes, maxMediaFileBytes) + 64 * 1024 * 1024;
    Bun.serve<{ principal: import('./server/ws-auth.js').WsPrincipal }>({
      port,
      maxRequestBodySize,
      fetch(req, server) {
        const url = new URL(req.url);
        if (url.pathname === "/ws") {
          const principal = consumeWsTicket(req);
          if (!principal) { return new Response('Unauthorized', { status: 401 }); }
          if (server.upgrade(req, { data: { principal } })) { return; }
          return new Response('Upgrade required', { status: 426 });
        }
        return app.fetch(req, server);
      },
      websocket: {
        open(ws) { handleOpen(ws as unknown as WebSocket, (ws.data as any).principal); },
        message(ws, message) { handleMessage(ws as unknown as WebSocket, message as string); },
        close(ws) { handleClose(ws as unknown as WebSocket); },
      },
      idleTimeout: 0,
    });
  } else {
    import("@hono/node-server").then(({ serve }) => {
      const server = serve({ fetch: app.fetch, port });
      server.setTimeout(0);
      (server as any).requestTimeout = 0;
      (server as any).headersTimeout = 0;
      (server as any).keepAliveTimeout = 0;

      let wssPromise: Promise<InstanceType<typeof import("ws").WebSocketServer>> | null = null;

      server.on("upgrade", (req, socket, head) => {
        const url = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);
        if (url.pathname === "/ws") {
          const headers = new Headers();
          if (typeof req.headers.origin === 'string') { headers.set('origin', req.headers.origin); }
          const principal = consumeWsTicket(new Request(url, { headers }));
          if (!principal) {
            socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
            socket.destroy();
            return;
          }
          if (!wssPromise) {
            wssPromise = import("ws").then(({ WebSocketServer }) => new WebSocketServer({ noServer: true }));
          }
          wssPromise.then((wss) => {
            wss.handleUpgrade(req, socket, head, (ws) => {
              handleOpen(ws as any, principal);
              ws.on("message", (data) => { handleMessage(ws as any, data as Buffer); });
              ws.on("close", () => { handleClose(ws as any); });
            });
          }).catch((err) => {
            logErrorOutput("[WS] Failed to initialize WebSocketServer:", err);
            logError(err);
            wssPromise = null;
            socket.destroy();
          });
        }
      });
    });
  }

  logInfo(`DeepAnalyze server running on http://localhost:${port}`);
  logInfo(`[WS] WebSocket endpoint available at ws://localhost:${port}/ws`);

  if (isSetupProfile()) {
    logInfo('[Startup] setup-control-only: remote execution, event relay and workers are disabled; explicit profile restart required');
    return;
  }

  if (DEEPANALYZE_CONFIG.knowledgeServiceUrl) {
    knowledgeEventsRelay = startKnowledgeEventsRelay(DEEPANALYZE_CONFIG.knowledgeServiceUrl, { onEvent: event => broadcastToKb(event.kbId, event.message) });
  }

  // Pre-warm agent system in background so first request doesn't block
  // on the expensive lazy initialization (ModelRouter, embeddings, etc.)
  preWarmAgentSystem();

  // Start cron scheduler at boot (not lazy on first API call)
  try {
    const { startCronScheduler } = await import("./services/cron/scheduler-lifecycle.js");
    startCronScheduler();
  } catch (err) {
    logWarn("[Startup] Failed to start cron scheduler:", errorMessage(err));
  }

  // ─── Worker mode initialization ────────────────────────────────────────
  if (DEEPANALYZE_CONFIG.runMode === "worker") {
    try {
      const { HubClient } = await import("./services/hub/hub-client.js");
      const { getOrCreateWorkerId } = await import("./services/hub/worker-identity.js");

      const workerId = DEEPANALYZE_CONFIG.workerId === "auto"
        ? getOrCreateWorkerId(DEEPANALYZE_CONFIG.dataDir)
        : DEEPANALYZE_CONFIG.workerId;

      const hubClient = new HubClient({
        runMode: "worker",
        serverUrl: DEEPANALYZE_CONFIG.serverUrl,
        workerId,
        workerToken: DEEPANALYZE_CONFIG.workerToken,
      });

      const regResult = await hubClient.register();
      if (regResult) {
        logInfo(`[Hub] Registered with server, workerId: ${workerId}, serverVersion: ${regResult.serverVersion}`);
        hubClient.startHeartbeat(30_000);
      } else {
        logInfo(`[Hub] Server unreachable at ${DEEPANALYZE_CONFIG.serverUrl}, running in standalone mode`);
      }

      globalThis.__hubClient = hubClient;

      // T16: First-build auto-sync from Hub (only runs if last_hub_sync_at IS NULL).
      // Placed AFTER globalThis.__hubClient assignment so the function can read it
      // directly without a circular import on routes/hub.ts.
      try {
        const { maybeAutoSyncOnStartup } = await import("./services/hub/sync-from-hub.js");
        await maybeAutoSyncOnStartup();
      } catch (err) {
        logWarn(`[Hub] Auto-sync on startup failed: ${err instanceof Error ? err.message : err}`);
      }
    } catch (err) {
      logWarn(`[Hub] Worker mode initialization failed: ${err instanceof Error ? err.message : err}`);
    }
  }
}
