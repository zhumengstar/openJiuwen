// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - Cross-Host Scheduling
// =============================================================================
// POST /workers/deploy 传 host_server_id="auto" 时，按剩余容量在所有 eligible
// 物理机中选一台。排序信号（权重从高到低）：
//   1. 空闲 GPU 卡数（host_gpu_status classified_as='free'；从未探测过的主机
//      退化为静态 gpu_count —— 已探测但 0 空闲就是 0，不退化）
//   2. 空闲端口块数（port range 内未被 active worker 占用的块）
//   3. 内存可用比例（最近一次成功探测快照）
//   4. created_at 升序（稳定 tie-break）
//
// 排除条件（不参与排序）：
//   - status != 'active' 或无 SSH key（与 resolveHostServerSsh 的资格判定一致）
//   - last_probe_ok = false（探测失败，主机大概率不可达）
//   - 端口块耗尽（部署必然 409）
//
// 路由层按排序逐台尝试 allocatePortBlock，进一步消除并发部署下的分配竞态。
// =============================================================================

import { query } from "../store/pg.js";

export interface HostCandidate {
  hostId: string;
  hostname: string;
  /** 空闲 GPU 卡数（探测数据优先，未探测退化为静态 gpu_count）。 */
  freeGpus: number;
  /** 端口范围内未被 active worker 占用的块数。 */
  freePortBlocks: number;
  /** 最近成功探测的内存可用比例 0~1；无快照为 null。 */
  memAvailRatio: number | null;
  /** 综合得分，越高越优先。 */
  score: number;
}

export interface ExcludedHost {
  hostId: string;
  reason: string;
}

export interface HostRanking {
  /** 按优先级降序排列的候选主机。 */
  candidates: HostCandidate[];
  /** 被排除的主机及原因（用于错误信息与诊断）。 */
  excluded: ExcludedHost[];
}

/**
 * 列出并排序所有可部署的物理机。
 * 纯读操作 —— 端口块的真正分配仍由路由层 allocatePortBlock 完成。
 */
export async function rankEligibleHosts(): Promise<HostRanking> {
  // 候选池：active + 有 SSH key（与 resolveHostServerSsh 的资格判定一致）。
  // created_at 升序保证排序稳定。
  const { rows: hosts } = await query<{
    id: string;
    hostname: string;
    gpu_count: number;
    port_range_start: number;
    port_range_end: number;
    port_block_size: number;
    last_probe_ok: boolean | null;
  }>(
    `SELECT id, hostname, gpu_count, port_range_start, port_range_end,
            port_block_size, last_probe_ok
       FROM host_servers
      WHERE status = 'active' AND ssh_key_encrypted IS NOT NULL
      ORDER BY created_at ASC`,
  );

  if (hosts.length === 0) {
    return { candidates: [], excluded: [] };
  }
  const hostIds = hosts.map((h) => h.id);

  // GPU 卡状态：区分"从未探测"（无行）与"已探测 0 空闲"（有行 0 free）。
  const [{ rows: gpuTotal }, { rows: gpuFree }] = await Promise.all([
    query<{ host_id: string; n: number }>(
      `SELECT host_id, COUNT(*)::int AS n FROM host_gpu_status
        WHERE host_id = ANY($1::text[]) GROUP BY host_id`,
      [hostIds],
    ),
    query<{ host_id: string; n: number }>(
      `SELECT host_id, COUNT(*)::int AS n FROM host_gpu_status
        WHERE host_id = ANY($1::text[]) AND classified_as = 'free'
        GROUP BY host_id`,
      [hostIds],
    ),
  ]);
  const gpuTotalMap = new Map(gpuTotal.map((r) => [r.host_id, r.n]));
  const gpuFreeMap = new Map(gpuFree.map((r) => [r.host_id, r.n]));

  // 端口块占用：每个 active worker 占一个块（host_port = 块起始端口）。
  const { rows: occupied } = await query<{ host_id: string; n: number }>(
    `SELECT host_id, COUNT(DISTINCT host_port)::int AS n FROM workers
      WHERE host_id = ANY($1::text[]) AND host_port IS NOT NULL
        AND status NOT IN ('deactivated', 'decommissioned')
      GROUP BY host_id`,
    [hostIds],
  );
  const occupiedMap = new Map(occupied.map((r) => [r.host_id, r.n]));

  // 最近一次成功探测的内存快照（DISTINCT ON 取每主机最新一条）。
  const { rows: memRows } = await query<{
    host_id: string;
    mem_total_mb: number | null;
    mem_used_mb: number | null;
  }>(
    `SELECT DISTINCT ON (host_id) host_id, mem_total_mb, mem_used_mb
       FROM host_probe_snapshots
      WHERE host_id = ANY($1::text[]) AND ok = true
      ORDER BY host_id, probed_at DESC`,
    [hostIds],
  );
  const memMap = new Map(memRows.map((r) => [r.host_id, r]));

  const candidates: HostCandidate[] = [];
  const excluded: ExcludedHost[] = [];

  for (const h of hosts) {
    if (h.last_probe_ok === false) {
      excluded.push({ hostId: h.id, reason: "last probe failed" });
      continue;
    }
    const totalBlocks = Math.max(
      0,
      Math.floor((h.port_range_end - h.port_range_start + 1) / Math.max(1, h.port_block_size)),
    );
    const freePortBlocks = totalBlocks - (occupiedMap.get(h.id) ?? 0);
    if (freePortBlocks <= 0) {
      excluded.push({ hostId: h.id, reason: "port blocks exhausted" });
      continue;
    }

    const freeGpus = gpuTotalMap.has(h.id)
      ? (gpuFreeMap.get(h.id) ?? 0)
      : (h.gpu_count ?? 0);

    const mem = memMap.get(h.id);
    const memAvailRatio =
      mem && mem.mem_total_mb && mem.mem_total_mb > 0
        ? Math.max(0, Math.min(1, 1 - mem.mem_used_mb! / mem.mem_total_mb))
        : null;

    candidates.push({
      hostId: h.id,
      hostname: h.hostname,
      freeGpus,
      freePortBlocks,
      memAvailRatio,
      score: freeGpus * 10000 + freePortBlocks * 100 + (memAvailRatio ?? 0) * 10,
    });
  }

  candidates.sort((a, b) => b.score - a.score);
  return { candidates, excluded };
}
