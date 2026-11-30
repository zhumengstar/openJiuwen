// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Worker heartbeat domain (T18).
 *
 * Records per-heartbeat audit rows + computes overview rollups.
 * Persistence layer for the existing POST /api/v1/workers/heartbeat handler.
 */
import type { Pool } from "pg";

// ─── Payload (camelCase, matches what DA's HubClient sends over the wire) ───

export interface GpuUsageEntry {
  deviceId: number;
  module: string; // embedding/asr/ocr/mineru/docling/vlm
  endpointUrl: string;
  memoryUsedMb?: number;
  modelName?: string;
  startedAt?: string;
}

export interface LocalEndpointEntry {
  module: string;
  endpointUrl: string;
  healthUrl?: string;
  isLocalGpu: boolean;
  remoteApiFallback?: string;
}

export interface HeartbeatPayload {
  workerId: string;
  status?: string;
  activeSessions?: number;
  activeTasks?: number;
  resourceUsage?: {
    cpuPercent?: number;
    memoryUsedGB?: number;
    memoryTotalGB?: number;
    diskUsedGB?: number;
    diskTotalGB?: number;
  };
  uptime?: number;
  daVersion?: string;
  moduleHealth?: Record<string, unknown>;
  currentTask?: string;
  // P3 heartbeat contract extensions (backward compatible — old DA omits these)
  gpuUsage?: GpuUsageEntry[];
  localEndpoints?: LocalEndpointEntry[];
}

export type WorkerHealthStatus = "healthy" | "degraded" | "down";

/**
 * Values allowed by the workers.status CHECK constraint:
 *   CHECK (status IN ('pending','approved','rejected','online','offline','draining'))
 *
 * DA workers may report runtime status values ("idle","busy","active", etc.) which
 * are NOT in this whitelist. normalizeWorkerStatus() maps any inbound value to a
 * valid lifecycle status so we can safely UPDATE workers.status on every heartbeat.
 */
const LIFECYCLE_STATUS = new Set([
  "pending",
  "approved",
  "rejected",
  "online",
  "offline",
  "draining",
]);

const RUNTIME_TO_ONLINE = new Set([
  "idle",
  "busy",
  "active",
  "healthy",
  "running",
  "waiting",
]);

/**
 * Normalize an inbound worker status string to a value accepted by the
 * workers.status CHECK constraint.
 *
 * - Lifecycle values ('online','offline','draining','pending','approved','rejected')
 *   pass through unchanged.
 * - Runtime values ('idle','busy','active','healthy','running','waiting') → 'online'
 *   (the worker is alive if it's sending heartbeats).
 * - Unknown / empty → 'online' (same reasoning: heartbeat ⇒ alive).
 */
export function normalizeWorkerStatus(raw: string | undefined | null): string {
  const s = (raw ?? "").trim().toLowerCase();
  if (LIFECYCLE_STATUS.has(s)) return s;
  if (RUNTIME_TO_ONLINE.has(s)) return "online";
  // Unknown / empty: worker sent a heartbeat, so it's alive.
  return "online";
}

/**
 * Toleron array extraction: non-array or missing returns [].
 * Logs a warning when the field is present but not an array (helps diagnose
 * malformed payloads from older/newer DA versions without throwing).
 */
function asArray<T>(raw: unknown, name: string): T[] {
  if (!Array.isArray(raw)) {
    if (raw !== undefined) {
      console.warn(
        `[heartbeat] field ${name} expected array, got ${typeof raw}, ignoring`,
      );
    }
    return [];
  }
  return raw as T[];
}

/**
 * Normalize the P3 heartbeat body fields from snake_case (as sent by DA) to
 * the camelCase shape used by the domain layer.
 *
 * Backward compatibility: when `gpu_usage` / `local_endpoints` are absent
 * (old DA versions), returns `{ gpuUsage: [], localEndpoints: [] }` — no throw.
 *
 * Toleron: when the fields are present but the wrong type, returns `[]` and
 * logs a warning.
 */
// Modules allowed by the worker_endpoints.module CHECK constraint
// (migration 041). Syncing a module outside this set would fail with
// `worker_endpoints_module_check` violation, breaking every heartbeat from
// DA workers that report `chat` / `kb` / `agents` etc.
const ALLOWED_ENDPOINT_MODULES = new Set([
  "embedding",
  "asr",
  "ocr",
  "mineru",
  "docling",
  "vlm",
  "other",
]);

