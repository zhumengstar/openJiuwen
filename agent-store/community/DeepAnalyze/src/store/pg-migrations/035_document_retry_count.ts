// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze - PG Migration 035: Add retry_count column to documents
// =============================================================================
// 背景: ProcessingQueue.handleJobError 通过 setTimeout 重试失败任务,
// 但 retryCount 只存在内存里。当 watchdog 60s 后扫描 INTERMEDIATE_STATUSES
// 中的"卡住"任务时(包括正在 setTimeout 等待重试的任务),会重新入队但
// retryCount 丢失(传 undefined → 重置为 0),导致 PDF 无限重试死亡循环。
// See issue #258.
//
// 本 migration 在 documents 表加 retry_count 列,让重试计数跨进程持久化:
//   1. handleJobError 每次调度重试时,UPDATE documents SET retry_count = nextRetry
//   2. recoverStaleJobs 重新入队时,SELECT retry_count 并传给 enqueue
//   3. 当 retry_count >= maxRetries 时,recoverStaleJobs 直接标记为 error,
//      不再恢复(避免恢复一个已知会失败的任务)
//
// 默认值 0 保证现有记录无缝升级。
// =============================================================================

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 35,
  name: 'document_retry_count',
  sql: `
ALTER TABLE documents
  ADD COLUMN IF NOT EXISTS retry_count INTEGER NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS idx_documents_retry_count
  ON documents (retry_count);
`,
};
