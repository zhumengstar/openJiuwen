// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Worker allocation views for the Dashboard.
 *
 * Groups workers by user, organization, or host — including empty groups
 * (groups that have zero workers). Non-super-admin callers are scoped to
 * their own org subtree.
 */

import { query } from "../store/pg.js";
import { getOrgPath } from "./organization.js";

export interface AllocationWorker {
  id: string;
  hostname: string;
  status: string;
  hostId: string | null;
  orgId: string | null;
  assignedUserId: string | null;
  assignedUserName: string | null;
  gpuDevice: number | null;
  imageTag: string | null;
}

export interface AllocationGroup {
  key: string;
  label: string;
  workerCount: number;
  workers: AllocationWorker[];
}

type GroupBy = "user" | "org" | "host";

interface WorkerRow {
  id: string;
  hostname: string;
  status: string;
  hostId: string | null;
  orgId: string | null;
  assignedUserId: string | null;
  assignedUserName: string | null;
  gpuDevice: number | null;
  imageTag: string | null;
}

interface GroupRow {
  id: string;
  label: string;
}

/**
 * Get grouped worker allocations.
 *
 * Uses a two-stage approach:
 *   1. Determine scoped org ids (for non-superadmin).
 *   2. Query scoped workers.
 *   3. Query groups (users / orgs / hosts) and merge workers in memory.
 */
export async function getWorkerAllocations(
  groupBy: GroupBy,
  scope: { userOrgId: string | null; isSuperAdmin: boolean },
): Promise<AllocationGroup[]> {
  // ── Stage 1: determine scoped org ids ──────────────────────────────
  let scopedOrgIds: string[] | null = null; // null = no filter
  if (!scope.isSuperAdmin && scope.userOrgId) {
    const userPath = await getOrgPath(scope.userOrgId);
    if (userPath) {
      const { rows } = await query<{ id: string }>(
        `SELECT id FROM organizations WHERE id = $1 OR path LIKE $2`,
        [scope.userOrgId, userPath + "/%"],
      );
      scopedOrgIds = rows.map((r) => r.id);
    } else {
      // User has orgId but org doesn't exist — nothing visible
      scopedOrgIds = [];
    }
  }

  // ── Stage 2: query scoped workers ──────────────────────────────────
  let workerRows: WorkerRow[] = [];

  if (scopedOrgIds === null || scopedOrgIds.length > 0) {
    const workerParams: unknown[] = [];
    let orgWhere = "";
    if (scopedOrgIds !== null && scopedOrgIds.length > 0) {
      workerParams.push(scopedOrgIds);
      orgWhere = `WHERE w.organization_id = ANY($1::text[])`;
    }

    const { rows } = await query<WorkerRow>(
      `SELECT
         w.id, w.hostname, w.status,
         w.host_id AS "hostId",
         w.organization_id AS "orgId",
         w.assigned_user_id AS "assignedUserId",
         COALESCE(u.display_name, u.username) AS "assignedUserName",
         w.gpu_device AS "gpuDevice",
         w.current_image_tag AS "imageTag"
       FROM workers w
       LEFT JOIN users u ON u.id = w.assigned_user_id
       ${orgWhere}`,
      workerParams,
    );
    workerRows = rows;
  }

  // ── Stage 3: query groups and merge ────────────────────────────────
  let groupRows: GroupRow[] = [];

  if (groupBy === "user") {
    // All active (non-deleted) users
    const { rows } = await query<GroupRow>(
      `SELECT id, COALESCE(display_name, username) AS label
       FROM users
       WHERE status != 'deleted'
       ORDER BY label ASC`,
    );
    groupRows = rows;
  } else if (groupBy === "org") {
    // All orgs (optionally scoped)
    if (scopedOrgIds !== null && scopedOrgIds.length === 0) {
      groupRows = [];
    } else if (scopedOrgIds !== null) {
      const { rows } = await query<GroupRow>(
        `SELECT id, COALESCE(path, id) AS label
         FROM organizations
         WHERE id = ANY($1::text[])
         ORDER BY label ASC`,
        [scopedOrgIds],
      );
      groupRows = rows;
    } else {
      const { rows } = await query<GroupRow>(
        `SELECT id, COALESCE(path, id) AS label
         FROM organizations
         ORDER BY label ASC`,
      );
      groupRows = rows;
    }
  } else {
    // group_by=host — all host_servers (global, no scope filter)
    const { rows } = await query<GroupRow>(
      `SELECT id, COALESCE(hostname, id) AS label
       FROM host_servers
       ORDER BY label ASC`,
    );
    groupRows = rows;
  }

  // ── Merge: attach workers to their groups ──────────────────────────
  const workerMap = new Map<string, WorkerRow[]>();
  for (const w of workerRows) {
    const groupKey =
      groupBy === "user"
        ? w.assignedUserId
        : groupBy === "org"
          ? w.orgId
          : w.hostId;

    if (groupKey === null) continue; // unassigned workers are not shown

    if (!workerMap.has(groupKey)) {
      workerMap.set(groupKey, []);
    }
    workerMap.get(groupKey)!.push(w);
  }

  const groups: AllocationGroup[] = groupRows.map((g) => {
    const ws = workerMap.get(g.id) ?? [];
    return {
      key: g.id,
      label: g.label,
      workerCount: ws.length,
      workers: ws.map((w) => ({
        id: w.id,
        hostname: w.hostname,
        status: w.status,
        hostId: w.hostId,
        orgId: w.orgId,
        assignedUserId: w.assignedUserId,
        assignedUserName: w.assignedUserName,
        gpuDevice: w.gpuDevice,
        imageTag: w.imageTag,
      })),
    };
  });

  return groups;
}
