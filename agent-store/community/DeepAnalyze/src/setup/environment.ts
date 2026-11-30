// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// src/setup/environment.ts
// =============================================================================

import { existsSync, readdirSync } from "node:fs";
import { execSync } from "node:child_process";
import { homedir, cpus, totalmem, freemem } from "node:os";
import { join } from "node:path";
import { getModelsDir } from "../services/model-manifest.js";

export interface EnvironmentReport {
  cpu: { cores: number };
  memory: { totalGb: number; freeGb: number };
  disk: { availableGb: number };
  gpu: { available: boolean; name?: string; vramMb?: number; vendor?: 'nvidia' | 'ascend' | 'none' };
  network: {
    huggingFace: boolean;
    hfMirror: boolean;
    hubUrl?: boolean;
    enterpriseRepo?: boolean;
  };
  existingModels: string[];
  hfCacheHits: string[];
}

export async function detectEnvironment(): Promise<EnvironmentReport> {
  return {
    cpu: detectCpu(),
    memory: detectMemory(),
    disk: detectDisk(),
    gpu: detectGpu(),
    network: await detectNetwork(),
    existingModels: detectExistingModels(),
    hfCacheHits: detectHfCache(),
  };
}

function detectCpu() {
  return { cores: cpus().length };
}

function detectMemory() {
  const m = totalmem();
  const f = freemem();
  return { totalGb: +(m / 1e9).toFixed(1), freeGb: +(f / 1e9).toFixed(1) };
}

function detectDisk() {
  try {
    const output = execSync("df -BG . | tail -1 | awk '{print $4}'", { encoding: "utf-8" }).trim();
    return { availableGb: parseInt(output, 10) };
  } catch {
    return { availableGb: 0 };
  }
}

function detectGpu() {
  // Try NVIDIA first.
  try {
    const output = execSync("nvidia-smi --query-gpu=name,memory.total --format=csv,noheader,nounits", { encoding: "utf-8" }).trim();
    const [name, vramMb] = output.split(",").map(s => s.trim());
    return { available: true, name, vramMb: parseInt(vramMb, 10), vendor: "nvidia" as const };
  } catch {
    // nvidia-smi not available; fall through to NPU detection.
  }
  // Try Ascend NPU.
  try {
    const output = execSync("npu-smi info", { encoding: "utf-8", timeout: 5000 });
    // Extract first NPU name and HBM total from the table output.
    // NPU name row: "| <id>     <name>               | <health> | ..."
    // Chip row:     "| <chip>   | <bus-id> | ... | <used> / <total> (HBM) |"
    const lines = output.split("\n");
    let npuName: string | undefined;
    let hbmMb = 0;
    for (const line of lines) {
      if (!npuName) {
        const nameMatch = line.match(/^\|\s*\d+\s+([A-Za-z0-9][A-Za-z0-9\-]*)\s+\|/);
        if (nameMatch && !/^\d+$/.test(nameMatch[1])) {
          npuName = nameMatch[1];
        }
      }
      const hbmMatch = line.match(/.*(\d+)\s*\/\s*(\d+)\s*\|?\s*$/);
      if (hbmMatch) {
        hbmMb = parseInt(hbmMatch[2], 10);
      }
      if (npuName && hbmMb > 0) { break; }
    }
    if (npuName && hbmMb > 0) {
      return { available: true, name: npuName, vramMb: hbmMb, vendor: "ascend" as const };
    }
  } catch {
    // npu-smi not available; fall through to none.
  }
  return { available: false, vendor: "none" as const };
}

async function detectNetwork(): Promise<EnvironmentReport["network"]> {
  const result: EnvironmentReport["network"] = {
    huggingFace: false,
    hfMirror: false,
  };

  const targets: Array<[keyof EnvironmentReport["network"], string]> = [
    ["huggingFace", "https://huggingface.co"],
    ["hfMirror", "https://hf-mirror.com"],
  ];

  await Promise.all(targets.map(async ([key, url]) => {
    try {
      const resp = await fetch(url, { method: "HEAD", signal: AbortSignal.timeout(5000) });
      result[key] = resp.ok;
    } catch { result[key] = false; }
  }));

  if (process.env.DA_HUB_URL) {
    try {
      const resp = await fetch(`${process.env.DA_HUB_URL}/api/health`, { signal: AbortSignal.timeout(5000) });
      result.hubUrl = resp.ok;
    } catch { result.hubUrl = false; }
  }
  if (process.env.DA_ENTERPRISE_MODELS_URL) {
    try {
      const resp = await fetch(`${process.env.DA_ENTERPRISE_MODELS_URL}/health`, { signal: AbortSignal.timeout(5000) });
      result.enterpriseRepo = resp.ok;
    } catch { result.enterpriseRepo = false; }
  }

  return result;
}

function detectExistingModels(): string[] {
  const dir = getModelsDir();
  if (!existsSync(dir)) { return []; }
  return readdirSync(dir, { withFileTypes: true })
    .filter(d => d.isDirectory())
    .map(d => d.name);
}

function detectHfCache(): string[] {
  const cacheDir = join(homedir(), ".cache/huggingface/hub");
  if (!existsSync(cacheDir)) { return []; }
  return readdirSync(cacheDir, { withFileTypes: true })
    .filter(d => d.isDirectory())
    .map(d => d.name.replace(/^models--/, "").replace(/--/g, "/"));
}
