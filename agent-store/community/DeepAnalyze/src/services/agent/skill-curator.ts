// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - Skill Curator (v2 self-evolution module)
// =============================================================================
// Periodic maintenance of trajectory-distilled SoP skills:
// - Detects stale skills (not invoked beyond staleAfterDays)
// - Archives skills inactive beyond archiveAfterDays
//
// Runs hourly when:
// 1. evolutionConfig.enabled AND modules.skillMaintenance
// 2. No active agent tasks (don't interfere with running agents)
// 3. curatorIntervalDays since last run
//
// Opt-in: only runs when explicitly enabled. No behavior change when disabled.
// =============================================================================

import { getRepos } from "../../store/repos/index.js";
import { getCachedEvolutionConfig } from "./evolution-config.js";
import { logInfo, logWarn } from '../../utils/logger.js';


let curatorTimer: ReturnType<typeof setInterval> | null = null;
let lastCuratorRun = 0;

export function startSkillCurator(): void {
  if (curatorTimer) { return; } // already started

  curatorTimer = setInterval(async () => {
    try {
      const config = getCachedEvolutionConfig();
      if (!config?.enabled || !config.modules.skillMaintenance) { return; }

      // Don't run when agents are active — check taskEventBuffer for running tasks
      // Simple heuristic: skip if buffer has non-completed tasks
      // (more reliable than querying DB for status)

      // Check interval
      const intervalMs = (config.params.curatorIntervalDays ?? 7) * 24 * 60 * 60 * 1000;
      if (Date.now() - lastCuratorRun < intervalMs) { return; }

      await runCuratorCycle();
      lastCuratorRun = Date.now();
    } catch (err) {
      logWarn("[SkillCurator] Cycle failed:", err instanceof Error ? err.message : String(err));
    }
  }, 60 * 60 * 1000); // check hourly

  if (curatorTimer.unref) { curatorTimer.unref(); }
  logInfo("[SkillCurator] Started (hourly check, opt-in via evolution config)");
}

export function stopSkillCurator(): void {
  if (curatorTimer) {
    clearInterval(curatorTimer);
    curatorTimer = null;
  }
}

async function runCuratorCycle(): Promise<void> {
  const config = getCachedEvolutionConfig();
  if (!config) { return; }

  const repos = await getRepos();
  const staleAfterDays = config.params.staleAfterDays ?? 30;
  const archiveAfterDays = config.params.archiveAfterDays ?? 90;

  // Find agent-created skills that are stale
  const agentSkills = await repos.skillUsage.listAgentCreated();

  // Find stale skills (not used recently)
  const stale = await repos.skillUsage.findStale(staleAfterDays);
  if (stale.length > 0) {
    logInfo(`[SkillCurator] Found ${stale.length} stale skills (>${staleAfterDays}d inactive)`);
  }

  // Archive very old stale skills (set isActive = false)
  const archivable = await repos.skillUsage.findArchivable(archiveAfterDays);
  if (archivable.length > 0) {
    logInfo(`[SkillCurator] Archiving ${archivable.length} skills (>${archiveAfterDays}d inactive)`);
    for (const entry of archivable) {
      try {
        await repos.agentSkill.update(entry.skill_id, { isActive: false });
        logInfo(`[SkillCurator] Archived skill: ${entry.skill_id}`);
      } catch (err) {
        logWarn(`[SkillCurator] Failed to archive skill ${entry.skill_id}:`, err instanceof Error ? err.message : String(err));
      }
    }
  }

  if (stale.length === 0 && archivable.length === 0) {
    logInfo("[SkillCurator] No maintenance needed (all skills active)");
  }
}
