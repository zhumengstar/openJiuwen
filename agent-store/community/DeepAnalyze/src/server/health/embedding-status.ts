// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// /api/health — embedding provider status computation (extracted from app.ts)
// =============================================================================
// Why this file exists:
//
// EmbeddingManager is lazy — `this.provider` only re-resolves inside the
// private `ensureCurrent()`, which is invoked solely from `embed()` and
// `embedBatch()`. `getStatus()` just reads `this.provider?.name` without
// refreshing. So when hub sync (sync-from-hub.ts) writes a new embedding
// provider to DB and calls bumpConfigVersion(), the runtime manager keeps
// the stale provider until the next actual embed call.
//
// Previously /api/health anchored its API-key check on `getStatus().provider`
// (the stale runtime name). After a hub sync, that stale name no longer
// matched the freshly-written DB row, the key lookup found nothing, and the
// banner incorrectly reported "embedding key 没有配置" until the next embed.
//
// Fix: resolve the active embedding provider id directly from DB, mirroring
// EmbeddingManager.resolveProvider()'s priority order. Runtime state is only
// a last-resort fallback (for YAML-only / hash-fallback deployments that
// never touch settings.providers).
//
// History preserved (per "保留历史优化" principle):
//   - LOCAL_OR_HASH exemption (#73 / #77 — key-less builtins / local services)
//   - isLocalEndpoint exemption (corporate vLLM / Docker service names)
//   - status priority: not_configured > degraded > ok
//   - mainProviderHasKey field (frontend SystemStatusBanner.tsx depends on it)
// =============================================================================

import { isLocalEndpoint } from "../utils/local-endpoint.js";

/**
 * Built-in / local providers that legitimately run without an API key.
 * Mirrors the set hard-coded in the original /api/health (issue #73/#77).
 */
const LOCAL_OR_HASH = new Set([
  "hash-fallback",
  "local-bge-m3",
  "local-whisper",
]);

/** Runtime state passed in by the caller (from EmbeddingManager.getStatus()). */
export interface EmbeddingRuntimeState {
  /** `this.provider?.name` — stale across hub sync until next embed() */
  provider: string | null;
  dimension: number | null;
  degraded: boolean;
  cooldownRemainingMs: number;
}

/** Shape returned to /api/health. Mirrors the pre-extraction response body. */
export interface EmbeddingHealthResult {
  status: "ok" | "not_configured" | "degraded";
  provider: string | null;
  dimension: number | null;
  degraded: boolean;
  cooldownRemainingMs: number;
  mainProviderHasKey: boolean;
}

/**
 * Minimal view of ProviderSettings this module needs. Defining it locally
 * (rather than importing the full ProviderSettings interface) keeps the test
 * suite free of repo-layer coupling — tests construct this object directly.
 */
export interface EmbeddingSettingsSnapshot {
  providers: Array<{
    id: string;
    name?: string;
    enabled?: boolean;
    apiKey?: string;
    endpoint?: string;
    dimension?: number;
  }>;
  defaults: {
    embedding?: string | null;
  } | null;
}

/**
 * Resolve the active embedding provider id directly from DB settings, using
 * the same priority order as EmbeddingManager.resolveProvider() (embedding.ts:555):
 *
 *   1. settings.defaults.embedding — explicit admin/user choice, if enabled
 *   2. auto-discover — first enabled provider with "embedding" in id or name
 *   3. null — no DB-direct candidate; caller falls back to runtime name
 *
 * Returns the provider config (not just the id) so the caller can also read
 * its apiKey / endpoint without a second scan.
 */
function resolveDbDirectProvider(settings: EmbeddingSettingsSnapshot | null | undefined) {
  if (!settings || !Array.isArray(settings.providers)) { return null; }

  // Priority 1: explicit default
  const defaultId = settings.defaults?.embedding;
  if (defaultId) {
    const explicit = settings.providers.find((p) => p && p.id === defaultId && p.enabled);
    if (explicit) { return explicit; }
  }

  // Priority 2: auto-discover by "embedding" keyword (mirrors
  // EmbeddingManager.tryDiscoverEmbeddingProvider — embedding.ts:583)
  const discovered = settings.providers.find(
    (p) =>
      p &&
      p.enabled &&
      (p.id.toLowerCase().includes("embedding") ||
        (typeof p.name === "string" && p.name.toLowerCase().includes("embedding"))),
  );
  if (discovered) { return discovered; }

  return null;
}

