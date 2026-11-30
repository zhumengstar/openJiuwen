// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/src/domain/host-server-stats.ts
// Dashboard 顶部聚合统计：主机 / GPU 三态 / Worker / 用户分配。
import { query } from "../store/pg.js";

export interface DashboardStats {
  hosts: { total: number; active: number; down: number; maintenance: number };
  gpus: { total: number; free: number; daUsed: number; externalUsed: number };
  workers: { total: number; online: number; pending: number };
  users: { total: number; assignedToWorker: number };
}

interface CountRow {
  [key: string]: string | null;
}

/**
 * 主机统计：总数 / 探活通过(active) / 探活失败(down) / maintenance 状态。
 * - last_probe_ok = true  → active
 * - last_probe_ok = false → down
 * - status = 'maintenance' → maintenance（独立于探活结果）
 */
async function getHostStats(): Promise<DashboardStats["hosts"]> {
  const { rows } = await query<CountRow>(`
    SELECT
      COUNT(*)::int AS total,
      COUNT(*) FILTER (WHERE last_probe_ok = true)::int AS active,
      COUNT(*) FILTER (WHERE last_probe_ok = false)::int AS down,
      COUNT(*) FILTER (WHERE status = 'maintenance')::int AS maintenance
    FROM host_servers
  `);
  const r = rows[0];
  return {
    total: Number(r.total ?? 0),
    active: Number(r.active ?? 0),
    down: Number(r.down ?? 0),
    maintenance: Number(r.maintenance ?? 0),
  };
}

/**
 * GPU 三态统计：总数 / free / da占用 / external占用。
 * classified_as 取值：'free' | 'da' | 'external'（migration 042）。
 */
async function getGpuStats(): Promise<DashboardStats["gpus"]> {
  const { rows } = await query<CountRow>(`
    SELECT
      COUNT(*)::int AS total,
      COUNT(*) FILTER (WHERE classified_as = 'free')::int AS free,
      COUNT(*) FILTER (WHERE classified_as = 'da')::int AS da_used,
      COUNT(*) FILTER (WHERE classified_as = 'external')::int AS external_used
    FROM host_gpu_status
  `);
  const r = rows[0];
  return {
    total: Number(r.total ?? 0),
    free: Number(r.free ?? 0),
    daUsed: Number(r.da_used ?? 0),
    externalUsed: Number(r.external_used ?? 0),
  };
}

/**
 * Worker 统计：总数 / 在线(healthy) / 待审批(pending)。
 *
 * 注意：last_heartbeat_status 存储 'healthy'/'degraded'/'down'（migration 040，
 * worker-heartbeat.ts），而非 'online'。'online' 是 workers.status 列的取值之一
 * （migration 021 扩展后含 'pending','approved','online','offline' 等），
 * 但那是生命周期状态，不代表实时心跳健康度。Dashboard 顶部用 healthy 计数在线。
 */
async function getWorkerStats(): Promise<DashboardStats["workers"]> {
  const { rows } = await query<CountRow>(`
    SELECT
      COUNT(*)::int AS total,
      COUNT(*) FILTER (WHERE last_heartbeat_status = 'healthy')::int AS online,
      COUNT(*) FILTER (WHERE status = 'pending')::int AS pending
    FROM workers
  `);
  const r = rows[0];
  return {
    total: Number(r.total ?? 0),
    online: Number(r.online ?? 0),
    pending: Number(r.pending ?? 0),
  };
}

/**
 * 用户统计：总数（排除软删除 'deleted'） / 已分配 worker 数。
 *
 * users.assigned_worker_id 是直接指向 worker 的外键列（migration 001 line 31），
 * 因此无需 LEFT JOIN，直接用 IS NOT NULL 判定已分配。
 */
async function getUserStats(): Promise<DashboardStats["users"]> {
  const { rows } = await query<CountRow>(`
    SELECT
      COUNT(*) FILTER (WHERE status != 'deleted')::int AS total,
      COUNT(*) FILTER (WHERE status != 'deleted' AND assigned_worker_id IS NOT NULL)::int AS assigned
    FROM users
  `);
  const r = rows[0];
  return {
    total: Number(r.total ?? 0),
    assignedToWorker: Number(r.assigned ?? 0),
  };
}

/**
 * 聚合 Dashboard 顶部资源总览数据。四个子查询并行执行。
 */
export async function getDashboardStats(): Promise<DashboardStats> {
  const [hosts, gpus, workers, users] = await Promise.all([
    getHostStats(),
    getGpuStats(),
    getWorkerStats(),
    getUserStats(),
  ]);
  return { hosts, gpus, workers, users };
}
