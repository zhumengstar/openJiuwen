// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

export interface GpuComputeApp {
  pid: number;
  gpu_uuid: string;
  used_memory_mb: number;
}

export interface DockerContainer {
  container_id: string;
  pid: number;
  worker_id: string | null;  // 从 label da-worker-id 取
  device_ids: number[];       // 从 HostConfig.DeviceRequests 解析
}

export interface GpuInfo {
  index: number;
  uuid: string;
  name: string;
  total_memory_mb: number;
  used_memory_mb: number;
}

export interface ClassifyInput {
  gpus: GpuInfo[];
  compute_apps: GpuComputeApp[];
  da_containers: DockerContainer[];
}

export interface ClassifiedDevice {
  device_id: number;
  gpu_uuid: string;
  model: string;
  total_memory_mb: number;
  used_memory_mb: number;
  classified_as: "free" | "da" | "external";
  da_worker_id: string | null;
  da_module: string | null;
  processes: Array<{ pid: number; cmd: string; mem_mb: number }>;
}

export interface ClassifyOutput {
  devices: ClassifiedDevice[];
}

export function classifyGpuDevices(input: ClassifyInput): ClassifyOutput {
  const { gpus, compute_apps, da_containers } = input;

  // 构建 pid → container 索引
  const pidToContainer = new Map<number, DockerContainer>();
  for (const c of da_containers) {
    pidToContainer.set(c.pid, c);
  }

  const devices: ClassifiedDevice[] = gpus.map((gpu) => {
    // 该 GPU 上的所有进程
    const appsOnGpu = compute_apps.filter((a) => a.gpu_uuid === gpu.uuid);
    const processes = appsOnGpu.map((a) => {
      const container = pidToContainer.get(a.pid);
      return {
        pid: a.pid,
        cmd: container ? `da-worker-${container.container_id.slice(0, 8)}` : `pid-${a.pid}`,
        mem_mb: a.used_memory_mb,
      };
    });

    if (processes.length === 0) {
      return {
        device_id: gpu.index,
        gpu_uuid: gpu.uuid,
        model: gpu.name,
        total_memory_mb: gpu.total_memory_mb,
        used_memory_mb: gpu.used_memory_mb,
        classified_as: "free" as const,
        da_worker_id: null,
        da_module: null,
        processes: [],
      };
    }

    // 找第一个属于 DA 容器的进程
    const firstDa = appsOnGpu.find((a) => pidToContainer.has(a.pid));
    const daContainer = firstDa ? pidToContainer.get(firstDa.pid)! : null;

    if (daContainer) {
      return {
        device_id: gpu.index,
        gpu_uuid: gpu.uuid,
        model: gpu.name,
        total_memory_mb: gpu.total_memory_mb,
        used_memory_mb: gpu.used_memory_mb,
        classified_as: "da" as const,
        da_worker_id: daContainer.worker_id,
        da_module: null,  // 由心跳写入，分类算法不负责
        processes,
      };
    }

    // 有进程但都不属于 DA → external
    return {
      device_id: gpu.index,
      gpu_uuid: gpu.uuid,
      model: gpu.name,
      total_memory_mb: gpu.total_memory_mb,
      used_memory_mb: gpu.used_memory_mb,
      classified_as: "external" as const,
      da_worker_id: null,
      da_module: null,
      processes,
    };
  });

  return { devices };
}