/**
 * Pure-function core: compute embedding health from runtime state + a settings
 * snapshot. This is the unit-testable surface — no DB, no imports of store
 * layer. The /api/health handler supplies the snapshot; tests construct one
 * directly.
 *
 * Decision tree:
 *   - effectiveProviderId = DB-direct id, OR runtime name as fallback
 *   - if effectiveProviderId is in LOCAL_OR_HASH  → ok (exempt)
 *   - if effectiveProviderId resolves to a settings row:
 *       - hasKey = apiKey present OR isLocalEndpoint(endpoint)
 *       - not_configured if !hasKey
 *   - if effectiveProviderId can't be resolved (YAML-only, hash-fallback
 *     bootstrap, or settings read failure) → optimistic ok (preserve
 *     historical behavior; do not flip the banner on transient null state)
 *   - status priority: not_configured > degraded > ok
 */
export function computeEmbeddingHealthFromSettings(
  runtime: EmbeddingRuntimeState,
  settings: EmbeddingSettingsSnapshot | null | undefined,
): EmbeddingHealthResult {
  // Settings read failure (null) → preserve c87f20e's optimistic fallthrough.
  // The original /api/health wrapped the settings read + key check in a single
  // try/catch and defaulted `mainProviderHasKey = true` on any throw, so a
  // transient store hiccup didn't flip the banner on. We must NOT report
  // not_configured here: if the store is unreadable we can't actually verify
  // key absence, and a persistent false alarm is worse than a missed check
  // (the next embed() still surfaces real failures via the degraded path).
  if (!settings) {
    return {
      status: runtime.degraded ? "degraded" : "ok",
      provider: runtime.provider,
      dimension: runtime.dimension,
      degraded: runtime.degraded,
      cooldownRemainingMs: runtime.cooldownRemainingMs,
      mainProviderHasKey: true,
    };
  }

  const dbDirect = resolveDbDirectProvider(settings);

  // DB-direct wins. Runtime provider name is the fallback for deployments
  // that never populate settings.providers (YAML-only configs, hash-fallback
  // bootstrap, or transient settings read failures).
  const effectiveProviderId = dbDirect?.id ?? runtime.provider;
  const effectiveDimension = dbDirect?.dimension ?? runtime.dimension;

  let mainProviderHasKey = true;

  if (effectiveProviderId && !LOCAL_OR_HASH.has(effectiveProviderId)) {
    // Find the raw config row to check API key presence.
    // If DB-direct already gave us the row, reuse it; otherwise scan
    // settings.providers by id (this is the legacy path that matched
    // the pre-extraction code's `p.id === s.provider`).
    const cfg =
      dbDirect ??
      (settings?.providers ?? []).find((p) => p && p.id === effectiveProviderId && p.enabled);

    const apiKey = cfg?.apiKey ?? "";
    const endpoint = cfg?.endpoint ?? "";
    mainProviderHasKey = !!apiKey || isLocalEndpoint(endpoint);
  }

  let status: EmbeddingHealthResult["status"];
  if (!mainProviderHasKey) {
    status = "not_configured";
  } else if (runtime.degraded) {
    status = "degraded";
  } else {
    status = "ok";
  }

  return {
    status,
    provider: effectiveProviderId,
    dimension: effectiveDimension,
    degraded: runtime.degraded,
    cooldownRemainingMs: runtime.cooldownRemainingMs,
    mainProviderHasKey,
  };
}

/**
 * DB-aware wrapper used by /api/health. Reads settings via the repo layer,
 * then delegates to the pure core. Any settings-read failure degrades
 * gracefully to the runtime-only path (optimistic — matches the original
 * try/catch behavior so a transient store hiccup doesn't flip the banner).
 */
export async function computeEmbeddingHealth(
  runtime: EmbeddingRuntimeState,
): Promise<EmbeddingHealthResult> {
  let settings: EmbeddingSettingsSnapshot | null = null;
  try {
    const { getRepos } = await import("../../store/repos/index.js");
    const repos = await getRepos();
    settings = await repos.settings.getProviderSettings();
  } catch {
    // Settings read failure — pass null; pure core falls back to runtime.
  }
  return computeEmbeddingHealthFromSettings(runtime, settings);
}
