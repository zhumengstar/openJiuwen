// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { randomUUID } from "node:crypto";
import { query } from "../store/pg.js";
import type { GpuUsageEntry, LocalEndpointEntry } from "./worker-heartbeat.js";

export async function getWorkerHostId(workerId: string): Promise<string | null> {
  const { rows } = await query<{ host_id: string | null }>(
    `SELECT host_id FROM workers WHERE id = $1`,
    [workerId],
  );
  return rows[0]?.host_id ?? null;
}

export async function syncWorkerEndpoints(
  workerId: string,
  hostId: string | null,
  gpuUsage: GpuUsageEntry[],
  localEndpoints: LocalEndpointEntry[],
): Promise<{ upserted: number; deleted: number }> {
  let upserted = 0;
  for (const ep of localEndpoints) {
    const gpuMatch = gpuUsage.find(g => g.module === ep.module);
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url,
                                     is_local_gpu, memory_used_mb, device_id, model_name,
                                     remote_fallback, last_heartbeat)
      VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, now())
      ON CONFLICT (worker_id, module) DO UPDATE SET
        endpoint_url   = EXCLUDED.endpoint_url,
        health_url     = EXCLUDED.health_url,
        is_local_gpu   = EXCLUDED.is_local_gpu,
        memory_used_mb = EXCLUDED.memory_used_mb,
        device_id      = EXCLUDED.device_id,
        model_name     = EXCLUDED.model_name,
        remote_fallback= EXCLUDED.remote_fallback,
        host_id        = COALESCE(EXCLUDED.host_id, worker_endpoints.host_id),
        last_heartbeat = now()
    `, [
      randomUUID(), workerId, hostId,
      ep.module, ep.endpointUrl, ep.healthUrl ?? null,
      ep.isLocalGpu,
      gpuMatch?.memoryUsedMb ?? null,
      gpuMatch?.deviceId ?? null,
      gpuMatch?.modelName ?? null,
      ep.remoteApiFallback ?? null,
    ]);
    upserted++;
  }

  const reported = localEndpoints.map(e => e.module);
  const del = await query<{ deleted: number }>(
    `WITH del AS (
       DELETE FROM worker_endpoints
       WHERE worker_id = $1 AND NOT (module = ANY($2::text[]))
       RETURNING 1
     ) SELECT count(*)::int AS deleted FROM del`,
    [workerId, reported.length ? reported : ["__none__"]],
  );
  const deleted = del.rows[0]?.deleted ?? 0;
  return { upserted, deleted };
}

export interface EndpointQuery {
  module?: string;
  hostId?: string;
  excludeWorkerId?: string;
  health?: "healthy" | "unhealthy" | "unknown" | "any";
  limit?: number;
}

export interface EndpointRow {
  id: string;
  worker_id: string;
  host_id: string | null;
  module: string;
  endpoint_url: string;
  health_url: string | null;
  is_local_gpu: boolean;
  memory_used_mb: number | null;
  device_id: number | null;
  model_name: string | null;
  remote_fallback: string | null;
  health_status: "healthy" | "unhealthy" | "unknown";
  last_checked: string | null;
  last_heartbeat: string;
}

export async function queryEndpoints(q: EndpointQuery): Promise<EndpointRow[]> {
  const conditions: string[] = [];
  const params: unknown[] = [];
  if (q.module) { params.push(q.module); conditions.push(`module = $${params.length}`); }
  if (q.hostId) { params.push(q.hostId); conditions.push(`host_id = $${params.length}`); }
  if (q.excludeWorkerId) { params.push(q.excludeWorkerId); conditions.push(`worker_id <> $${params.length}`); }
  if (q.health && q.health !== "any") {
    params.push(q.health); conditions.push(`health_status = $${params.length}`);
  }
  const limit = Math.min(Math.max(q.limit ?? 50, 1), 500);
  params.push(limit);
  const sql = `
    SELECT id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu,
           memory_used_mb, device_id, model_name, remote_fallback,
           health_status, last_checked, last_heartbeat
    FROM worker_endpoints
    ${conditions.length ? "WHERE " + conditions.join(" AND ") : ""}
    ORDER BY module, health_status, last_heartbeat DESC
    LIMIT $${params.length}
  `;
  const { rows } = await query<EndpointRow>(sql, params);
  return rows;
}
