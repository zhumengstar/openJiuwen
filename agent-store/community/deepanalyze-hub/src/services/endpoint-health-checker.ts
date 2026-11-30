// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - Endpoint Health Checker (Spec §6.3.4)
// 周期性检查 worker_endpoints.health_url，自动清理过期记录。
// =============================================================================

import { query } from "../store/pg.js";

interface CandidateRow {
  id: string;
  health_url: string | null;
}

const FETCH_TIMEOUT_MS = 3000;
const CONCURRENCY = 20;
const STALE_AFTER_MIN = 5;
const EXPIRE_AFTER_MIN = 60;

/**
 * 单次扫描：
 * 1) DELETE last_heartbeat 超 1 小时的记录
 * 2) 拉取候选（health_url 非空 + 状态非 healthy 或 上次检查超 5min）
 * 3) 并发 fetch（每批 20），3s 超时；200 → healthy，否则 → unhealthy
 */
export async function checkEndpointsHealth(): Promise<{
  checked: number;
  healthy: number;
  unhealthy: number;
  deleted: number;
}> {
  // 1) 清理 last_heartbeat 超 1 小时的记录
  const expired = await query<{ id: string }>(`
    DELETE FROM worker_endpoints
    WHERE last_heartbeat < now() - interval '${EXPIRE_AFTER_MIN} minutes'
    RETURNING id
  `);
  const deleted = expired.rows.length;

  // 2) 拉取候选（需要 health_url + 状态非 healthy 或 上次检查超 5min）
  const { rows: candidates } = await query<CandidateRow>(`
    SELECT id, health_url FROM worker_endpoints
    WHERE health_url IS NOT NULL
      AND (health_status != 'healthy' OR last_checked IS NULL
           OR last_checked < now() - interval '${STALE_AFTER_MIN} minutes')
  `);

  // 3) 并发 fetch，每批 CONCURRENCY 个
  let healthy = 0;
  let unhealthy = 0;
  for (let i = 0; i < candidates.length; i += CONCURRENCY) {
    const batch = candidates.slice(i, i + CONCURRENCY);
    const results = await Promise.all(
      batch.map(async (c) => {
        try {
          const res = await fetch(c.health_url!, {
            signal: AbortSignal.timeout(FETCH_TIMEOUT_MS),
          });
          return { id: c.id, ok: res.ok };
        } catch {
          return { id: c.id, ok: false };
        }
      }),
    );
    for (const r of results) {
      if (r.ok) {
        healthy++;
      } else {
        unhealthy++;
      }
      await query(
        `UPDATE worker_endpoints
         SET health_status = $1, last_checked = now()
         WHERE id = $2`,
        [r.ok ? "healthy" : "unhealthy", r.id],
      );
    }
  }

  return { checked: candidates.length, healthy, unhealthy, deleted };
}

/**
 * 启动周期健康检查后台任务。
 * 初始延迟 30s（避开启动早期 DB 抖动），之后每 intervalSec 执行一次。
 * 返回 { stop } 句柄用于清除定时器。
 */
export function startEndpointHealthChecker(): { stop: () => void } {
  const intervalSec = parseInt(
    process.env.ENDPOINT_HEALTH_CHECK_INTERVAL_SEC ?? "120",
    10,
  );
  const handle = setInterval(() => {
    checkEndpointsHealth().catch((err) =>
      console.error("[endpoint-health-checker] periodic run failed:", err),
    );
  }, intervalSec * 1000);
  // 初始延迟 30s 启动（避开启动早期 DB 抖动）
  const initial = setTimeout(() => {
    checkEndpointsHealth().catch((err) =>
      console.error("[endpoint-health-checker] initial run failed:", err),
    );
  }, 30_000);
  return {
    stop: () => {
      clearInterval(handle);
      clearTimeout(initial);
    },
  };
}