export function normalizeHeartbeatBody(raw: Record<string, unknown>): {
  gpuUsage: GpuUsageEntry[];
  localEndpoints: LocalEndpointEntry[];
} {
  const gpuRaw = asArray<Record<string, unknown>>(raw.gpu_usage, "gpu_usage");
  const epRaw = asArray<Record<string, unknown>>(
    raw.local_endpoints,
    "local_endpoints",
  );

  const gpuUsage: GpuUsageEntry[] = gpuRaw
    .filter(
      (g) =>
        typeof g.device_id === "number" &&
        typeof g.module === "string" &&
        typeof g.endpoint_url === "string" &&
        ALLOWED_ENDPOINT_MODULES.has((g.module as string).toLowerCase()),
    )
    .map((g) => ({
      deviceId: g.device_id as number,
      module: g.module as string,
      endpointUrl: g.endpoint_url as string,
      memoryUsedMb:
        typeof g.memory_used_mb === "number"
          ? (g.memory_used_mb as number)
          : undefined,
      modelName:
        typeof g.model_name === "string" ? (g.model_name as string) : undefined,
      startedAt:
        typeof g.started_at === "string" ? (g.started_at as string) : undefined,
    }));

  const localEndpoints: LocalEndpointEntry[] = epRaw
    .filter(
      (e) =>
        typeof e.module === "string" &&
        typeof e.endpoint_url === "string" &&
        ALLOWED_ENDPOINT_MODULES.has((e.module as string).toLowerCase()),
    )
    .map((e) => ({
      module: e.module as string,
      endpointUrl: e.endpoint_url as string,
      healthUrl:
        typeof e.health_url === "string" ? (e.health_url as string) : undefined,
      isLocalGpu: e.is_local_gpu === true,
      remoteApiFallback:
        typeof e.remote_api_fallback === "string"
          ? (e.remote_api_fallback as string)
          : undefined,
    }));

  return { gpuUsage, localEndpoints };
}

/**
 * Compute rollup status from module health entries.
 * - Any "down" → "down"
 * - Any "degraded" → "degraded"
 * - Otherwise → "healthy"
 */
export function computeStatus(
  moduleHealth?: Record<string, unknown>,
): WorkerHealthStatus {
  if (!moduleHealth) return "healthy";
  // #38: Only consider modules that are actually installed.
  // Modules with status "not_installed" or "disabled" are optional and
  // should NOT affect overall worker health.
  const statuses = Object.values(moduleHealth)
    .map((m: unknown) => {
      const mod = m as { status?: string; mode?: string } | null | undefined;
      if (!mod) return null;
      // Skip not_installed and disabled modules
      if (mod.status === "not_installed" || mod.mode === "disabled" || mod.mode === "not_installed") {
        return null;
      }
      return mod.status;
    })
    .filter((s): s is string => Boolean(s));
  if (statuses.includes("down")) return "down";
  if (statuses.includes("degraded")) return "degraded";
  return "healthy";
}

/**
 * Record a heartbeat: insert history row + update workers current columns.
 * Health columns (last_heartbeat_at, last_heartbeat_ok, da_version, uptime_seconds)
 * come from migration 029; last_heartbeat is from migration 001 (backward compat).
 * Runtime state columns (status, active_sessions, active_tasks, resource_usage,
 * current_task) come from migration 001 and must stay fresh for GET / and GET /:id.
 */
