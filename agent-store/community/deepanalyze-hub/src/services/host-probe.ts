// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - Probe Agent (P1)
// 扫描 host_server 上的 GPU/CPU/MEM/Disk，写入 host_gpu_status + snapshots
// =============================================================================

import type { SshExecutor, SshExecResult } from "../domain/ssh-executor.js";
import { connectRealSsh } from "../domain/ssh-executor.js";
import { decryptSshKey } from "../domain/worker-ssh.js";
import { LocalSpawnExecutor } from "../domain/local-spawn-executor.js";
import { HostServerRepo } from "../domain/host-server.js";
import { classifyGpuDevices } from "./classify-gpu.js";
import type { GpuInfo, GpuComputeApp, DockerContainer, ClassifiedDevice } from "./classify-gpu.js";
import { HUB_CONFIG } from "../core/config.js";
import { getPool } from "../store/pg.js";

// ─── DI ──────────────────────────────────────────────────────────────────────

export interface ProbeDeps {
  /** 自定义 query 函数（测试用），不传则用 getPool().query */
  query?: <T extends Record<string, unknown> = Record<string, unknown>>(
    text: string, params?: unknown[]) => Promise<{ rows: T[] }>;
  /** 提供 container_id → worker_id 映射，从 docker label 解析时使用 */
  dockerLabelWorkerId?: Map<string, string>;
}

export interface ProbeResult {
  ok: boolean;
  devices: ClassifiedDevice[];
  cpu_cores: number | null;
  mem_total_mb: number | null;
  mem_used_mb: number | null;
  disk_total_gb: number | null;
  disk_used_gb: number | null;
}

// ─── Parsers ─────────────────────────────────────────────────────────────────

/**
 * 解析 `nvidia-smi --query-gpu=index,uuid,name,memory.total,memory.used --format=csv,noheader` 输出。
 * 注意：--format=csv,noheader 不带 " MiB" 后缀，但为了兼容手动测试输出也带 MiB 的情况，做 replace。
 */
export function parseNvidiaSmiGpus(csv: string): GpuInfo[] {
  const lines = csv.trim().split("\n");  // no header with --format=csv,noheader
  return lines.filter(Boolean).map((line) => {
    const [index, uuid, name, total, used] = line.split(",").map((s) => s.trim().replace(/ MiB$/, ""));
    return {
      index: parseInt(index, 10),
      uuid, name,
      total_memory_mb: parseInt(total, 10),
      used_memory_mb: parseInt(used, 10),
    };
  });
}

/**
 * 解析 `nvidia-smi --query-compute-apps=pid,gpu_uuid,used_memory --format=csv,noheader` 输出。
 */
export function parseNvidiaSmiApps(csv: string): GpuComputeApp[] {
  const lines = csv.trim().split("\n");  // no header with --format=csv,noheader
  return lines.filter(Boolean).map((line) => {
    const [pid, gpu_uuid, mem] = line.split(",").map((s) => s.trim().replace(/ MiB$/, ""));
    return {
      gpu_uuid, pid: parseInt(pid, 10),
      used_memory_mb: parseInt(mem, 10),
    };
  });
}

/**
 * 解析 `docker inspect ... --format '{{.Id}}|{{.State.Pid}}|{{json .HostConfig.DeviceRequests}}'` 输出。
 */
export function parseDockerInspect(out: string, workerIdMap?: Map<string, string>): DockerContainer[] {
  return out.trim().split("\n").filter(Boolean).map((line) => {
    const [container_id, pidStr, deviceReqsJson] = line.split("|");
    const pid = parseInt(pidStr, 10);
    let device_ids: number[] = [];
    try {
      const requests = JSON.parse(deviceReqsJson || "[]") as Array<{ DeviceIDs?: string[] }>;
      device_ids = requests.flatMap((request) =>
        (request.DeviceIDs ?? []).map((deviceId) => parseInt(deviceId, 10)),
      );
    } catch { /* 空 */ }
    return {
      container_id,
      pid,
      worker_id: workerIdMap?.get(container_id) ?? null,
      device_ids,
    };
  });
}

