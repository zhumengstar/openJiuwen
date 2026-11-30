// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 合入 923 版本进程降级状态门控

// =============================================================================
// DeepAnalyze - Process Degraded State (REL-003)
// =============================================================================
// uncaughtException / unhandledRejection 的降级语义。
//
// 全局错误处理器（main.ts）默认 log-and-continue —— 单次偶发错误时这是
// 正确的（agent 任务自带错误隔离，一次异常不该杀掉整个多租户进程）。但
// 错误风暴（同一根源反复抛错）意味着进程状态已不可信：在途任务可能被
// 腐蚀、资源可能泄漏。此时继续接新任务只会腐蚀更多工作。
//
// 机制（通用，不含任何场景规则）：
//   - 每个未捕获错误记录进滑动窗口（DEGRADE_WINDOW_MS）
//   - 窗口内错误数达到 DEGRADE_THRESHOLD → 进入 degraded（只告警一次）
//   - degraded 是 half-open 的：不再迟滞到重启。最后一次崩溃静默
//     PROBE_QUIET_MS（2min）后新任务作为探测放行（admitNewTask=true，
//     健康面仍 degraded）；静默满 RECOVERY_QUIET_MS（5min 整窗）后完全
//     自愈（isDegraded=false）。探测期再崩 → 重闩（锚定 lastCrashAt）
//   - 消费方：agents 路由按 admitNewTask 拒绝新任务（503）；/api/health 暴露
//     status:"degraded" + 最近错误列表
// =============================================================================

export type CrashEventKind = "uncaughtException" | "unhandledRejection";

export interface CrashEvent {
  ts: number;
  kind: CrashEventKind;
  /** Truncated error message — health responses must stay small. */
  detail: string;
}

/** Sliding window length. */
export const DEGRADE_WINDOW_MS = 5 * 60_000;

/** Crash count within the window that trips degraded mode. */
export const DEGRADE_THRESHOLD = 10;

/** Quiet period after the last crash before probe tasks are admitted (half-open). */
export const PROBE_QUIET_MS = 120_000;

/** Full quiet window after the last crash that fully self-recovers degraded mode. */
export const RECOVERY_QUIET_MS = 5 * 60_000;

const DETAIL_MAX_LENGTH = 200;

let events: CrashEvent[] = [];
let degraded = false;
let lastCrashAt = 0;

/**
 * Record an uncaught exception / unhandled rejection. Called by the global
 * process error handlers in main.ts.
 */
export function recordCrashEvent(kind: CrashEventKind, detail: string): void {
  const now = Date.now();
  events.push({
    ts: now,
    kind,
    detail: detail.slice(0, DETAIL_MAX_LENGTH),
  });
  // Prune events outside the window (kept even after degraded for visibility)
  events = events.filter((e) => now - e.ts <= DEGRADE_WINDOW_MS);
  // Anchor half-open timing to the latest crash (including pre-degrade events)
  lastCrashAt = now;

  if (!degraded && events.length >= DEGRADE_THRESHOLD) {
    degraded = true;
    console.error(
      `[DegradedState] ${events.length} uncaught errors within ` +
        `${DEGRADE_WINDOW_MS / 1000}s — entering degraded mode. ` +
        `New agent tasks will be rejected (503) until a quiet window passes. ` +
        `See /api/health process.recentCrashes for the error list.`,
    );
  }
}

/**
 * Whether the process is in degraded mode. Self-recovers (half-open) after
 * a full quiet window since the last crash — no restart required.
 */
export function isDegraded(): boolean {
  if (!degraded) return false;
  if (Date.now() - lastCrashAt >= RECOVERY_QUIET_MS) {
    degraded = false;
    events = [];
    return false;
  }
  return true;
}

/**
 * Whether a NEW task may start. False right after a crash storm (503 gate);
 * true for probe tasks after PROBE_QUIET_MS of silence; a crash during the
 * probe period re-latches the gate (anchored to lastCrashAt).
 */
export function admitNewTask(): boolean {
  if (!isDegraded()) return true;
  return Date.now() - lastCrashAt >= PROBE_QUIET_MS;
}

/** Recent crash events (windowed) for /api/health. Lazily pruned on read. */
export function getRecentCrashEvents(): CrashEvent[] {
  const now = Date.now();
  events = events.filter((e) => now - e.ts <= DEGRADE_WINDOW_MS);
  return [...events];
}

/** @internal Test-only: reset the state machine. */
export function resetDegradedStateForTest(): void {
  events = [];
  degraded = false;
  lastCrashAt = 0;
}