export async function recordHeartbeat(
  pool: () => Pool,
  payload: HeartbeatPayload,
): Promise<void> {
  const status = computeStatus(
    payload.moduleHealth as Record<string, unknown> | undefined,
  );
  const moduleHealthJson = JSON.stringify(payload.moduleHealth ?? {});
  const resourceUsageJson = JSON.stringify(payload.resourceUsage ?? {});

  await pool().query(
    `INSERT INTO worker_health_history (worker_id, status, module_health, resource_usage, da_version)
     VALUES ($1, $2, $3::jsonb, $4::jsonb, $5)`,
    [payload.workerId, status, moduleHealthJson, resourceUsageJson, payload.daVersion ?? null],
  );

  // Map inbound payload.status (which may contain runtime values like "idle"/
  // "busy") to a value accepted by the workers.status CHECK constraint. This
  // restores status freshness on every heartbeat while respecting the whitelist.
  const normalizedWorkerStatus = normalizeWorkerStatus(payload.status);

  await pool().query(
    `UPDATE workers SET
      status = $2,
      last_heartbeat_at = now(),
      last_heartbeat_ok = $3,
      last_heartbeat_status = $4,
      da_version = $5,
      uptime_seconds = $6,
      last_heartbeat = now(),
      active_sessions = $7,
      active_tasks = $8,
      resource_usage = $9,
      current_task = $10
    WHERE id = $1`,
    [
      payload.workerId,
      normalizedWorkerStatus,
      status === "healthy",
      status,
      payload.daVersion ?? null,
      payload.uptime ?? 0,
      payload.activeSessions ?? 0,
      payload.activeTasks ?? 0,
      JSON.stringify(payload.resourceUsage ?? {}),
      payload.currentTask ?? null,
    ],
  );
}

export interface HealthHistoryEntry {
  id: number;
  worker_id: string;
  recorded_at: string;
  status: string;
  module_health: unknown;
  resource_usage: unknown;
  da_version: string | null;
}

export async function getHealthHistory(
  pool: () => Pool,
  workerId: string,
  hours = 24,
): Promise<HealthHistoryEntry[]> {
  const { rows } = await pool().query(
    `SELECT id, worker_id, recorded_at, status, module_health, resource_usage, da_version
     FROM worker_health_history
     WHERE worker_id = $1 AND recorded_at > now() - ($2 || ' hours')::interval
     ORDER BY recorded_at ASC`,
    [workerId, String(hours)],
  );
  return rows;
}

export interface MonitoringOverview {
  online: number;
  offline: number;
  degraded: number;
  down: number;
  unknown: number;
  workers: Array<{
    id: string;
    hostname: string;
    last_heartbeat_at: string | null;
    last_heartbeat_ok: boolean | null;
    last_heartbeat_status: string | null;
    da_version: string | null;
    assigned_user_id: string | null;
    user_name: string | null;
    ssh_target_host: string | null;
    health_status: "online" | "offline" | "degraded" | "down" | "unknown";
  }>;
}

/**
 * Build overview of all approved workers. Health status is derived from
 * last_heartbeat_at age + last_heartbeat_status (3-state):
 *  - no heartbeat ever → unknown
 *  - heartbeat older than 15 min → offline
 *  - heartbeat fresh, last_heartbeat_status="down" → down
 *  - heartbeat fresh, last_heartbeat_status="degraded" → degraded
 *  - otherwise → online
 *
 * Fallback: if last_heartbeat_status is NULL (old data before migration 040),
 * use last_heartbeat_ok boolean — false → degraded, true/NULL → online.
 */
export async function getOverview(pool: () => Pool): Promise<MonitoringOverview> {
  const { rows } = await pool().query(`
    SELECT w.id, w.hostname, w.last_heartbeat_at, w.last_heartbeat_ok, w.last_heartbeat_status, w.da_version,
           w.assigned_user_id, u.display_name AS user_name,
           h.ssh_target_host
    FROM workers w
    LEFT JOIN users u ON u.id = w.assigned_user_id
    LEFT JOIN host_servers h ON h.id = w.host_id
    WHERE w.status IN ('approved', 'online', 'offline')
  `);
  const now = Date.now();
  let online = 0,
    offline = 0,
    degraded = 0,
    down = 0,
    unknown = 0;
  for (const w of rows) {
    if (!w.last_heartbeat_at) {
      unknown++;
      w.health_status = "unknown";
      continue;
    }
    const ageMs = now - new Date(w.last_heartbeat_at).getTime();
    if (ageMs > 15 * 60 * 1000) {
      offline++;
      w.health_status = "offline";
      continue;
    }
    const hs = w.last_heartbeat_status;
    if (hs === "down") {
      down++;
      w.health_status = "down";
    } else if (hs === "degraded") {
      degraded++;
      w.health_status = "degraded";
    } else if (hs === "healthy") {
      online++;
      w.health_status = "online";
    } else if (w.last_heartbeat_ok === false) {
      // fallback for rows before migration 040 filled last_heartbeat_status
      degraded++;
      w.health_status = "degraded";
    } else {
      online++;
      w.health_status = "online";
    }
  }
  return { online, offline, degraded, down, unknown, workers: rows };
}
