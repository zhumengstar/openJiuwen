// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — PUT /hooks 仅保存配置，下一次任务生效；Provider 连通性测试保留在 TS 模型层；Agent引擎模式收敛为local/remote；下架 Docling 与 VLM sidecar 配置接口

// =============================================================================
// DeepAnalyze - Settings & Provider API Routes
// =============================================================================
// REST API for managing model provider configurations and system settings.
// =============================================================================

import { Hono, type Context } from "hono";
import { delegationHeaders } from "../middleware/auth-bridge.js";
import { tenantOf } from "../utils/tenant.js";
import { getPool } from "../../store/pg.js";
import { PgModuleStatesRepo } from "../../store/repos/module-states.js";
import { getRepos } from "../../store/repos/index.js";
import type { ProviderConfig, ProviderDefaults } from "../../store/repos/index.js";
import { getAllProviders, getProviderMetadata, type ProviderMetadata } from "../../models/provider-registry.js";
import { isLocalEndpoint } from "../utils/local-endpoint.js";
import { bumpConfigVersion } from "../../models/router.js";
import { testProviderConnectivity } from "../../models/provider-test.js";
import { DEFAULT_AGENT_SETTINGS } from "../../services/agent/types.js";
import type { AgentSettings } from "../../services/agent/types.js";
import {
  DEFAULT_EVOLUTION_CONFIG,
  parseEvolutionConfig,
  setCachedEvolutionConfig,
  invalidateEvolutionConfigCache,
  type SelfEvolutionConfig,
} from "../../services/agent/evolution-config.js";
import { getAuthMode } from "../middleware/auth.js";
import { isSetupProfile } from "../setup-profile.js";
import { logErrorOutput, logInfo } from '../../utils/logger.js';
import { redactCredentials } from "../../utils/redact.js";
import {
  getMinerUSharedApiUrl,
  stopMinerULocalContainerInBackground,
} from "../mineru-local-manager.js";
import { checkMinerUHealth } from "../../services/document-processors/mineru-health.js";


const EMPTY_PROVIDER_DEFAULTS: ProviderDefaults = {
  main: "", summarizer: "", embedding: "", vlm: "",
  tts: "", image_gen: "", video_gen: "", music_gen: "",
  audio_transcribe: "", video_understand: "",
};

// Saving remains successful while Java is unavailable; runtime activation needs explicit acknowledgement.
async function applyRuntimeSettings(c: Context, scope: string, hooks?: unknown[]) {
  if (hooks !== undefined) {
    // Hooks are carried in the next task snapshot; array validation is not a Java reload ACK.
    return {
      applied: false,
      status: "configured",
      activation: "pending_reload",
      effectiveAt: "next_task",
    };
  }
  if (isSetupProfile()) {
    return { applied: false, activation: "pending" };
  }
  try {
    const { getAgentEngine } = await import("../../services/agent/engine/agent-engine-factory.js");
    const engine = await getAgentEngine();
    const headers = new Headers();
    const delegatedUser = delegationHeaders(c).get("x-da-auth-user");
    if (delegatedUser) headers.set("x-da-auth-user", delegatedUser);
    headers.set("X-Da-Tenant-Id", tenantOf(c));
    const user = c.get("user") as { id?: string } | undefined;
    headers.set("X-Da-User-Id", user?.id ?? tenantOf(c));
    const result = await engine.reloadConfig(scope, headers);
    const applied = result.reloaded === true;
    return {
      applied,
      activation: applied ? "applied" : "pending",
      effectiveVersion: result.effectiveVersion ?? null,
      ...(result.reason ? { reason: result.reason } : {}),
    };
  } catch {
    return { applied: false, activation: "pending", reason: "执行引擎配置重载请求失败" };
  }
}

function providerErrorSecrets(provider: ProviderConfig): string[] {
  const secrets: string[] = [provider.apiKey, provider.endpoint];
  try {
    const endpoint = new URL(provider.endpoint);
    secrets.push(endpoint.username, endpoint.password, ...endpoint.searchParams.values());
  } catch {
    // The raw endpoint is still redacted when it is not a valid URL.
  }
  return secrets;
}

