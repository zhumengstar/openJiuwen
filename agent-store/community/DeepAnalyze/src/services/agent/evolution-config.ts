// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Self-Evolution Configuration
// Controls all self-evolution features. Stored in settings table.
// Default: OFF — user must explicitly enable.
// =============================================================================

export interface SelfEvolutionConfig {
  /** Master switch. When false, all self-evolution logic is completely skipped. */
  enabled: boolean;

  modules: {
    /** Persistent agent memory — inject accumulated experience into system prompt. */
    persistentMemory: boolean;
    /** Background Review extracts tool techniques and workflow improvements. */
    memoryAccumulation: boolean;
    /** Background Review creates/updates/patches skills. */
    skillEvolution: boolean;
    /** Curator periodically archives stale skills and merges similar ones. */
    skillMaintenance: boolean;
    /** Agent can search past sessions for relevant experience. */
    historyRecall: boolean;
    /** AutoDream — periodic cross-session knowledge integration. */
    autoDream: boolean;
    /** Trajectory reflection — language-space diagnosis of failed runs (GEPA-inspired). */
    trajectoryReflection: boolean;
    /** Trajectory distillation — recurring failures → reusable SoP skills (SkillX/Trace2Skill-inspired). */
    trajectoryDistillation: boolean;
    /** Quality evaluation — LLM judges whether output substantively addresses the request. */
    qualityEvaluation: boolean;
  };

  params: {
    /** How many user turns before triggering a background review (default: 10). */
    nudgeInterval: number;
    /** Curator run interval in days (default: 7). */
    curatorIntervalDays: number;
    /** Days of inactivity before archiving a skill (default: 90). */
    archiveAfterDays: number;
    /** Days of inactivity before marking a skill stale (default: 30). */
    staleAfterDays: number;
    /** Token budget for agent memory injection (default: 8000). */
    memoryBudget?: number;
    /** Token budget per trajectory reflection diagnosis (default: 4000). */
    reflectionBudget?: number;
    /** Number of trajectories to batch before distilling into a skill (default: 10). */
    distillationBatch?: number;
    /** Recurrence threshold for distilling a failure into a SoP skill (default: 3). */
    distillationThreshold?: number;
    /** Max SoP skills per semantic category before CREATE is refused (default: 5). Guards library inflation. */
    distillationCategoryLimit?: number;
    /** Quality threshold below which trajectory reflection is triggered (default: 80). */
    reflectionQualityThreshold?: number;
    /** Token budget for quality evaluation judgment (default: 2000). */
    evaluationBudget?: number;
  };
}

export const DEFAULT_EVOLUTION_CONFIG: SelfEvolutionConfig = {
  enabled: false,
  modules: {
    persistentMemory: true,
    memoryAccumulation: true,
    skillEvolution: true,
    skillMaintenance: true,
    historyRecall: true,
    autoDream: true,
    trajectoryReflection: true,
    trajectoryDistillation: true,
    qualityEvaluation: true,
  },
  params: {
    nudgeInterval: 10,
    curatorIntervalDays: 7,
    archiveAfterDays: 90,
    staleAfterDays: 30,
    reflectionBudget: 4000,
    distillationBatch: 10,
    distillationThreshold: 3,
    distillationCategoryLimit: 5,
    reflectionQualityThreshold: 80,
    evaluationBudget: 2000,
  },
};

// In-memory cache, invalidated on write
let _cachedConfig: SelfEvolutionConfig | null = null;

export function getCachedEvolutionConfig(): SelfEvolutionConfig | null {
  return _cachedConfig;
}

export function invalidateEvolutionConfigCache(): void {
  _cachedConfig = null;
}

export function setCachedEvolutionConfig(config: SelfEvolutionConfig): void {
  _cachedConfig = config;
}

/** Parse and validate evolution config from raw JSON string. */
export function parseEvolutionConfig(raw: string | null | undefined): SelfEvolutionConfig {
  if (!raw) { return { ...DEFAULT_EVOLUTION_CONFIG }; }
  try {
    const parsed = JSON.parse(raw);
    // Merge with defaults to handle missing fields
    return {
      enabled: parsed.enabled ?? DEFAULT_EVOLUTION_CONFIG.enabled,
      modules: {
        persistentMemory: parsed.modules?.persistentMemory ?? DEFAULT_EVOLUTION_CONFIG.modules.persistentMemory,
        memoryAccumulation: parsed.modules?.memoryAccumulation ?? DEFAULT_EVOLUTION_CONFIG.modules.memoryAccumulation,
        skillEvolution: parsed.modules?.skillEvolution ?? DEFAULT_EVOLUTION_CONFIG.modules.skillEvolution,
        skillMaintenance: parsed.modules?.skillMaintenance ?? DEFAULT_EVOLUTION_CONFIG.modules.skillMaintenance,
        historyRecall: parsed.modules?.historyRecall ?? DEFAULT_EVOLUTION_CONFIG.modules.historyRecall,
        autoDream: parsed.modules?.autoDream ?? DEFAULT_EVOLUTION_CONFIG.modules.autoDream,
        trajectoryReflection: parsed.modules?.trajectoryReflection ?? DEFAULT_EVOLUTION_CONFIG.modules.trajectoryReflection,
        trajectoryDistillation: parsed.modules?.trajectoryDistillation ?? DEFAULT_EVOLUTION_CONFIG.modules.trajectoryDistillation,
        qualityEvaluation: parsed.modules?.qualityEvaluation ?? DEFAULT_EVOLUTION_CONFIG.modules.qualityEvaluation,
      },
      params: {
        nudgeInterval: parsed.params?.nudgeInterval ?? DEFAULT_EVOLUTION_CONFIG.params.nudgeInterval,
        curatorIntervalDays: parsed.params?.curatorIntervalDays ?? DEFAULT_EVOLUTION_CONFIG.params.curatorIntervalDays,
        archiveAfterDays: parsed.params?.archiveAfterDays ?? DEFAULT_EVOLUTION_CONFIG.params.archiveAfterDays,
        staleAfterDays: parsed.params?.staleAfterDays ?? DEFAULT_EVOLUTION_CONFIG.params.staleAfterDays,
        memoryBudget: parsed.params?.memoryBudget ?? DEFAULT_EVOLUTION_CONFIG.params.memoryBudget,
        reflectionBudget: parsed.params?.reflectionBudget ?? DEFAULT_EVOLUTION_CONFIG.params.reflectionBudget,
        distillationBatch: parsed.params?.distillationBatch ?? DEFAULT_EVOLUTION_CONFIG.params.distillationBatch,
        distillationThreshold: parsed.params?.distillationThreshold ?? DEFAULT_EVOLUTION_CONFIG.params.distillationThreshold,
        distillationCategoryLimit: parsed.params?.distillationCategoryLimit ?? DEFAULT_EVOLUTION_CONFIG.params.distillationCategoryLimit,
        reflectionQualityThreshold: parsed.params?.reflectionQualityThreshold ?? DEFAULT_EVOLUTION_CONFIG.params.reflectionQualityThreshold,
        evaluationBudget: parsed.params?.evaluationBudget ?? DEFAULT_EVOLUTION_CONFIG.params.evaluationBudget,
      },
    };
  } catch {
    return { ...DEFAULT_EVOLUTION_CONFIG };
  }
}
