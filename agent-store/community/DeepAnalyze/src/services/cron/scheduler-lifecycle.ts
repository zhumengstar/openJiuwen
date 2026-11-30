// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - CronScheduler Lifecycle
// Singleton lifecycle management for the CronScheduler.
// Separated from scheduler.ts to avoid circular imports.
// =============================================================================

import { CronScheduler } from "./scheduler.js";

let instance: CronScheduler | null = null;

/**
 * Start the CronScheduler singleton.
 * Called at server boot after the agent system is pre-warmed.
 */
export function startCronScheduler(): CronScheduler {
  instance ??= new CronScheduler();
  instance.start();
  return instance;
}

/**
 * Get the current CronScheduler instance (may be null if not started).
 */
export function getCronScheduler(): CronScheduler | null {
  return instance;
}
