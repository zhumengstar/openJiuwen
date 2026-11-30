// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：日志输出统一收口到 logger；修复安装后模型大小写入；Docling 模块下架

import { downloadModel, verifyModel, removeModel } from '../services/model-downloader.ts';
import { PgModuleStatesRepo } from '../store/repos/module-states.ts';
import type { ModuleId, ModuleState } from '../store/repos/module-states.ts';
import type { GpuInfo } from './gpu-detector.ts';
import { logInfo } from '../utils/logger.js';


export interface ModuleInstallOptions {
  gpuRequired?: boolean; // override auto-detection
  onProgress?: (p: { percent: number; downloadedMB: number; totalMB: number }) => void;
}

export interface ModuleDefault {
  manifestName: string;       // key in da-assets/manifest.json
  weightsPath: string;        // relative to data/models/
  processType: 'subprocess' | 'docker';
  recommendedGpuTier: 'none' | 'low' | 'high'; // minimum tier for GPU mode
  defaultRemoteProtocol?: 'openai' | 'mineru-rest';
}

export const MODULE_DEFAULTS: Record<ModuleId, ModuleDefault> = {
  embedding: {
    manifestName: 'bge-m3',
    weightsPath: 'data/models/bge-m3',
    processType: 'subprocess',
    recommendedGpuTier: 'low',
    defaultRemoteProtocol: 'openai',
  },
  asr: {
    manifestName: 'whisper-base',
    weightsPath: 'data/models/whisper',
    processType: 'subprocess',
    recommendedGpuTier: 'low',
    defaultRemoteProtocol: 'openai',
  },
  mineru: {
    manifestName: 'mineru',
    weightsPath: 'data/models/mineru',
    processType: 'docker',
    recommendedGpuTier: 'high',
    defaultRemoteProtocol: 'mineru-rest',
  },
};

export async function installModule(
  repo: PgModuleStatesRepo,
  moduleId: ModuleId,
  gpuInfo: GpuInfo,
  options: ModuleInstallOptions = {},
): Promise<ModuleState> {
  const def = MODULE_DEFAULTS[moduleId];
  const gpuRequired = options.gpuRequired ?? (gpuInfo.tier !== 'none' && def.recommendedGpuTier !== 'none');

  // Mark installing
  await repo.upsert({
    moduleId,
    status: 'installing',
    mode: 'local',
    processType: def.processType,
    gpuRequired,
    weightsPath: def.weightsPath,
  });

  try {
    // Determine download source: prefer ModelScope (best for China), fallback to HF mirror
    const manifest = (await import('../services/model-manifest.js')).getLocalManifest();
    const manifestEntry = manifest.models[def.manifestName];
    const hasFiles = manifestEntry?.files && manifestEntry.files.length > 0;

    let sizeMB = 0;

    if (!hasFiles) {
      // Python-managed models need no direct file download here.
      // The Python service auto-downloads models via huggingface_hub with HF_ENDPOINT set.
      // Just mark as installed — actual model download happens on first service start.
      logInfo(`[module-lifecycle] ${moduleId}: skipping manifest download (Python-managed models)`);
    } else {
      // downloadModel's onProgress receives a single DownloadProgress object
      // { fileName, bytesDownloaded, bytesTotal, percent }. Adapt to our callback shape.
      const result = await downloadModel(def.manifestName, 'modelscope', (p) => {
        if (options.onProgress && p.bytesTotal > 0) {
          options.onProgress({
            percent: p.percent / 100, // normalize to 0..1
            downloadedMB: Math.floor(p.bytesDownloaded / 1024 / 1024),
            totalMB: Math.floor(p.bytesTotal / 1024 / 1024),
          });
        }
      });

      if (!result.ok) {
        throw new Error(result.error ?? `download failed for ${def.manifestName}`);
      }

      // Verify checksums
      const verifyResult = await verifyModel(def.manifestName);
      if (!verifyResult.ok) {
        throw new Error(verifyResult.reason ?? `verification failed for ${def.manifestName}`);
      }
      sizeMB = Math.floor(result.bytesDownloaded / 1024 / 1024);
    }

    return await repo.upsert({
      moduleId,
      status: 'installed',
      mode: 'local',
      weightsPath: def.weightsPath,
      weightsSizeMb: sizeMB,
      gpuRequired,
      processType: def.processType,
      installedAt: new Date(),
      lastError: null,
    });
  } catch (err: any) {
    await repo.upsert({
      moduleId,
      status: 'error',
      lastError: err?.message ?? String(err),
    });
    throw err;
  }
}

export async function uninstallModule(
  repo: PgModuleStatesRepo,
  moduleId: ModuleId,
): Promise<void> {
  const def = MODULE_DEFAULTS[moduleId];
  try {
    await removeModel(def.manifestName);
  } catch { /* weights may not exist */ }
  await repo.upsert({
    moduleId,
    status: 'not_installed',
    mode: 'disabled',
    weightsPath: null,
    weightsSizeMb: null,
    installedAt: null,
    startedAt: null,
    lastError: null,
  });
}

/**
 * Mark a module as installed without downloading weights.
 * Use when the user has manually placed model files in the expected directory.
 */
export async function markModuleInstalled(
  repo: PgModuleStatesRepo,
  moduleId: ModuleId,
  options: ModuleInstallOptions = {},
): Promise<ModuleState> {
  const def = MODULE_DEFAULTS[moduleId];
  const gpuRequired = options.gpuRequired ?? false;

  return await repo.upsert({
    moduleId,
    status: 'installed',
    mode: 'local',
    weightsPath: def.weightsPath,
    gpuRequired,
    processType: def.processType,
    installedAt: new Date(),
    lastError: null,
  });
}
