// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Migration 040: workers 表加 last_heartbeat_status 列
 *
 * 背景：#14 — Monitoring UI 无法区分 down vs degraded。
 * 根因：recordHeartbeat 只写 boolean last_heartbeat_ok，丢失了
 *   computeStatus 返回的 "healthy"/"degraded"/"down" 三态信息。
 *   getOverview 看到 last_heartbeat_ok=false 一律标 "degraded"，
 *   module 真的 down 时也显示 "降级" 而非 "故障"。
 *
 * 修复：加 last_heartbeat_status TEXT 列，存 computeStatus 的完整状态。
 *   保留 last_heartbeat_ok 不动（backward compat，WorkerDetail 等仍读）。
 *
 * 向后兼容：ADD COLUMN IF NOT EXISTS；NULLABLE，旧数据无影响。
 */
import type { QueryResultRow } from "pg";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  await query(`
    ALTER TABLE workers
      ADD COLUMN IF NOT EXISTS last_heartbeat_status TEXT;
  `);
}

export async function down(_query: QueryFn): Promise<void> {
  // 加列是向后兼容扩展，down 不写（按设计原则：跨版本回滚靠备份）
}
