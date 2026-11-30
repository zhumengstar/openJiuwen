// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

export type GpuTier = 'none' | 'low' | 'high';

export interface GpuInfo {
  tier: GpuTier;
  hasNvidia: boolean;
  hasAscend: boolean;
  vramMB: number;   // NVIDIA VRAM in MB (0 if no NVIDIA)
  hbmMB: number;    // Ascend HBM in MB (0 if no Ascend)
  deviceName?: string;  // primary accelerator name
  npuName?: string;     // Ascend NPU name (e.g., "910B3")
  cudaVersion?: string;
}

const HIGH_TIER_VRAM_MB = 8192; // 8 GB threshold

export function classifyGpuTier(
  vramMB: number,
  hasNvidia: boolean,
  hbmMB: number = 0,
  hasAscend: boolean = false,
): GpuTier {
  if (hasNvidia && vramMB > 0) {
    return vramMB >= HIGH_TIER_VRAM_MB ? 'high' : 'low';
  }
  if (hasAscend && hbmMB > 0) {
    return hbmMB >= HIGH_TIER_VRAM_MB ? 'high' : 'low';
  }
  return 'none';
}

export function parseNvidiaSmi(output: string): {
  deviceName: string;
  vramMB: number;
  cudaVersion: string;
} | null {
  // Expected format: "NVIDIA GeForce RTX 4090, 24576 MiB, 12.4\n"
  const match = output.match(/^(.+?),\s*(\d+)\s*MiB,\s*([\d.]+)/);
  if (!match) { return null; }
  return {
    deviceName: match[1].trim(),
    vramMB: parseInt(match[2], 10),
    cudaVersion: match[3].trim(),
  };
}

export function parseNpuSmi(output: string): {
  npuName: string;
  hbmMB: number;
} | null {
  // npu-smi info output is a table. Each NPU occupies two rows:
  //   | 0     910B3               | OK            | ... |
  //   | 0                         | 0000:C1:00.0  | ... | 3408 / 65536         |
  // The NPU name (e.g., "910B3") is in the first row; the HBM total (MB)
  // is the second "used / total" value in the chip row's HBM-Usage column.
  const lines = output.split('\n');
  let npuName: string | undefined;
  let hbmMB = 0;
  for (const line of lines) {
    if (!npuName) {
      // NPU name row: "| <id>     <name>               | <health> | ..."
      // Name is alphanumeric (e.g., "910B3", "910A"), not a bus-id (no colons)
      // and not a bare chip id (not all digits).
      const nameMatch = line.match(/^\|\s*\d+\s+([A-Za-z0-9][A-Za-z0-9\-]*)\s+\|/);
      if (nameMatch && !/^\d+$/.test(nameMatch[1])) {
        npuName = nameMatch[1];
      }
    }
    // HBM-Usage is the last "used / total" pattern on the chip row.
    const hbmMatch = line.match(/.*(\d+)\s*\/\s*(\d+)\s*\|?\s*$/);
    if (hbmMatch) {
      hbmMB = parseInt(hbmMatch[2], 10);
    }
    if (npuName && hbmMB > 0) { break; }
  }
  if (!npuName || hbmMB === 0) { return null; }
  return { npuName, hbmMB };
}

export async function detectGpu(): Promise<GpuInfo> {
  // Try NVIDIA first.
  try {
    const { stdout } = await execFileAsync(
      'nvidia-smi',
      ['--query-gpu=name,memory.total,driver_version', '--format=csv,noheader,nounits'],
      { timeout: 5000 },
    );
    const parsed = parseNvidiaSmi(stdout);
    if (parsed) {
      return {
        tier: classifyGpuTier(parsed.vramMB, true),
        hasNvidia: true,
        hasAscend: false,
        vramMB: parsed.vramMB,
        hbmMB: 0,
        deviceName: parsed.deviceName,
        cudaVersion: parsed.cudaVersion,
      };
    }
  } catch {
    // nvidia-smi not available or failed; fall through to NPU detection.
  }

  // Try Ascend NPU.
  try {
    const { stdout } = await execFileAsync('npu-smi', ['info'], { timeout: 5000 });
    const parsed = parseNpuSmi(stdout);
    if (parsed) {
      return {
        tier: classifyGpuTier(0, false, parsed.hbmMB, true),
        hasNvidia: false,
        hasAscend: true,
        vramMB: 0,
        hbmMB: parsed.hbmMB,
        deviceName: parsed.npuName,
        npuName: parsed.npuName,
      };
    }
  } catch {
    // npu-smi not available or failed; fall through to none.
  }

  return {
    tier: 'none',
    hasNvidia: false,
    hasAscend: false,
    vramMB: 0,
    hbmMB: 0,
  };
}