// ─── probeHost ───────────────────────────────────────────────────────────────

async function execCmd(ssh: SshExecutor, cmd: string): Promise<SshExecResult | null> {
  try {
    return await ssh.exec(cmd);
  } catch {
    return null;
  }
}

/**
 * 对单台主机执行 7 条命令扫描，返回 ProbeResult。
 * 不负责 SSH 连接生命周期（由调用方 close）。
 */
export async function probeHost(
  hostId: string,
  ssh: SshExecutor,
  deps: ProbeDeps = {},
): Promise<ProbeResult> {
  void hostId;  // 仅用于日志，目前未消费
  void deps;    // dockerLabelWorkerId 在 parseDockerInspect 时使用
  const timeout = HUB_CONFIG.probe.cmdTimeoutMs;
  void timeout; // SshExecutor.exec 接口不接受 timeout；LocalSpawnExecutor.exec 接受但接口未声明

  // 1. SSH 通断
  const echo = await execCmd(ssh, "echo ok");
  if (!echo || echo.exitCode !== 0) {
    return { ok: false, devices: [], cpu_cores: null, mem_total_mb: null, mem_used_mb: null, disk_total_gb: null, disk_used_gb: null };
  }

  // 2. GPU 总览
  const gpuOut = await execCmd(ssh, "nvidia-smi --query-gpu=index,uuid,name,memory.total,memory.used --format=csv,noheader");
  const gpus: GpuInfo[] = gpuOut && gpuOut.exitCode === 0 ? parseNvidiaSmiGpus(gpuOut.stdout) : [];

  // 3. GPU 进程
  const appsOut = await execCmd(ssh, "nvidia-smi --query-compute-apps=pid,gpu_uuid,used_memory --format=csv,noheader");
  const apps: GpuComputeApp[] = appsOut && appsOut.exitCode === 0 ? parseNvidiaSmiApps(appsOut.stdout) : [];

  // 4. DA 容器（用 label 过滤）
  const psOut = await execCmd(ssh, `docker ps --filter label=da-managed=true --format '{{.ID}}'`);
  const containerIds = psOut && psOut.exitCode === 0 ? psOut.stdout.trim().split("\n").filter(Boolean) : [];

  let containers: DockerContainer[] = [];
  if (containerIds.length > 0) {
    const inspectOut = await execCmd(
      ssh,
      `docker inspect ${containerIds.join(" ")} --format '{{.Id}}|{{.State.Pid}}|{{json .HostConfig.DeviceRequests}}'`,
    );
    if (inspectOut && inspectOut.exitCode === 0) {
      containers = parseDockerInspect(inspectOut.stdout, deps.dockerLabelWorkerId);
    }
  }

  // 5. 三态分类
  const { devices } = classifyGpuDevices({ gpus, compute_apps: apps, da_containers: containers });

  // 6. CPU/MEM/磁盘
  const freeOut = await execCmd(ssh, "free -m | awk '/Mem:/ {print $2,$3}'");
  let mem_total_mb: number | null = null;
  let mem_used_mb: number | null = null;
  if (freeOut && freeOut.exitCode === 0) {
    const [t, u] = freeOut.stdout.trim().split(/\s+/);
    mem_total_mb = parseInt(t, 10);
    mem_used_mb = parseInt(u, 10);
  }

  const dfOut = await execCmd(ssh, "df -BG / | awk 'NR==2 {print $2,$3}'");
  let disk_total_gb: number | null = null;
  let disk_used_gb: number | null = null;
  if (dfOut && dfOut.exitCode === 0) {
    const [t, u] = dfOut.stdout.trim().split(/\s+/);
    disk_total_gb = parseInt(t.replace("G", ""), 10);
    disk_used_gb = parseInt(u.replace("G", ""), 10);
  }

  const nprocOut = await execCmd(ssh, "nproc");
  const cpu_cores = nprocOut && nprocOut.exitCode === 0 ? parseInt(nprocOut.stdout.trim(), 10) : null;

  return {
    ok: true,
    devices,
    cpu_cores,
    mem_total_mb, mem_used_mb,
    disk_total_gb, disk_used_gb,
  };
}

