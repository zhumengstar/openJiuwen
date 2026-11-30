// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect } from "bun:test";
import { classifyGpuDevices } from "../../src/services/classify-gpu";
import type { ClassifyInput } from "../../src/services/classify-gpu";

describe("classifyGpuDevices", () => {
  test("空 GPU + 空 compute_apps → 空数组", () => {
    const out = classifyGpuDevices({ gpus: [], compute_apps: [], da_containers: [] });
    expect(out.devices).toEqual([]);
  });

  test("GPU 上无任何进程 → free", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 0 },
      ],
      compute_apps: [],
      da_containers: [],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("free");
    expect(out.devices[0].da_worker_id).toBeNull();
  });

  test("GPU 上进程属于 DA 容器 → da", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 2048 },
      ],
      compute_apps: [
        { pid: 12345, gpu_uuid: "GPU-aa", used_memory_mb: 2048 },
      ],
      da_containers: [
        { container_id: "abc", pid: 12345, worker_id: "wkr_1", device_ids: [0] },
      ],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("da");
    expect(out.devices[0].da_worker_id).toBe("wkr_1");
    expect(out.devices[0].processes).toHaveLength(1);
    expect(out.devices[0].processes[0].pid).toBe(12345);
  });

  test("GPU 上进程不属于任何 DA 容器 → external", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 36000 },
      ],
      compute_apps: [
        { pid: 99999, gpu_uuid: "GPU-aa", used_memory_mb: 36000 },
      ],
      da_containers: [],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("external");
    expect(out.devices[0].da_worker_id).toBeNull();
    expect(out.devices[0].processes[0].pid).toBe(99999);
  });

  test("同卡多 DA 模块（单卡复用）→ da + 主 worker_id 取第一个匹配", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 6144 },
      ],
      compute_apps: [
        { pid: 100, gpu_uuid: "GPU-aa", used_memory_mb: 2048 },
        { pid: 200, gpu_uuid: "GPU-aa", used_memory_mb: 4096 },
      ],
      da_containers: [
        { container_id: "c1", pid: 100, worker_id: "wkr_A", device_ids: [0] },
        { container_id: "c2", pid: 200, worker_id: "wkr_B", device_ids: [0] },
      ],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("da");
    expect(out.devices[0].da_worker_id).toBe("wkr_A");  // 第一个匹配
    expect(out.devices[0].processes).toHaveLength(2);
  });

  test("混合：device 0 free / device 1 da / device 2 external", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-0", name: "A100", total_memory_mb: 40960, used_memory_mb: 0 },
        { index: 1, uuid: "GPU-1", name: "A100", total_memory_mb: 40960, used_memory_mb: 2048 },
        { index: 2, uuid: "GPU-2", name: "A100", total_memory_mb: 40960, used_memory_mb: 30000 },
      ],
      compute_apps: [
        { pid: 50, gpu_uuid: "GPU-1", used_memory_mb: 2048 },
        { pid: 60, gpu_uuid: "GPU-2", used_memory_mb: 30000 },
      ],
      da_containers: [
        { container_id: "c1", pid: 50, worker_id: "wkr_X", device_ids: [1] },
      ],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices.map((d) => d.classified_as)).toEqual(["free", "da", "external"]);
  });
});
