// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：日志输出统一收口到 logger；下架 Docling 模块与 VLM sidecar 管理入口

import { Hono } from 'hono';
import { existsSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { getPool } from '../../store/pg.ts';
import { PgModuleStatesRepo, MODULE_IDS } from '../../store/repos/module-states.ts';
import type { ModuleId, ModuleState } from '../../store/repos/module-states.ts';
import { installModule, uninstallModule, markModuleInstalled, MODULE_DEFAULTS } from '../module-lifecycle.ts';
import { getModelSupervisor } from '../model-supervisor.ts';
import { detectGpu } from '../gpu-detector.ts';
import {
  getMinerUSharedApiUrl,
  getMinerULocalStatus,
  startMinerULocalContainer,
  stopMinerULocalContainer,
  stopMinerULocalContainerInBackground,
} from '../mineru-local-manager.ts';
import type { MinerULocalInfo } from '../mineru-local-manager.ts';
import { bumpConfigVersion } from '../../models/router.ts';
import { getRepos } from '../../store/repos/index.ts';
import { logInfo } from '../../utils/logger.js';
import { checkMinerUHealth } from '../../services/document-processors/mineru-health.js';


function isValidModule(id: string): id is ModuleId {
  return (MODULE_IDS as readonly string[]).includes(id);
}

function normalizeHttpEndpoint(value: string): string {
  try {
    const url = new URL(value);
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
      throw new Error('protocol must be http or https');
    }
    return url.toString().replace(/\/+$/, '');
  } catch {
    throw new Error('remote endpoint must be a valid http(s) URL');
  }
}

interface MinerUStartJob {
  status: 'installing' | 'running' | 'error';
  startedAt: string;
  error?: string;
}

const minerUStartJobs = new Map<string, MinerUStartJob>();

export function observeMinerULocalState(
  state: ModuleState,
  live: MinerULocalInfo | null,
): ModuleState {
  if (!live || live.status === 'unavailable' || state.status === 'installing') {
    return state;
  }
  if (live.status === 'running') {
    return { ...state, status: 'running' };
  }
  if (live.status === 'error') {
    return { ...state, status: 'error', lastError: live.error ?? state.lastError };
  }
  if (live.status === 'stopped' && state.status === 'running') {
    return { ...state, status: 'installed', startedAt: null };
  }
  return state;
}

function launchMinerUStartJob(repo: PgModuleStatesRepo, gpuRequired: boolean): MinerUStartJob {
  const existing = minerUStartJobs.get('mineru');
  if (existing && existing.status === 'installing') { return existing; }

  const job: MinerUStartJob = { status: 'installing', startedAt: new Date().toISOString() };
  minerUStartJobs.set('mineru', job);

  void (async () => {
    try {
      const info = await startMinerULocalContainer(gpuRequired);
      if (info.status !== 'running') {
        throw new Error(info.error ?? 'MinerU failed to start');
      }

      const repos = await getRepos();
      const rawConfig = await repos.settings.get('mineru_config');
      let mineruConfig: Record<string, unknown> = {};
      if (rawConfig) {
        try { mineruConfig = JSON.parse(rawConfig); } catch { /* malformed legacy config is replaced below */ }
      }
      await repos.settings.set('mineru_config', JSON.stringify({
        ...mineruConfig,
        mode: 'local',
        apiUrl: getMinerUSharedApiUrl(),
        enabled: true,
      }));
      await repo.upsert({
        moduleId: 'mineru',
        status: 'running',
        startedAt: new Date(),
        lastError: null,
      });
      job.status = 'running';
    } catch (err) {
      job.status = 'error';
      job.error = err instanceof Error ? err.message : String(err);
      await repo.upsert({
        moduleId: 'mineru',
        status: 'error',
        startedAt: null,
        lastError: job.error,
      }).catch(() => undefined);
    }
  })();

  return job;
}