// ─── persistProbe ────────────────────────────────────────────────────────────

/** 把 ProbeResult 写入 host_gpu_status + host_probe_snapshots + host_servers */
export async function persistProbe(hostId: string, result: ProbeResult, deps: ProbeDeps = {}): Promise<void> {
  // 使用顶层 import 的 getPool（避免 brief 中的 lazy import 反模式）
  const q = deps.query ?? ((text: string, params?: unknown[]) => getPool().query(text, params));

  if (!result.ok) {
    await q(`UPDATE host_servers SET last_probe_at=now(), last_probe_ok=false WHERE id=$1`, [hostId]);
    await q(`DELETE FROM host_gpu_status WHERE host_id=$1`, [hostId]);
    return;
  }

  // 写 host_gpu_status（DELETE + INSERT 全量刷新）
  await q(`DELETE FROM host_gpu_status WHERE host_id=$1`, [hostId]);
  for (const d of result.devices) {
    await q(`
      INSERT INTO host_gpu_status (
        host_id, device_id, gpu_uuid, model,
        total_memory_mb, used_memory_mb, classified_as,
        da_worker_id, da_module, processes, last_seen
      ) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10::jsonb,now())
    `, [
      hostId, d.device_id, d.gpu_uuid, d.model,
      d.total_memory_mb, d.used_memory_mb, d.classified_as,
      d.da_worker_id, d.da_module,
      JSON.stringify(d.processes),
    ]);
  }

  // 写 host_probe_snapshots
  await q(`
    INSERT INTO host_probe_snapshots (host_id, ok, payload, cpu_cores, mem_total_mb, mem_used_mb, disk_total_gb, disk_used_gb)
    VALUES ($1, $2, $3::jsonb, $4, $5, $6, $7, $8)
  `, [
    hostId, true, JSON.stringify({ device_count: result.devices.length }),
    result.cpu_cores, result.mem_total_mb, result.mem_used_mb,
    result.disk_total_gb, result.disk_used_gb,
  ]);

  // 更新 host_servers
  await q(`UPDATE host_servers SET last_probe_at=now(), last_probe_ok=true WHERE id=$1`, [hostId]);
}

// ─── probeAllHosts ───────────────────────────────────────────────────────────

/**
 * 并发扫描所有 active host_server。
 * loopback host 走 LocalSpawnExecutor（不 SSH 到自己），
 * 其他 host 走 connectRealSsh（用 host_server 上存的 SSH 凭据）。
 * 失败用 Promise.allSettled 隔离——单台失败不影响其他。
 */
export async function probeAllHosts(deps: ProbeDeps = {}): Promise<void> {
  const repo = new HostServerRepo(() => getPool());
  const hosts = await repo.list({ status: "active" });
  await Promise.allSettled(hosts.map(async (h) => {
    let ssh: SshExecutor;
    if (h.labels?.loopback === true) {
      ssh = new LocalSpawnExecutor();
    } else {
      // 用 host_server 的 SSH 凭据直接连接（不走 worker）
      if (!h.ssh_key_encrypted) {
        console.warn(`[probe] host ${h.hostname} has no SSH key, skipping`);
        return;
      }
      const privateKey = await decryptSshKey(h.ssh_key_encrypted);
      ssh = await connectRealSsh({
        host: h.ssh_target_host, port: h.ssh_target_port,
        username: h.ssh_user, privateKey,
      });
    }
    try {
      const result = await probeHost(h.id, ssh, deps);
      await persistProbe(h.id, result, deps);
    } finally {
      ssh.close();
    }
  }));
}
