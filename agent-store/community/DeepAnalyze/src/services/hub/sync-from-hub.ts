// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：空值判断统一使用严格等值；编码规范：为单语句分支补充花括号、合并重复导入；编码规范：日志输出统一收口到 logger；下架 Docling 配置同步

// sync-from-hub.ts — Lock-aware selective config sync from Hub to local DA.
//
// Consumes T13's `/api/v1/config-templates/by-worker/merged` endpoint via an
// injected `fetcher` (so tests don't need a real HubClient). Hub admin authors
// a merged template blob; this module decides what to apply locally based on
// lock semantics:
//   - locked field → force-apply (admin override)
//   - local empty (null / not set) → apply (fill empty)
//   - otherwise → skip (preserve local custom value)

import { query, getPool } from "../../store/pg.js";
import { getRepos } from "../../store/repos/index.js";
import { PgModuleStatesRepo, type ModuleId } from "../../store/repos/module-states.js";
import { bumpConfigVersion } from "../../models/router.js";
import type { RecommendedConfig, ModuleStateTemplate } from "./types.js";
import { logErrorOutput, logInfo } from '../../utils/logger.js';


/** Top-level settings keys that sync tracks. */
const SYNC_KEYS = [
  "providers",
  "agentSettings",
  "mineruConfig",
  "enhancedModels",
  "hooks",
  "apiKey",
] as const;
type SyncKey = (typeof SYNC_KEYS)[number];

/** Map RecommendedConfig camelCase keys to settings table keys. */
const SETTINGS_KEY_MAP: Record<SyncKey, string> = {
  providers: "providers", // saveProviderSettings handles this specially
  agentSettings: "agent_settings",
  mineruConfig: "mineru_config",
  enhancedModels: "enhanced_models",
  hooks: "agent_hooks",
  apiKey: "api_key",
};

/**
 * Decide whether to apply a hub-side field to local.
 * - locked: always apply (admin force-override)
 * - local null/undefined: apply (fill empty)
 * - otherwise: skip (preserve local custom value)
 */
export function shouldApplyField(
  fieldPath: string,
  localValue: unknown,
  hubValue: unknown,
  lockedPaths: string[],
): boolean {
  if (lockedPaths.includes(fieldPath)) { return true; }
  if (localValue === null || localValue === undefined) { return true; }
  return false;
}

export interface SyncResult {
  appliedFields: string[];
  skippedFields: string[];
}

/**
 * Fetch merged template from Hub and selectively apply to local settings.
 * Lock-aware: locked fields force-apply; non-locked only fill empties.
 *
 * @param fetcher - injected so tests don't need to mock HubClient.
 *                  T16 wraps it as `() => hubClient.fetchMergedTemplate()`.
 */
export async function syncConfigFromHub(
  fetcher: () => Promise<RecommendedConfig | null>,
): Promise<SyncResult> {
  const template = await fetcher();
  if (!template) {
    return { appliedFields: [], skippedFields: [] };
  }

  const lockedPaths = template.fieldLocks?.lockedPaths ?? [];
  const repos = await getRepos();
  const pool = await getPool();
  const moduleStatesRepo = new PgModuleStatesRepo(pool);
  const applied: string[] = [];
  const skipped: string[] = [];

  // ─── Settings JSON keys ───
  for (const key of SYNC_KEYS) {
    const hubValue = template[key];
    if (hubValue === null || hubValue === undefined) { continue; } // template doesn't specify this key

    // Read local value (raw settings row, may be null)
    const localRaw = await repos.settings.get(SETTINGS_KEY_MAP[key]);
    const localValue = localRaw ? JSON.parse(localRaw) : null;

    if (shouldApplyField(key, localValue, hubValue, lockedPaths)) {
      if (key === "providers") {
        await repos.settings.saveProviderSettings(
          hubValue as RecommendedConfig["providers"],
        );
      } else {
        await repos.settings.set(SETTINGS_KEY_MAP[key], JSON.stringify(hubValue));
      }
      applied.push(key);
    } else {
      skipped.push(key);
    }
  }

  // ─── Module states ───
  if (template.moduleStates) {
    for (const moduleId of Object.keys(template.moduleStates)) {
      const hubState: ModuleStateTemplate = template.moduleStates[moduleId];
      const fieldPath = `moduleStates.${moduleId}`;
      const local = await moduleStatesRepo.get(moduleId);

      const localIsEmpty = !local || local.status === "not_installed";
      const isLocked = lockedPaths.some(
        (p) => p === fieldPath || p.startsWith(`${fieldPath}.`),
      );

      if (isLocked || localIsEmpty) {
        await moduleStatesRepo.upsert({
          moduleId: moduleId as ModuleId,
          status: hubState.status,
          mode: hubState.mode,
          remoteEndpoint: hubState.endpoint ?? null,
        });
        applied.push(fieldPath);
      } else {
        skipped.push(fieldPath);
      }
    }
  }

  // ─── Hot-reload trigger + sync timestamp ───
  if (applied.length > 0) {
    bumpConfigVersion();
  }
  await query(
    `UPDATE config_versions SET last_hub_sync_at = now(), updated_at = now() WHERE id = 'singleton'`,
  );

  return { appliedFields: applied, skippedFields: skipped };
}

/**
 * Whether to trigger auto-sync on first build.
 * Only in hub auth mode and only if we've never synced.
 */
export async function shouldAutoSyncOnFirstBuild(): Promise<boolean> {
  if (process.env.DA_AUTH_MODE !== "hub") { return false; }
  const { rows } = await query(
    `SELECT last_hub_sync_at FROM config_versions WHERE id = 'singleton'`,
  );
  return rows[0]?.last_hub_sync_at === null || rows[0]?.last_hub_sync_at === undefined;
}

/**
 * Trigger auto-sync on first hub-mode build.
 * Reads globalThis.__hubClient directly to avoid circular import with routes/hub.ts.
 * Returns silently if not in hub mode, already synced, or HubClient not initialized.
 */
export async function maybeAutoSyncOnStartup(): Promise<void> {
  if (process.env.DA_AUTH_MODE !== "hub") { return; }
  if (!(await shouldAutoSyncOnFirstBuild())) { return; }

  const hubClient = (
    globalThis as { __hubClient?: { fetchMergedTemplate(): Promise<RecommendedConfig | null> } }
  ).__hubClient;
  if (!hubClient) {
    logErrorOutput("[startup] auto-sync skipped: HubClient not initialized");
    return;
  }

  try {
    logInfo("[startup] first hub build detected, auto-syncing config...");
    const result = await syncConfigFromHub(() => hubClient.fetchMergedTemplate());
    logInfo(
      `[startup] auto-sync done: applied=${result.appliedFields.length}, skipped=${result.skippedFields.length}`,
    );
  } catch (e) {
    logErrorOutput("[startup] auto-sync failed:", e);
  }
}