export function createSettingsRoutes(): Hono {
  const router = new Hono();
  router.get("/embedding-reindex", async c => {
    const { getRemoteEmbeddingReindexWorker } = await import("../../services/knowledge/remote-embedding-reindex.js");
    return c.json({ request: await getRemoteEmbeddingReindexWorker().state() });
  });

  // -----------------------------------------------------------------------
  // Root — endpoint discovery
  // -----------------------------------------------------------------------

  router.get("/", (c) => c.json({
    status: "ok",
    message: "Settings API",
    endpoints: [
      "GET    /registry — List all known provider types",
      "GET    /registry/:id — Get provider type metadata",
      "GET    /providers — List configured providers",
      "GET    /providers/:id — Get provider settings",
      "PUT    /providers/:id — Create/update provider",
      "DELETE /providers/:id — Delete provider",
      "POST   /providers/:id/test — Test provider connectivity",
      "GET    /defaults — Get default role assignments",
      "PUT    /defaults — Update default role assignments",
      "GET    /agent — Get agent runtime settings",
      "PUT    /agent — Update agent runtime settings",
      "GET    /key/:key — Get a single setting value",
      "PUT    /key/:key — Set a single setting value",
      "GET    /enhanced-models — List enhanced model configs",
      "PUT    /enhanced-models — Update enhanced model configs",
      "POST   /auto-configure — Auto-discover and configure providers from env vars",
    ],
  }));

  // -----------------------------------------------------------------------
  // Provider registry (read-only metadata about all known providers)
  // -----------------------------------------------------------------------

  /** List all known provider types from the registry */
  router.get("/registry", (c) => {
    return c.json(getAllProviders());
  });

  /** Get metadata for a single provider type */
  router.get("/registry/:id", (c) => {
    const meta = getProviderMetadata(c.req.param("id"));
    if (!meta) {
      return c.json({ error: "Provider type not found in registry" }, 404);
    }
    return c.json(meta);
  });

  // -----------------------------------------------------------------------
  // Provider CRUD (user-configured instances)
  // -----------------------------------------------------------------------

  /** List all configured providers */
  router.get("/providers", async (c) => {
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    return c.json(settings);
  });

  /** Get a single provider */
  router.get("/providers/:id", async (c) => {
    const repos = await getRepos();
    const allSettings = await repos.settings.getProviderSettings();
    const provider = allSettings.providers.find((p: ProviderConfig) => p.id === c.req.param("id"));
    if (!provider) {
      return c.json({ error: "Provider not found" }, 404);
    }
    return c.json(provider);
  });

  /** Create or update a provider */
  router.put("/providers/:id", async (c) => {
    const body = await c.req.json<ProviderConfig>();
    const id = c.req.param("id");

    if (body.id !== id) {
      return c.json({ error: "Provider ID in body does not match URL" }, 400);
    }

    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    const idx = settings.providers.findIndex((p: ProviderConfig) => p.id === id);
    if (idx >= 0) {
      settings.providers[idx] = body;
    } else {
      settings.providers.push(body);
    }

    // Auto-assign as default main provider if no default is set yet
    if (!settings.defaults.main && body.enabled) {
      logInfo(`[Settings] Auto-assigning "${id}" as default main provider`);
      settings.defaults.main = id;
    }

    await repos.settings.saveProviderSettings(settings);

    bumpConfigVersion();
    return c.json({
      success: true,
      provider: body,
      defaults: settings.defaults,
      ...await applyRuntimeSettings(c, "providers"),
    });
  });

  /** Delete a provider */
  router.delete("/providers/:id", async (c) => {
    const repos = await getRepos();
    const id = c.req.param("id");
    const settings = await repos.settings.getProviderSettings();
    const before = settings.providers.length;
    settings.providers = settings.providers.filter((p: ProviderConfig) => p.id !== id);
    if (settings.providers.length === before) {
      return c.json({ error: "Provider not found" }, 404);
    }
    // Clear any defaults that reference the deleted provider
    const defaults = settings.defaults;
    for (const key of Object.keys(defaults)) {
      if (defaults[key] === id) {
        defaults[key] = "";
      }
    }
    await repos.settings.saveProviderSettings(settings);
    bumpConfigVersion();
    logInfo(`[Settings] Deleted provider "${id}", cleared stale default references`);
    return c.json({ success: true, ...await applyRuntimeSettings(c, "providers") });
  });

  // -----------------------------------------------------------------------
  // Default role assignments
  // -----------------------------------------------------------------------

  /** Get current defaults */
  router.get("/defaults", async (c) => {
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    return c.json(settings.defaults);
  });

  /** Update default role assignments */
  router.put("/defaults", async (c) => {
    const body = await c.req.json<Partial<ProviderDefaults>>();
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();

    // Validate that referenced providers exist and have API keys configured.
    // Local endpoints (Ollama, native BGE-M3 on :11435, Whisper on :9877, etc.)
    // are exempt from the apiKey check — they don't require one.
    // Internal endpoints (private IP ranges, hostnames without public TLD)
    // are also exempt — corporate vLLM/triton deployments often have no apiKey (#142).
    const providers = settings.providers ?? [];
    for (const [role, providerId] of Object.entries(body)) {
      if (!providerId) { continue; }
      const provider = (providers as Array<Record<string, unknown>>).find(p => p.id === providerId);
      if (!provider) {
        return c.json({ success: false, error: `Provider "${providerId}" not found (cannot set as ${role})` }, 400);
      }
      if (!provider.enabled) {
        return c.json({ success: false, error: `Provider "${providerId}" is disabled (cannot set as ${role})` }, 400);
      }
      // Note: any truthy apiKey passes this check, including the sentinel
      // value "none" — that's how users declare "this endpoint doesn't require
      // auth" for corporate vLLM/Triton instances whose hostnames aren't
      // recognized by isLocalEndpoint (#242).
      if (!provider.apiKey && !isLocalEndpoint(provider.endpoint)) {
        return c.json({ success: false, error: `Provider "${providerId}" has no API key configured (cannot set as ${role}). If this endpoint does not require authentication, set its apiKey to "none" explicitly.` }, 400);
      }
    }

    const oldEmbedding = settings.defaults.embedding;
    settings.defaults = { ...settings.defaults, ...body };
    logInfo(`[Settings] Updating defaults:`, JSON.stringify(body), `→ main="${settings.defaults.main}"`);
    await repos.settings.saveProviderSettings(settings);
    bumpConfigVersion();

    // Trigger async reindex if embedding provider changed
    if (process.env.DA_REMOTE_PROFILE !== 'setup' && body.embedding !== undefined && body.embedding !== oldEmbedding && body.embedding !== "") {
      logInfo(`[Settings] Embedding provider changed: "${oldEmbedding}" → "${body.embedding}", triggering reindex...`);
      const { getRemoteEmbeddingReindexWorker } = await import("../../services/knowledge/remote-embedding-reindex.js");
      void getRemoteEmbeddingReindexWorker().flush();
    }

    const { getRemoteEmbeddingReindexWorker } = await import("../../services/knowledge/remote-embedding-reindex.js");
    const maintenance = await getRemoteEmbeddingReindexWorker().state();
    return c.json({
      success: true,
      defaults: settings.defaults,
      knowledgeReindex: maintenance,
      ...await applyRuntimeSettings(c, "providers"),
    });
  });

  // -----------------------------------------------------------------------
  // Test provider connectivity
  // -----------------------------------------------------------------------

  /** Test if a provider endpoint is reachable */
  router.post("/providers/:id/test", async (c) => {
    const repos = await getRepos();
    const allSettings = await repos.settings.getProviderSettings();
    const provider = allSettings.providers.find((p: ProviderConfig) => p.id === c.req.param("id"));
    if (!provider) {
      return c.json({ error: "Provider not found" }, 404);
    }

    try {
      const result = await testProviderConnectivity(provider, allSettings.defaults);
      const secrets = providerErrorSecrets(provider);
      return c.json({
        ...result,
        ...(result.error ? { error: redactCredentials(result.error, secrets) } : {}),
        ...(result.warning ? { warning: redactCredentials(result.warning, secrets) } : {}),
      });
    } catch (err) {
      return c.json({
        success: false,
        error: redactCredentials(
          err instanceof Error ? err.message : String(err),
          providerErrorSecrets(provider),
        ),
      });
    }
  });

  // -----------------------------------------------------------------------
  // Agent settings (runtime-configurable)
  // -----------------------------------------------------------------------

  /** Get agent runtime settings */
  router.get("/agent", async (c) => {
    const repos = await getRepos();
    const raw = await repos.settings.get("agent_settings");
    if (!raw) { return c.json({ ...DEFAULT_AGENT_SETTINGS }); }
    try {
      const parsed = JSON.parse(raw) as Partial<AgentSettings>;
      return c.json({ ...DEFAULT_AGENT_SETTINGS, ...parsed });
    } catch {
      return c.json({ ...DEFAULT_AGENT_SETTINGS });
    }
  });

  /** Update agent runtime settings */
  router.put("/agent", async (c) => {
    const body = await c.req.json<Partial<AgentSettings>>();
    const repos = await getRepos();

    // Get current settings
    const raw = await repos.settings.get("agent_settings");
    let current = { ...DEFAULT_AGENT_SETTINGS };
    if (raw) {
      try { current = { ...DEFAULT_AGENT_SETTINGS, ...JSON.parse(raw) }; } catch {}
    }
    const merged = { ...current, ...body };
    await repos.settings.set("agent_settings", JSON.stringify(merged));

    return c.json({ success: true, settings: merged, ...await applyRuntimeSettings(c, "runtime") });
  });

  // -----------------------------------------------------------------------
  // Self-evolution configuration
  // -----------------------------------------------------------------------

  /** Get self-evolution config */
  router.get("/evolution", async (c) => {
    const repos = await getRepos();
    const raw = await repos.settings.get("self_evolution_config");
    const config = parseEvolutionConfig(raw);
    setCachedEvolutionConfig(config);
    return c.json(config);
  });

  /** Update self-evolution config */
  router.put("/evolution", async (c) => {
    const body = await c.req.json<Partial<SelfEvolutionConfig>>();
    const repos = await getRepos();

    // Get current
    const raw = await repos.settings.get("self_evolution_config");
    const current = parseEvolutionConfig(raw);

    // Merge
    const merged: SelfEvolutionConfig = {
      enabled: body.enabled ?? current.enabled,
      modules: {
        persistentMemory: body.modules?.persistentMemory ?? current.modules.persistentMemory,
        memoryAccumulation: body.modules?.memoryAccumulation ?? current.modules.memoryAccumulation,
        skillEvolution: body.modules?.skillEvolution ?? current.modules.skillEvolution,
        skillMaintenance: body.modules?.skillMaintenance ?? current.modules.skillMaintenance,
        historyRecall: body.modules?.historyRecall ?? current.modules.historyRecall,
        autoDream: body.modules?.autoDream ?? current.modules.autoDream,
        trajectoryReflection: body.modules?.trajectoryReflection ?? current.modules.trajectoryReflection,
        trajectoryDistillation: body.modules?.trajectoryDistillation ?? current.modules.trajectoryDistillation,
        qualityEvaluation: body.modules?.qualityEvaluation ?? current.modules.qualityEvaluation,
      },
      params: {
        nudgeInterval: body.params?.nudgeInterval ?? current.params.nudgeInterval,
        curatorIntervalDays: body.params?.curatorIntervalDays ?? current.params.curatorIntervalDays,
        archiveAfterDays: body.params?.archiveAfterDays ?? current.params.archiveAfterDays,
        staleAfterDays: body.params?.staleAfterDays ?? current.params.staleAfterDays,
        memoryBudget: body.params?.memoryBudget ?? current.params.memoryBudget,
        reflectionBudget: body.params?.reflectionBudget ?? current.params.reflectionBudget,
        distillationBatch: body.params?.distillationBatch ?? current.params.distillationBatch,
        distillationThreshold: body.params?.distillationThreshold ?? current.params.distillationThreshold,
        distillationCategoryLimit: body.params?.distillationCategoryLimit ?? current.params.distillationCategoryLimit,
        reflectionQualityThreshold: body.params?.reflectionQualityThreshold ?? current.params.reflectionQualityThreshold,
        evaluationBudget: body.params?.evaluationBudget ?? current.params.evaluationBudget,
      },
    };

    await repos.settings.set("self_evolution_config", JSON.stringify(merged));
    setCachedEvolutionConfig(merged);
    return c.json({ success: true, config: merged, ...await applyRuntimeSettings(c, "evolution") });
  });

  // -----------------------------------------------------------------------
  // Evolution data endpoints
  // -----------------------------------------------------------------------

  /** List agent memory entries */
  router.get("/evolution/memories", async (c) => {
    const repos = await getRepos();
    const category = c.req.query("category");
    const memories = await repos.agentMemory.list({ category });
    const count = await repos.agentMemory.count();
    return c.json({ memories, count });
  });

  /** Delete a single memory entry */
  router.delete("/evolution/memories/:id", async (c) => {
    const repos = await getRepos();
    const id = c.req.param("id");
    const ok = await repos.agentMemory.remove(id);
    return ok ? c.json({ success: true }) : c.json({ error: "Not found" }, 404);
  });

  /** Clear all memory entries */
  router.delete("/evolution/memories", async (c) => {
    const repos = await getRepos();
    const count = await repos.agentMemory.removeAll();
    return c.json({ success: true, deleted: count });
  });

  /** Get evolution stats */
  router.get("/evolution/stats", async (c) => {
    const repos = await getRepos();
    const [memoryCount, skillStats] = await Promise.all([
      repos.agentMemory.count(),
      repos.skillUsage.count(),
    ]);
    return c.json({ memoryCount, skillStats });
  });

  // -----------------------------------------------------------------------
  // Generic settings
  // -----------------------------------------------------------------------

  /** Get a setting value */
  router.get("/key/:key", async (c) => {
    const repos = await getRepos();
    const value = await repos.settings.get(c.req.param("key"));
    if (value === null) {
      return c.json({ error: "Setting not found" }, 404);
    }
    return c.json({ key: c.req.param("key"), value });
  });

  /** Set a setting value */
  router.put("/key/:key", async (c) => {
    try {
      const body = await c.req.json();
      const key = c.req.param("key");
    if (key === "embedding_reindex_request") return c.json({ error: "Maintenance state is managed by the configuration transaction and worker" }, 403);
      if (!key) { return c.json({ error: "Missing key" }, 400); }
      // JSON-encode the value so it's valid for the jsonb column
      const serialized = JSON.stringify(body?.value ?? body);
      const repos = await getRepos();
      await repos.settings.set(key, serialized);
      const value = body?.value ?? body;
      const scope = key === "agent_settings" ? "runtime" : key === "self_evolution_config" ? "evolution" : key === "mcp_servers" ? "mcp" : undefined;
      const activation = key === "agent_hooks"
        ? (Array.isArray(value) ? await applyRuntimeSettings(c, "hooks", value) : { applied: false, activation: "pending" })
        : scope ? await applyRuntimeSettings(c, scope) : {};
      return c.json({ key, value, ...activation });
    } catch (err) {
      return c.json({ error: err instanceof Error ? err.message : String(err) }, 500);
    }
  });

  // -----------------------------------------------------------------------
  // Enhanced models
  // -----------------------------------------------------------------------

  /** Get enhanced model entries */
  router.get("/enhanced-models", async (c) => {
    const repos = await getRepos();
    const raw = await repos.settings.get("enhanced_models");
    if (!raw) { return c.json([]); }
    try {
      return c.json(JSON.parse(raw));
    } catch {
      return c.json([]);
    }
  });

  /** Save enhanced model entries */
  router.put("/enhanced-models", async (c) => {
    const models = await c.req.json<unknown[]>();
    const repos = await getRepos();
    await repos.settings.set("enhanced_models", JSON.stringify(models));
    bumpConfigVersion();
    return c.json({
      success: true,
      count: models.length,
      ...await applyRuntimeSettings(c, "providers"),
    });
  });

  // -----------------------------------------------------------------------
  // Auto-configure providers from env vars
  // -----------------------------------------------------------------------

  /** Auto-discover and configure providers from environment variables */
  router.post("/auto-configure", async (c) => {
    const results: Array<{ provider: string; status: string; error?: string }> = [];

    // Map of env var names to provider registry IDs
    const envToProvider: Record<string, { id: string; modelRole: string; model: string; extraModels?: Array<{ id: string; model: string; role: string }> }> = {
      MINIMAX_API_KEY: {
        id: "minimax",
        modelRole: "main",
        model: "MiniMax-M3",
        extraModels: [
          { id: "minimax-embedding", model: "embo-01", role: "embedding" },
          { id: "minimax-tts", model: "Speech-2.8", role: "tts" },
          { id: "minimax-image", model: "image-01", role: "image_gen" },
          { id: "minimax-video", model: "Hailuo-2.3-768p-6s", role: "video_gen" },
          { id: "minimax-music", model: "Music-2.6", role: "music_gen" },
        ],
      },
      OPENAI_API_KEY: {
        id: "openai",
        modelRole: "main",
        model: "gpt-5.4",
      },
      ANTHROPIC_API_KEY: {
        id: "anthropic",
        modelRole: "main",
        model: "claude-sonnet-4-20250514",
      },
      DEEPSEEK_API_KEY: {
        id: "deepseek",
        modelRole: "main",
        model: "deepseek-chat",
      },
      OPENROUTER_API_KEY: {
        id: "openrouter",
        modelRole: "main",
        model: "anthropic/claude-4.5-sonnet",
      },
      DASHSCOPE_API_KEY: {
        id: "qwen",
        modelRole: "main",
        model: "qwen3.5-plus",
      },
      MOONSHOT_API_KEY: {
        id: "moonshot",
        modelRole: "main",
        model: "kimi-k2.5",
      },
      ZHIPUAI_API_KEY: {
        id: "zhipu",
        modelRole: "main",
        model: "glm-5.1",
      },
      GROQ_API_KEY: {
        id: "groq",
        modelRole: "main",
        model: "llama-3.3-70b-versatile",
      },
      MISTRAL_API_KEY: {
        id: "mistral",
        modelRole: "main",
        model: "mistral-large-latest",
      },
      GEMINI_API_KEY: {
        id: "gemini",
        modelRole: "main",
        model: "gemini-2.5-pro",
      },
    };

    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    const existingIds = new Set(settings.providers.map((p) => p.id));

    // Per-provider recommended max output tokens.
    // 0 = let the API provider decide automatically (recommended).
    const RECOMMENDED_MAX_TOKENS: Record<string, number> = {
      openai: 0,
      anthropic: 64000,
      deepseek: 0,
      minimax: 0,
      qwen: 0,
      moonshot: 0,
      zhipu: 0,
      openrouter: 0,
      groq: 0,
      mistral: 0,
      gemini: 0,
    };

    for (const [envKey, config] of Object.entries(envToProvider)) {
      const apiKey = process.env[envKey];
      if (!apiKey) {
        results.push({ provider: config.id, status: "skipped", error: `Env var ${envKey} not set` });
        continue;
      }

      const meta = getProviderMetadata(config.id);
      if (!meta) {
        results.push({ provider: config.id, status: "skipped", error: "Provider not in registry" });
        continue;
      }

      // Create main provider
      const provider: ProviderConfig = {
        id: config.id,
        name: meta.name,
        type: "openai-compatible",
        endpoint: meta.apiBase,
        apiKey,
        model: config.model,
        maxTokens: RECOMMENDED_MAX_TOKENS[config.id] ?? 16384,
        supportsToolUse: true,
        enabled: true,
      };

      if (!existingIds.has(config.id)) {
        settings.providers.push(provider);
      } else {
        const idx = settings.providers.findIndex((p) => p.id === config.id);
        if (idx >= 0) { settings.providers[idx] = provider; }
      }

      results.push({ provider: config.id, status: "configured" });

      // Create extra models (e.g. embedding, TTS, etc.)
      if (config.extraModels) {
        for (const extra of config.extraModels) {
          const extraProvider: ProviderConfig = {
            id: extra.id,
            name: `${meta.name} (${extra.model})`,
            type: "openai-compatible",
            endpoint: meta.apiBase,
            apiKey,
            model: extra.model,
            maxTokens: 8192,
            supportsToolUse: false,
            enabled: true,
          };

          if (!existingIds.has(extra.id)) {
            settings.providers.push(extraProvider);
          } else {
            const idx = settings.providers.findIndex((p) => p.id === extra.id);
            if (idx >= 0) { settings.providers[idx] = extraProvider; }
          }

          results.push({ provider: extra.id, status: "configured" });
        }
      }

      // Set as default for its primary role if not already set
      const roleKey = config.modelRole as string;
      if (!(settings.defaults as Record<string, string>)[roleKey]) {
        (settings.defaults as Record<string, string>)[roleKey] = config.id;
      }
    }

    // Save updated settings
    await repos.settings.saveProviderSettings(settings);
    bumpConfigVersion();

    return c.json({
      success: true,
      configured: results.filter((r) => r.status === "configured").length,
      skipped: results.filter((r) => r.status === "skipped").length,
      results,
      ...await applyRuntimeSettings(c, "providers"),
    });
  });

  // -----------------------------------------------------------------------
  // MinerU document processing configuration
  // -----------------------------------------------------------------------

  /** Get current MinerU config */
  router.get("/mineru-config", async (c) => {
    const repos = await getRepos();
    const raw = await repos.settings.get("mineru_config");
    const { DEFAULT_MINERU_CONFIG } = await import("../../services/document-processors/mineru-client.js");
    let config = { ...DEFAULT_MINERU_CONFIG };
    if (raw) {
      try { config = { ...DEFAULT_MINERU_CONFIG, ...JSON.parse(raw) }; } catch { /* malformed legacy values fall back to defaults */ }
    }
    const moduleState = await new PgModuleStatesRepo(await getPool()).get("mineru");
    if (moduleState) {
      const apiUrl = moduleState.mode === "remote"
        ? moduleState.remoteEndpoint ?? config.apiUrl
        : moduleState.mode === "local"
          ? getMinerUSharedApiUrl()
          : "";
      config = {
        ...config,
        mode: moduleState.mode,
        apiUrl,
        enabled: moduleState.status === "running",
      };
    }
    return c.json(config);
  });

  /** Update MinerU functional config. Deployment mode stays owned by /api/modules. */
  router.put("/mineru-config", async (c) => {
    const body = await c.req.json();
    const repos = await getRepos();
    const moduleRepo = new PgModuleStatesRepo(await getPool());
    const moduleState = await moduleRepo.get("mineru");

    const raw = await repos.settings.get("mineru_config");
    const { DEFAULT_MINERU_CONFIG } = await import("../../services/document-processors/mineru-client.js");
    let current = { ...DEFAULT_MINERU_CONFIG };
    if (raw) {
      try { current = { ...DEFAULT_MINERU_CONFIG, ...JSON.parse(raw) }; } catch {}
    }
    const lifecycleRequested = body.mode !== undefined || body.apiUrl !== undefined || body.enabled !== undefined;
    const requestedMode = lifecycleRequested && (body.mode === "local" || body.mode === "remote" || body.mode === "disabled")
      ? body.mode
      : lifecycleRequested && body.apiUrl
        ? "remote"
        : moduleState?.mode ?? current.mode ?? "disabled";

    let apiUrl = "";
    let enabled = false;
    if (!lifecycleRequested) {
      apiUrl = moduleState?.mode === "remote"
        ? moduleState.remoteEndpoint ?? current.apiUrl
        : moduleState?.mode === "local"
          ? getMinerUSharedApiUrl()
          : "";
      enabled = moduleState?.status === "running";
    } else if (requestedMode === "local") {
      stopMinerULocalContainerInBackground();
      apiUrl = getMinerUSharedApiUrl();
      enabled = (await checkMinerUHealth(apiUrl, 3000)).healthy;
    } else if (requestedMode === "remote") {
      stopMinerULocalContainerInBackground();
      const endpoint = typeof body.apiUrl === "string" && body.apiUrl.trim()
        ? body.apiUrl.trim()
        : moduleState?.remoteEndpoint ?? current.apiUrl;
      if (!endpoint) {
        return c.json({ error: "remote endpoint is required for remote mode" }, 400);
      }
      try {
        const url = new URL(endpoint);
        if (url.protocol !== "http:" && url.protocol !== "https:") {
          throw new Error("invalid protocol");
        }
        apiUrl = url.toString().replace(/\/+$/, "");
      } catch {
        return c.json({ error: "remote endpoint must be a valid http(s) URL" }, 400);
      }
      enabled = (await checkMinerUHealth(apiUrl, 3000)).healthy;
    } else {
      stopMinerULocalContainerInBackground();
    }

    if (lifecycleRequested && requestedMode === "remote") {
      const health = await checkMinerUHealth(apiUrl, 3000);
      await moduleRepo.upsert({
        moduleId: "mineru",
        mode: "remote",
        status: health.healthy ? "running" : "error",
        remoteEndpoint: apiUrl,
        remoteApiKey: moduleState?.remoteApiKey ?? null,
        remoteProtocol: "mineru-rest",
        lastError: health.healthy ? null : health.error ?? "health check failed",
        startedAt: health.healthy ? new Date() : null,
      });
    } else if (lifecycleRequested && requestedMode === "local") {
      await moduleRepo.upsert({
        moduleId: "mineru",
        mode: "local",
        status: moduleState?.installedAt ? "installed" : "not_installed",
        remoteEndpoint: null,
        remoteApiKey: null,
        remoteProtocol: null,
        startedAt: null,
        lastError: null,
      });
    } else if (lifecycleRequested && requestedMode === "disabled") {
      await moduleRepo.disable("mineru");
    }

    const merged = {
      ...current,
      ...body,
      mode: requestedMode,
      apiUrl,
      enabled,
    };
    await repos.settings.set("mineru_config", JSON.stringify(merged));
    bumpConfigVersion();
    return c.json({ success: true, config: merged });
  });

  /** Check MinerU API connectivity */
  router.get("/mineru-status", async (c) => {
    try {
      const repos = await getRepos();
      const raw = await repos.settings.get("mineru_config");
      const { DEFAULT_MINERU_CONFIG } = await import("../../services/document-processors/mineru-client.js");
      const config = raw
        ? { ...DEFAULT_MINERU_CONFIG, ...JSON.parse(raw) }
        : { ...DEFAULT_MINERU_CONFIG };

      const moduleState = await new PgModuleStatesRepo(await getPool()).get("mineru");
      const mode = moduleState?.mode ?? config.mode ?? "disabled";
      const apiUrl = mode === "remote"
        ? moduleState?.remoteEndpoint ?? config.apiUrl
        : mode === "local"
          ? getMinerUSharedApiUrl()
          : "";
      const enabled = mode === "disabled"
        ? false
        : moduleState?.status === "running";

      if (mode === "disabled") {
        return c.json({ connected: false, enabled: false, apiUrl: "" });
      }

      const health = await checkMinerUHealth(apiUrl, 5000);
      const connected = mode === "disabled" ? false : health.healthy;

      // Try to get version info
      let version: string | undefined;
      if (connected) {
        try {
          const resp = await fetch(health.endpoint);
          const data = await resp.json() as { version?: string };
          version = data.version;
        } catch { /* ignore */ }
      }

      return c.json({ connected, enabled, version, apiUrl });
    } catch (err) {
      return c.json({ connected: false, error: err instanceof Error ? err.message : String(err) });
    }
  });

  // -----------------------------------------------------------------------
  // Pipeline strategy configuration
  // -----------------------------------------------------------------------

  /** Get current pipeline strategies */
  router.get("/pipeline-strategies", async (c) => {
    const repos = await getRepos();
    const raw = await repos.settings.get("pipeline_strategies");
    if (!raw) {
      const { DEFAULT_STRATEGIES } = await import("../../services/document-processors/pipeline-strategies.js");
      return c.json(DEFAULT_STRATEGIES);
    }
    try {
      return c.json(JSON.parse(raw));
    } catch {
      const { DEFAULT_STRATEGIES } = await import("../../services/document-processors/pipeline-strategies.js");
      return c.json(DEFAULT_STRATEGIES);
    }
  });

  /** Update pipeline strategies */
  router.put("/pipeline-strategies", async (c) => {
    const body = await c.req.json();
    const repos = await getRepos();
    await repos.settings.set("pipeline_strategies", JSON.stringify(body));
    return c.json({ success: true });
  });

  // -----------------------------------------------------------------------
  // Hooks API — CRUD for agent hooks
  // -----------------------------------------------------------------------

  // GET /hooks — list all hooks
  router.get("/hooks", async (c) => {
    const repos = await getRepos();
    const raw = await repos.settings.get("agent_hooks");
    const hooks = raw ? JSON.parse(raw) : [];
    return c.json({ hooks });
  });

  // PUT /hooks — save all hooks (replace)
  router.put("/hooks", async (c) => {
    const body = await c.req.json<{ hooks: unknown[] }>();
    if (!Array.isArray(body.hooks)) {
      return c.json({ error: "hooks must be an array" }, 400);
    }
    const repos = await getRepos();
    await repos.settings.set("agent_hooks", JSON.stringify(body.hooks));

    return c.json({ success: true, count: body.hooks.length, ...await applyRuntimeSettings(c, "hooks", body.hooks) });
  });

  // -----------------------------------------------------------------------
  // Auth & Hub connection settings
  // -----------------------------------------------------------------------

  /** GET /auth — get auth settings (mode + any stored config) */
  router.get("/auth", async (c) => {
    const repo = (await getRepos()).settings;
    const raw = await repo.get("auth");
    const settings = raw ? JSON.parse(raw) : { mode: getAuthMode() };
    return c.json(settings);
  });

  /** PUT /auth — update auth settings (merge with existing) */
  // Fields that MUST NOT be settable via this endpoint (auth-bypass prevention).
  const SENSITIVE_AUTH_FIELDS = new Set([
    "passwordHash",
    "password",
    "mode",
    "username",
  ]);

  router.put("/auth", async (c) => {
    const body = await c.req.json<Record<string, unknown>>();

    // Reject any attempt to set sensitive fields directly
    for (const key of Object.keys(body)) {
      if (SENSITIVE_AUTH_FIELDS.has(key)) {
        return c.json(
          { error: `field "${key}" is not settable via this endpoint` },
          400,
        );
      }
    }

    const repo = (await getRepos()).settings;
    const raw = await repo.get("auth");
    const existing = raw ? JSON.parse(raw) : {};
    const merged = { ...existing, ...body };
    await repo.set("auth", JSON.stringify(merged));
    return c.json({ ok: true, settings: merged });
  });

  /** GET /hub — get Hub connection settings + live status (sanitized) */
  router.get("/hub", async (c) => {
    const repo = (await getRepos()).settings;
    const raw = await repo.get("hub_connection");
    const stored = raw ? JSON.parse(raw) : { connected: false, configured: false };

    // Build a sanitized response — never expose workerToken or other secrets
    const sanitized: Record<string, unknown> = {
      configured: stored.configured ?? Boolean(stored.hubUrl),
      connected: stored.connected ?? false,
      hubUrl: stored.hubUrl ?? "",
    };
    if (stored.connectedAt !== undefined) {
      sanitized.connectedAt = stored.connectedAt;
    }
    if (stored.workerId !== undefined) {
      sanitized.workerId = stored.workerId;
    }

    // Augment with live HubClient status if available
    const client = globalThis.__hubClient;
    if (client && typeof client.isConnected === "function") {
      sanitized.liveConnected = client.isConnected();
    }
    return c.json(sanitized);
  });

  /** POST /hub/connect — store Hub connection and attempt to connect */
  router.post("/hub/connect", async (c) => {
    const body = await c.req.json<{ hubUrl: string; joinToken: string }>();
    const repo = (await getRepos()).settings;

    // Save connection settings first. Only a real HubClient acknowledgement may
    // set connected=true; a failed registration must not leave a stale success.
    await repo.set("hub_connection", JSON.stringify({
      configured: true,
      connected: false,
      hubUrl: body.hubUrl,
      savedAt: new Date().toISOString(),
    }));

    // Try to actually connect via HubClient if method exists (Task H1)
    const client = globalThis.__hubClient;
    if (client && typeof client.connectToHub === "function") {
      try {
        const result = await client.connectToHub(body.hubUrl, body.joinToken);
        await repo.set("hub_connection", JSON.stringify({
          configured: true,
          connected: true,
          hubUrl: body.hubUrl,
          savedAt: new Date().toISOString(),
          workerId: result.workerId,
        }));
        return c.json({
          ok: true,
          configured: true,
          connected: true,
          workerId: result.workerId,
        });
      } catch (e) {
        return c.json({
          ok: false,
          configured: true,
          connected: false,
          activation: "unverified",
          error: e instanceof Error ? e.message : String(e),
        }, 400);
      }
    }

    // HubClient not initialized or connectToHub not yet implemented
    return c.json({
      ok: true,
      configured: true,
      connected: false,
      activation: "pending",
      note: "connection settings stored; HubClient connect pending",
    });
  });

  /** POST /hub/disconnect — clear Hub connection */
  router.post("/hub/disconnect", async (c) => {
    const client = globalThis.__hubClient;
    if (client && typeof client.disconnectFromHub === "function") {
      try { await client.disconnectFromHub(); } catch { /* ignore */ }
    }
    const repo = (await getRepos()).settings;
    await repo.set("hub_connection", JSON.stringify({ configured: false, connected: false }));
    return c.json({ ok: true });
  });

  // -----------------------------------------------------------------------
  // Subservice status (from ModelServiceSupervisor)
  // -----------------------------------------------------------------------

  router.get("/services", async (c) => {
    // Returns module_states for all 4 infrastructure modules.
    // Replaces the old supervisor-based getStatus() which returned a
    // discriminated union only for currently-running services.
    try {
      const { getPool } = await import("../../store/pg.ts");
      const { PgModuleStatesRepo } = await import("../../store/repos/module-states.ts");
      const repo = new PgModuleStatesRepo(await getPool());
      const states = await repo.list();
      // Emit as { moduleId: { status, mode } } map for easy frontend consumption.
      const result: Record<string, { status: string; mode: string }> = {};
      for (const s of states) {
        result[s.moduleId] = { status: s.status, mode: s.mode };
      }
      return c.json(result);
    } catch {
      // module_states unavailable — return empty object (frontend treats
      // missing modules as 'not_installed' / 'disabled').
      return c.json({});
    }
  });

  return router;
}
