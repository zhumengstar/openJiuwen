// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// src/domain/worker-gpu-merge.ts
//
// applyHeartbeatGpuUsage: heartbeat supplements host_gpu_status.da_module
// while respecting Probe as the source of truth (spec §6.3.5).
// Conflicts (external classification / owned by another worker) are
// logged as warnings and returned — never thrown.
import { query } from "../store/pg.js";
import type { GpuUsageEntry } from "./worker-heartbeat.js";

export interface GpuConflict {
  deviceId: number;
  reason: "owned_by_other_worker" | "not_classified_as_da";
}

export async function applyHeartbeatGpuUsage(
  workerId: string,
  hostId: string,
  gpuUsage: GpuUsageEntry[],
): Promise<{ updated: number; conflicts: GpuConflict[] }> {
  let updated = 0;
  const conflicts: GpuConflict[] = [];

  for (const g of gpuUsage) {
    // Single UPDATE: only when this device is classified 'da' AND the worker
    // matches (NULL is allowed for first-time fill via COALESCE).
    const result = await query<{ owner: string | null }>(`
      UPDATE host_gpu_status
      SET da_module = $1,
          da_worker_id = COALESCE(da_worker_id, $2)
      WHERE host_id = $3 AND device_id = $4 AND classified_as = 'da'
        AND (da_worker_id IS NULL OR da_worker_id = $2)
      RETURNING da_worker_id AS owner
    `, [g.module, workerId, hostId, g.deviceId]);

    if (result.rows.length > 0) {
      updated++;
      continue;
    }
    // No match: determine whether it's "owned by another worker" or "not classified as da"
    const probe = await query<{ classified: string; owner: string | null }>(
      `SELECT classified_as AS classified, da_worker_id AS owner
       FROM host_gpu_status WHERE host_id = $1 AND device_id = $2`,
      [hostId, g.deviceId],
    );
    if (probe.rows.length === 0 || probe.rows[0].classified !== "da") {
      conflicts.push({ deviceId: g.deviceId, reason: "not_classified_as_da" });
    } else if (probe.rows[0].owner && probe.rows[0].owner !== workerId) {
      conflicts.push({ deviceId: g.deviceId, reason: "owned_by_other_worker" });
    } else {
      // Should not happen (UPDATE should have matched); record conflict as a safeguard
      conflicts.push({ deviceId: g.deviceId, reason: "not_classified_as_da" });
    }
  }

  if (conflicts.length > 0) {
    console.warn(
      `[gpu-merge] worker ${workerId} host ${hostId} conflicts: ` +
      JSON.stringify(conflicts),
    );
  }

  return { updated, conflicts };
}
