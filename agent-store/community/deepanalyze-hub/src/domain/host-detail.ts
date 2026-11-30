// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/src/domain/host-detail.ts
// HostServerDetail 页面「已部署 DA 列表」+「本机端点」section 后端查询。
import { query } from "../store/pg.js";

export interface HostWorker {
  id: string;
  hostname: string;
  status: string;
  hostId: string | null;
  organizationId: string | null;
  assignedUserId: string | null;
  assignedUserName: string | null;
  imageTag: string | null;
  gpuDevice: number | null;
  lastHeartbeatAt: string | null;
}

export interface HostEndpoint {
  id: string;
  workerId: string;
  module: string;
  endpointUrl: string;
  healthUrl: string | null;
  isLocalGpu: boolean;
  memoryUsedMb: number | null;
  deviceId: number | null;
  modelName: string | null;
  healthStatus: "healthy" | "unhealthy" | "unknown";
  lastChecked: string | null;
  lastHeartbeat: string;
}

export async function getHostWorkers(hostId: string): Promise<HostWorker[]> {
  const { rows } = await query<HostWorker>(
    `
    SELECT
      w.id, w.hostname, w.status,
      w.host_id AS "hostId",
      w.organization_id AS "organizationId",
      w.assigned_user_id AS "assignedUserId",
      COALESCE(u.display_name, u.username) AS "assignedUserName",
      w.current_image_tag AS "imageTag",
      w.gpu_device AS "gpuDevice",
      w.last_heartbeat_at AS "lastHeartbeatAt"
    FROM workers w
    LEFT JOIN users u ON u.id = w.assigned_user_id
    WHERE w.host_id = $1
    ORDER BY w.hostname
  `,
    [hostId],
  );
  return rows;
}

export async function getHostEndpoints(hostId: string): Promise<HostEndpoint[]> {
  const { rows } = await query<HostEndpoint>(
    `
    SELECT
      id, worker_id AS "workerId", module,
      endpoint_url AS "endpointUrl", health_url AS "healthUrl",
      is_local_gpu AS "isLocalGpu",
      memory_used_mb AS "memoryUsedMb",
      device_id AS "deviceId",
      model_name AS "modelName",
      health_status AS "healthStatus",
      last_checked AS "lastChecked",
      last_heartbeat AS "lastHeartbeat"
    FROM worker_endpoints
    WHERE host_id = $1
    ORDER BY module, health_status
  `,
    [hostId],
  );
  return rows;
}