export function createModulesRoutes(): Hono {
  const router = new Hono();

  const repo = async () => new PgModuleStatesRepo(await getPool());

  // --- GPU detection ---
  router.get('/gpu', async (c) => {
    const info = await detectGpu();
    return c.json(info);
  });

  // --- First-run status (must be before /:moduleId to avoid param capture) ---
  router.get('/first-run-status', async (c) => {
    const bundledDir = resolve(process.cwd(), 'data', '_bundled');
    const hasBundle = existsSync(bundledDir) && readdirSync(bundledDir).length > 0;
    // Check if any module has been configured (indicates first run completed)
    const pool = await getPool();
    const statesRepo = new PgModuleStatesRepo(pool);
    const states = await statesRepo.list();
    const configured = states.some((s) => s.mode !== 'disabled');
    return c.json({
      hasBundle,
      isFirstRun: hasBundle && !configured,
    });
  });

  // --- List all modules ---
  router.get('/', async (c) => {
    const states = await (await repo()).list();
    const supervisorStatus = getModelSupervisor().getStatus();
    // Augment with docker-only auxiliary status (mineru-local).
    const [mineruStatus] = await Promise.all([
      getMinerULocalStatus().catch(() => null),
    ]);
    const observedModules = states.map((state) => {
      if (state.moduleId === 'mineru' && state.mode === 'local' && mineruStatus) {
        return observeMinerULocalState(state, mineruStatus);
      }
      return state;
    });
    return c.json({
      modules: observedModules,
      running: supervisorStatus,
      auxiliary: { mineruLocal: mineruStatus },
    });
  });

  // --- Single module ---
  router.get('/:moduleId', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }
    const state = await (await repo()).get(moduleId);
    if (!state) { return c.json({ error: 'not configured' }, 404); }
    if (moduleId === 'mineru' && state.mode === 'local') {
      const mineruStatus = await getMinerULocalStatus().catch(() => null);
      if (mineruStatus) {
        return c.json({ module: observeMinerULocalState(state, mineruStatus) });
      }
    }
    return c.json({ module: state });
  });

  // --- Install ---
  router.post('/:moduleId/install', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }

    const body = await c.req.json().catch(() => ({}));
    const gpuInfo = await detectGpu();
    try {
      const state = await installModule(await repo(), moduleId, gpuInfo, {
        gpuRequired: body.gpuRequired,
        onProgress: (p) => {
          // SSE streaming could be added later; for now we just log
          logInfo(`[modules] install ${moduleId}: ${(p.percent * 100).toFixed(0)}%`);
        },
      });
      return c.json({ module: state });
    } catch (err: any) {
      return c.json({ error: err?.message ?? 'install failed' }, 500);
    }
  });

  // --- Uninstall ---
  router.post('/:moduleId/uninstall', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }
    try {
      await uninstallModule(await repo(), moduleId);
      bumpConfigVersion();
      return c.json({ success: true });
    } catch (err: any) {
      return c.json({ error: err?.message ?? 'uninstall failed' }, 500);
    }
  });

  // --- Mark Installed (manual copy — user placed weights manually) ---
  router.post('/:moduleId/mark-installed', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }
    try {
      const body = await c.req.json().catch(() => ({}));
      const state = await markModuleInstalled(await repo(), moduleId, {
        gpuRequired: body.gpuRequired,
      });
      bumpConfigVersion();
      return c.json({ module: state });
    } catch (err: any) {
      return c.json({ error: err?.message ?? 'mark-installed failed' }, 500);
    }
  });

  // --- Start service ---
  router.post('/:moduleId/start', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }
    try {
      if (moduleId === 'mineru') {
        const state = await (await repo()).get('mineru');
        if (!state || state.mode !== 'local') {
          return c.json({ status: { status: 'disabled', reason: 'MinerU local mode is not enabled' } });
        }
        if (state.status === 'installing') {
          return c.json({ status: { status: 'installing' } });
        }
        await (await repo()).upsert({
          moduleId,
          status: 'installing',
          startedAt: null,
          lastError: null,
        });
        const job = launchMinerUStartJob(await repo(), state.gpuRequired);
        bumpConfigVersion();
        return c.json({ status: job });
      }
      const status = await getModelSupervisor().startService(await repo(), moduleId);
      bumpConfigVersion();
      return c.json({ status });
    } catch (err: any) {
      // Store error in module state so UI can show it
      const errMsg = err instanceof RangeError
        ? `Runtime error: ${err.message}. Try restarting the service.`
        : err?.message ?? 'start failed';
      try {
        await (await repo()).upsert({ moduleId, status: 'error', lastError: errMsg });
      } catch { /* ignore DB error */ }
      return c.json({ error: errMsg }, 500);
    }
  });

  // --- Reset error state (retry after error) ---
  router.post('/:moduleId/reset-error', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }
    try {
      const state = await (await repo()).upsert({
        moduleId,
        status: 'installed',
        lastError: null,
      });
      bumpConfigVersion();
      return c.json({ module: state });
    } catch (err: any) {
      return c.json({ error: err?.message ?? 'reset failed' }, 500);
    }
  });

  // --- Stop service ---
  router.post('/:moduleId/stop', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }
    try {
      if (moduleId === 'mineru') {
        const state = await (await repo()).get('mineru');
        const info = await stopMinerULocalContainer();
        if (info.status === 'error') {
          throw new Error(info.error ?? 'failed to stop MinerU');
        }
        if (state?.mode === 'local') {
          await (await repo()).upsert({
            moduleId,
            status: 'installed',
            startedAt: null,
            lastError: null,
          });
        }
        bumpConfigVersion();
        return c.json({ status: { status: 'stopped' } });
      }
      const status = await getModelSupervisor().stopService(moduleId);
      // Mark back to installed in DB
      await (await repo()).upsert({ moduleId, status: 'installed', startedAt: null });
      bumpConfigVersion();
      return c.json({ status });
    } catch (err: any) {
      return c.json({ error: err?.message ?? 'stop failed' }, 500);
    }
  });

  // --- Update config (mode/remote/vlm_backend) ---
  router.put('/:moduleId/config', async (c) => {
    const moduleId = c.req.param('moduleId');
    if (!isValidModule(moduleId)) { return c.json({ error: 'invalid module' }, 400); }

    const body = await c.req.json();
    const allowed: Record<string, boolean> = {
      mode: typeof body.mode === 'string',
      remoteEndpoint: typeof body.remoteEndpoint === 'string',
      remoteApiKey: typeof body.remoteApiKey === 'string',
      remoteProtocol: typeof body.remoteProtocol === 'string',
      gpuRequired: typeof body.gpuRequired === 'boolean',
    };
    const patch: Partial<ModuleState> & { moduleId: ModuleId } = { moduleId };
    for (const [k, ok] of Object.entries(allowed)) {
      if (ok && body[k] !== undefined) { (patch as Record<string, unknown>)[k] = body[k]; }
    }

    try {
      const existing = await (await repo()).get(moduleId);
      const nextMode = patch.mode ?? existing?.mode ?? 'disabled';
      if (moduleId === 'mineru' && nextMode === 'local' && existing?.mode !== 'local') {
        stopMinerULocalContainerInBackground();
        patch.mode = 'local';
        patch.status = existing?.installedAt ? 'installed' : 'not_installed';
        patch.remoteEndpoint = null;
        patch.remoteApiKey = null;
        patch.remoteProtocol = null;
        patch.startedAt = null;
        patch.lastError = null;
      }
      if (patch.mode === 'disabled') {
        if (moduleId === 'mineru') {
          stopMinerULocalContainerInBackground();
        }
        const state = await (await repo()).disable(moduleId);
        if (moduleId === 'mineru') {
          const repos = await getRepos();
          const rawConfig = await repos.settings.get('mineru_config');
          let mineruConfig: Record<string, unknown> = {};
          if (rawConfig) {
            try { mineruConfig = JSON.parse(rawConfig); } catch { /* preserve defaults on malformed legacy config */ }
          }
          await repos.settings.set('mineru_config', JSON.stringify({
            ...mineruConfig,
            mode: 'disabled',
            apiUrl: '',
            enabled: false,
          }));
        }
        bumpConfigVersion();
        return c.json({ module: state });
      }
      if (patch.mode && existing?.status === 'disabled') {
        const readyState = existing.weightsPath || existing.remoteEndpoint ? 'installed' : 'not_installed';
        patch.status = readyState;
      }
      if (moduleId === 'asr' && nextMode === 'remote') {
        const repos = await getRepos();
        const settings = await repos.settings.getProviderSettings();
        const providerId = settings.defaults.audio_transcribe;
        const provider = settings.providers.find((item) => item.id === providerId && item.enabled);
        if (!provider) {
          return c.json({
            error: '请先在下方 ASR Provider 推理参数中选择并启用 Provider，再启用远端 ASR',
            code: 'ASR_PROVIDER_REQUIRED',
          }, 400);
        }
        patch.status = 'installed';
        patch.startedAt = null;
        patch.lastError = null;
      }
      if (moduleId === 'mineru' && nextMode === 'remote') {
        stopMinerULocalContainerInBackground();
        let endpointValue = patch.remoteEndpoint ?? existing?.remoteEndpoint;
        if (!endpointValue) {
          // MinerU's advanced settings already store a usable API URL. Treat it
          // as the default when module state has not been seeded yet.
          const repos = await getRepos();
          const rawConfig = await repos.settings.get('mineru_config');
          if (rawConfig) {
            try {
              const mineruConfig = JSON.parse(rawConfig) as { apiUrl?: unknown };
              if (typeof mineruConfig.apiUrl === 'string' && mineruConfig.apiUrl.trim()) {
                endpointValue = mineruConfig.apiUrl.trim();
              }
            } catch {
              // Ignore malformed legacy config; the explicit 400 below is clearer.
            }
          }
        }
        if (!endpointValue) {
          return c.json({ error: 'remote endpoint is required for remote mode' }, 400);
        }
        let endpoint: string;
        try {
          endpoint = normalizeHttpEndpoint(endpointValue);
        } catch {
          return c.json({ error: 'remote endpoint must be a valid http(s) URL' }, 400);
        }
        patch.remoteEndpoint = endpoint;
        patch.remoteApiKey = patch.remoteApiKey ?? existing?.remoteApiKey ?? null;
        if (patch.remoteApiKey === '') { patch.remoteApiKey = null; }
        patch.remoteProtocol = 'mineru-rest';

        const health = await checkMinerUHealth(endpoint, 3000);
        const healthy = health.healthy;
        const healthError = health.healthy ? null : health.error ?? 'health check failed';

        patch.status = healthy ? 'running' : 'error';
        patch.lastError = healthError;
        patch.startedAt = healthy ? new Date() : null;

        const repos = await getRepos();
        const rawConfig = await repos.settings.get('mineru_config');
        let mineruConfig: Record<string, unknown> = {};
        if (rawConfig) {
          try { mineruConfig = JSON.parse(rawConfig); } catch { /* invalid legacy config is replaced below */ }
        }
        await repos.settings.set('mineru_config', JSON.stringify({
          ...mineruConfig,
          mode: 'remote',
          apiUrl: endpoint,
          enabled: healthy,
        }));
      }
      const state = await (await repo()).upsert(patch);
      if (moduleId === 'mineru' && nextMode === 'local') {
        const repos = await getRepos();
        const rawConfig = await repos.settings.get('mineru_config');
        let mineruConfig: Record<string, unknown> = {};
        if (rawConfig) {
          try { mineruConfig = JSON.parse(rawConfig); } catch { /* malformed legacy config is replaced below */ }
        }
        await repos.settings.set('mineru_config', JSON.stringify({
          ...mineruConfig,
          mode: 'local',
          apiUrl: getMinerUSharedApiUrl(),
          enabled: false,
        }));
      }
      bumpConfigVersion();
      return c.json({ module: state });
    } catch (err: any) {
      return c.json({ error: err?.message ?? 'config update failed' }, 500);
    }
  });

  return router;
}
