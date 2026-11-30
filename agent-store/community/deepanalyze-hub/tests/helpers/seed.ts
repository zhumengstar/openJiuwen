// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/helpers/seed.ts
// Minimal test fixtures for worker-related integration tests.
import { randomUUID } from "node:crypto";
import { query } from "../../src/store/pg.js";

export interface SeedWorkerOptions {
  /** If provided, ensures a host_servers row exists and links workers.host_id. */
  hostId?: string;
  /** Override worker id (default: random UUID). */
  id?: string;
  /** Override hostname (default: derived from id). */
  hostname?: string;
  /** Override worker_token (default: random tok_<UUID>). Useful for tests that need to authenticate as this worker. */
  token?: string;
  /** Override workers.status (default: 'approved'). CHECK constraint allows
   * 'pending','approved','rejected','revoked','online','offline','draining','deactivated'. */
  status?: string;
  /** Link to an assigned user (workers.assigned_user_id). */
  assignedUserId?: string;
  /** Link to an organization (workers.organization_id). */
  organizationId?: string;
}

/**
 * Insert a workers row with the NOT NULL columns (id, hostname, status,
 * worker_token). When `hostId` is provided, ensures a matching host_servers
 * row exists (ON CONFLICT DO NOTHING) before linking it.
 *
 * Returns the worker id.
 */
export async function seedWorker(opts: SeedWorkerOptions = {}): Promise<string> {
  const workerId = opts.id ?? `wk_test_${randomUUID()}`;
  const hostname = opts.hostname ?? `test-${workerId.slice(0, 13)}`;

  if (opts.hostId) {
    await query(
      `INSERT INTO host_servers (id, hostname, ssh_target_host)
       VALUES ($1, $2, $2)
       ON CONFLICT (id) DO NOTHING`,
      [opts.hostId, `host-${opts.hostId}`],
    );
  }

  await query(
    `INSERT INTO workers (id, hostname, status, worker_token, host_id, assigned_user_id, organization_id)
     VALUES ($1, $2, $3, $4, $5, $6, $7)`,
    [
      workerId,
      hostname,
      opts.status ?? "approved",
      opts.token ?? `tok_${randomUUID()}`,
      opts.hostId ?? null,
      opts.assignedUserId ?? null,
      opts.organizationId ?? null,
    ],
  );

  return workerId;
}

/**
 * Remove a workers row by id. Cascades to worker_endpoints via FK
 * ON DELETE CASCADE (migration 041).
 */
export async function cleanupWorker(workerId: string): Promise<void> {
  await query(`DELETE FROM workers WHERE id = $1`, [workerId]);
}

// ---------------------------------------------------------------------------
// host_gpu_status helpers (migration 042)
// ---------------------------------------------------------------------------

export interface SeedHostGpuStatusEntry {
  deviceId: number;
  classified: "free" | "da" | "external";
  daWorkerId?: string | null;
  daModule?: string | null;
  model?: string | null;
  totalMemoryMb?: number | null;
}

/**
 * Seed host_gpu_status rows for a given host.
 * Caller must ensure the host_servers row already exists (e.g. via seedWorker
 * with hostId) and that any da_worker_id values reference existing workers.
 */
export async function seedHostGpuStatus(
  hostId: string,
  entries: SeedHostGpuStatusEntry[],
): Promise<void> {
  for (const e of entries) {
    await query(
      `INSERT INTO host_gpu_status
         (host_id, device_id, classified_as, da_worker_id, da_module, model, total_memory_mb)
       VALUES ($1, $2, $3, $4, $5, $6, $7)`,
      [
        hostId,
        e.deviceId,
        e.classified,
        e.daWorkerId ?? null,
        e.daModule ?? null,
        e.model ?? null,
        e.totalMemoryMb ?? null,
      ],
    );
  }
}

/**
 * Remove all host_gpu_status rows for a given host.
 */
export async function cleanupHostGpuStatus(hostId: string): Promise<void> {
  await query(`DELETE FROM host_gpu_status WHERE host_id = $1`, [hostId]);
}

// ---------------------------------------------------------------------------
// host_servers helpers (migration 027)
// ---------------------------------------------------------------------------

export interface SeedHostOptions {
  id: string;
  hostname?: string;
  lastProbeOk?: boolean;
}

/**
 * Insert a host_servers row with NOT NULL columns (id, hostname, ssh_target_host).
 * - status defaults to 'active' (per migration 027).
 * - last_probe_ok can be set via opts.
 */
export async function seedHost(opts: SeedHostOptions): Promise<void> {
  const hostname = opts.hostname ?? `host-${opts.id}`;
  await query(
    `INSERT INTO host_servers (id, hostname, ssh_target_host, last_probe_ok)
     VALUES ($1, $2, $2, $3)`,
    [opts.id, hostname, opts.lastProbeOk ?? null],
  );
}

/**
 * Remove a host_servers row by id. First clears child rows (host_gpu_status)
 * and nullifies any workers.host_id references to avoid FK violations.
 */
export async function cleanupHost(hostId: string): Promise<void> {
  await query(`DELETE FROM host_gpu_status WHERE host_id = $1`, [hostId]);
  await query(`UPDATE workers SET host_id = NULL WHERE host_id = $1`, [hostId]);
  await query(`DELETE FROM host_servers WHERE id = $1`, [hostId]);
}

// ---------------------------------------------------------------------------
// users helpers (migration 001)
// ---------------------------------------------------------------------------

export interface SeedUserOptions {
  userId: string;
  username?: string;
  assignedWorkerId?: string;
}

/**
 * Insert a users row with NOT NULL columns (id, username).
 * - role defaults to 'user', status defaults to 'active'.
 * - assigned_worker_id optionally links to an existing worker.
 */
export async function seedUser(opts: SeedUserOptions): Promise<void> {
  const username = opts.username ?? `user-${opts.userId}`;
  await query(
    `INSERT INTO users (id, username, role, status, assigned_worker_id)
     VALUES ($1, $2, 'user', 'active', $3)`,
    [opts.userId, username, opts.assignedWorkerId ?? null],
  );
}

/**
 * Remove a users row by id.
 */
export async function cleanupUser(userId: string): Promise<void> {
  await query(`DELETE FROM users WHERE id = $1`, [userId]);
}

// ---------------------------------------------------------------------------
// organizations helpers (migration 004)
// ---------------------------------------------------------------------------

export interface SeedOrgOptions {
  id: string;
  name?: string;
  code?: string;
  path: string; // REQUIRED — no sensible default
  level?: number;
  type?: string;
  parentId?: string;
}

/**
 * Insert an organizations row with NOT NULL columns (id, name, code, level,
 * path, type). Sensible defaults provided for all except `path` which is
 * required.
 */
export async function seedOrg(opts: SeedOrgOptions): Promise<void> {
  await query(
    `INSERT INTO organizations (id, name, code, description, parent_id, level, path, type, status)
     VALUES ($1, $2, $3, '', $4, $5, $6, $7, 'active')`,
    [
      opts.id,
      opts.name ?? `Org ${opts.id}`,
      opts.code ?? `code_${opts.id}`,
      opts.parentId ?? "root",
      opts.level ?? 1,
      opts.path,
      opts.type ?? "department",
    ],
  );
}

/**
 * Remove an organizations row by id.
 */
export async function cleanupOrg(orgId: string): Promise<void> {
  await query(`DELETE FROM organizations WHERE id = $1`, [orgId]);
}
