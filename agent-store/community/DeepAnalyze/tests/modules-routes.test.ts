// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, it, expect, vi, beforeAll, afterAll, beforeEach, afterEach } from 'vitest';
import { Hono } from 'hono';
import { getPool, closePool } from '../src/store/pg.ts';
import { PgModuleStatesRepo, MODULE_IDS } from '../src/store/repos/module-states.ts';
import { PgSettingsRepo } from '../src/store/repos/settings.ts';
import { createModulesRoutes } from '../src/server/routes/modules.ts';

// Mock GPU detection
vi.mock('../src/server/gpu-detector.ts', () => ({
  detectGpu: vi.fn(async () => ({
    tier: 'high', hasNvidia: true, vramMB: 24576, deviceName: 'RTX 4090', cudaVersion: '12.4',
  })),
}));

// Mock install (don't actually download)
vi.mock('../src/server/module-lifecycle.ts', async (orig) => {
  const actual = await orig<any>();
  return {
    ...actual,
    installModule: vi.fn(async (repo, moduleId, gpuInfo) => {
      return repo.upsert({
        moduleId,
        status: 'installed',
        mode: 'local',
        weightsPath: '/tmp/fake',
        weightsSizeMb: 100,
        gpuRequired: gpuInfo.tier !== 'none',
        processType: actual.MODULE_DEFAULTS[moduleId].processType,
        installedAt: new Date(),
      });
    }),
    uninstallModule: vi.fn(async (repo, moduleId) => {
      return repo.upsert({ moduleId, status: 'not_installed', mode: 'disabled', weightsPath: null });
    }),
  };
});

// Mock supervisor
vi.mock('../src/server/model-supervisor.ts', () => ({
  getModelSupervisor: () => ({
    startService: vi.fn(async () => ({ status: 'running', pid: 12345, port: 11435 })),
    stopService: vi.fn(async () => ({ status: 'stopped' })),
    getStatus: () => ({}),
  }),
}));

// Mock docker managers
vi.mock('../src/server/mineru-local-manager.ts', () => ({
  getMinerUSharedApiUrl: vi.fn(() => 'http://mineru:8001'),
  getMinerULocalApiUrl: vi.fn(() => 'http://mineru:8001'),
  getMinerULocalStatus: vi.fn(async () => ({ status: 'stopped', port: 8001, healthUrl: '' })),
  startMinerULocalContainer: vi.fn(),
  stopMinerULocalContainer: vi.fn(async () => ({ status: 'stopped', port: 8001, healthUrl: '' })),
  stopMinerULocalContainerInBackground: vi.fn(),
}));

import {
  startMinerULocalContainer,
  stopMinerULocalContainer,
  stopMinerULocalContainerInBackground,
} from '../src/server/mineru-local-manager.ts';

describe('createModulesRoutes', () => {
  let app: Hono;
  let repo: PgModuleStatesRepo;
  let settingsRepo: PgSettingsRepo;
  let originalProviderSettings: any;

  beforeAll(async () => {
    const pool = await getPool();
    repo = new PgModuleStatesRepo(pool);
    settingsRepo = new PgSettingsRepo(pool);
    originalProviderSettings = structuredClone(await settingsRepo.getProviderSettings());
    app = new Hono();
    app.route('/api/modules', createModulesRoutes());
  });

  afterAll(async () => {
    for (const id of MODULE_IDS) await repo.delete(id);
    await settingsRepo.delete('mineru_config');
    await settingsRepo.saveProviderSettings(originalProviderSettings);
    await closePool();
  });

  beforeEach(async () => {
    vi.mocked(startMinerULocalContainer).mockClear();
    vi.mocked(stopMinerULocalContainer).mockClear();
    vi.mocked(stopMinerULocalContainerInBackground).mockClear();
    (startMinerULocalContainer as ReturnType<typeof vi.fn>).mockResolvedValue({
      status: 'running',
      port: 8001,
      healthUrl: 'http://127.0.0.1:8001/health',
      device: 'cpu',
    });
    (stopMinerULocalContainer as ReturnType<typeof vi.fn>).mockResolvedValue({
      status: 'stopped',
      port: 8001,
      healthUrl: 'http://127.0.0.1:8001/health',
    });
    for (const id of MODULE_IDS) await repo.delete(id);
    await settingsRepo.delete('mineru_config');
    await settingsRepo.saveProviderSettings(structuredClone(originalProviderSettings));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('GET / returns empty list initially', async () => {
    const r = await app.request('/api/modules');
    expect(r.status).toBe(200);
    const json: any = await r.json();
    expect(json.modules).toEqual([]);
  });

  it('GET /gpu returns detected GPU', async () => {
    const r = await app.request('/api/modules/gpu');
    const json: any = await r.json();
    expect(json.tier).toBe('high');
    expect(json.vramMB).toBe(24576);
  });

  it('POST /:moduleId/install creates state', async () => {
    const r = await app.request('/api/modules/embedding/install', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({}),
    });
    expect(r.status).toBe(200);
    const json: any = await r.json();
    expect(json.module.status).toBe('installed');
    expect(json.module.moduleId).toBe('embedding');
  });

  it('PUT /asr/config rejects remote mode without an enabled default provider', async () => {
    await repo.upsert({ moduleId: 'asr', status: 'installed', mode: 'local' });
    const settings = await settingsRepo.getProviderSettings();
    settings.defaults.audio_transcribe = '';
    await settingsRepo.saveProviderSettings(settings);

    const r = await app.request('/api/modules/asr/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'remote' }),
    });
    expect(r.status).toBe(400);
    expect(await r.json()).toMatchObject({ code: 'ASR_PROVIDER_REQUIRED' });
    const state = await repo.get('asr');
    expect(state!.mode).toBe('local');
  });

  it('PUT /asr/config activates remote mode with an enabled default provider', async () => {
    await repo.upsert({ moduleId: 'asr', status: 'disabled', mode: 'disabled' });
    const settings = await settingsRepo.getProviderSettings();
    settings.providers.push({
      id: 'asr-module-test',
      name: 'ASR module test',
      type: 'openai-compatible',
      endpoint: 'https://api.example.com/v1',
      apiKey: 'test-key',
      model: 'whisper-1',
      maxTokens: 0,
      supportsToolUse: false,
      enabled: true,
    });
    settings.defaults.audio_transcribe = 'asr-module-test';
    await settingsRepo.saveProviderSettings(settings);

    const r = await app.request('/api/modules/asr/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'remote' }),
    });
    expect(r.status).toBe(200);
    const state = await repo.get('asr');
    expect(state).toMatchObject({ mode: 'remote', status: 'installed' });
  });

  it('PUT /mineru/config probes and activates a healthy remote endpoint', async () => {
    await repo.upsert({
      moduleId: 'mineru',
      status: 'not_installed',
      mode: 'remote',
      processType: 'docker',
      configVersion: 0,
    });
    const fetchSpy = vi.fn(async () => new Response(
      JSON.stringify({ status: 'healthy', version: '3.4.5' }),
      { status: 200 },
    ));
    vi.stubGlobal('fetch', fetchSpy);

    const r = await app.request('/api/modules/mineru/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        mode: 'remote',
        remoteEndpoint: 'http://mineru.example.com:8001/',
      }),
    });
    expect(r.status).toBe(200);
    const state = await repo.get('mineru');
    expect(state!.status).toBe('running');
    expect(state!.remoteEndpoint).toBe('http://mineru.example.com:8001');
    expect(fetchSpy.mock.calls[0][0]).toBe('http://mineru.example.com:8001/v1/health');

    const rawConfig = await settingsRepo.get('mineru_config');
    const mineruConfig = rawConfig ? JSON.parse(rawConfig) : {};
    expect(mineruConfig.apiUrl).toBe('http://mineru.example.com:8001');
    expect(mineruConfig.enabled).toBe(true);
  });

  it('PUT /mineru/config falls back to mineru_config apiUrl when endpoint is missing', async () => {
    await settingsRepo.set(
      'mineru_config',
      JSON.stringify({ apiUrl: 'http://fallback.example.com:8001', enabled: true }),
    );
    const fetchSpy = vi.fn(async () => new Response(
      JSON.stringify({ status: 'healthy', version: '3.4.5' }),
      { status: 200 },
    ));
    vi.stubGlobal('fetch', fetchSpy);

    const r = await app.request('/api/modules/mineru/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'remote' }),
    });
    expect(r.status).toBe(200);
    const state = await repo.get('mineru');
    expect(state!.mode).toBe('remote');
    expect(state!.remoteEndpoint).toBe('http://fallback.example.com:8001');
    expect(fetchSpy.mock.calls[0][0]).toBe('http://fallback.example.com:8001/v1/health');
  });

  it('PUT /mineru/config does not wait for local cleanup when switching to remote', async () => {
    await repo.upsert({
      moduleId: 'mineru',
      status: 'running',
      mode: 'local',
      processType: 'docker',
      installedAt: new Date(),
      startedAt: new Date(),
      configVersion: 1,
    });
    vi.mocked(stopMinerULocalContainerInBackground).mockImplementationOnce(
      () => new Promise(() => undefined),
    );
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{}', { status: 200 })));

    const response = await app.request('/api/modules/mineru/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        mode: 'remote',
        remoteEndpoint: 'http://mineru.example.com:8001',
      }),
    });

    expect(response.status).toBe(200);
    expect(stopMinerULocalContainerInBackground).toHaveBeenCalledTimes(1);
    const state = await repo.get('mineru');
    expect(state!.mode).toBe('remote');
    expect(state!.status).toBe('running');
  });

  it('PUT /mineru/config disables the module and the parsing pipeline', async () => {
    await repo.upsert({
      moduleId: 'mineru',
      status: 'running',
      mode: 'remote',
      remoteEndpoint: 'http://mineru.example.com:8001',
      startedAt: new Date(),
    });
    await settingsRepo.set(
      'mineru_config',
      JSON.stringify({
        apiUrl: 'http://mineru.example.com:8001',
        enabled: true,
      }),
    );

    const r = await app.request('/api/modules/mineru/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'disabled' }),
    });
    expect(r.status).toBe(200);

    const state = await repo.get('mineru');
    expect(state!.mode).toBe('disabled');
    expect(state!.status).toBe('disabled');
    expect(state!.startedAt).toBeNull();

    const rawConfig = await settingsRepo.get('mineru_config');
    const mineruConfig = rawConfig ? JSON.parse(rawConfig) : {};
    expect(mineruConfig.enabled).toBe(false);
    expect(mineruConfig.mode).toBe('disabled');
    expect(mineruConfig.apiUrl).toBe('');
    expect(state!.remoteEndpoint).toBeNull();
    expect(state!.remoteApiKey).toBeNull();
    expect(state!.remoteProtocol).toBeNull();
  });

  it('PUT /mineru/config rejects an invalid remote endpoint', async () => {
    const fetchSpy = vi.fn();
    vi.stubGlobal('fetch', fetchSpy);

    const r = await app.request('/api/modules/mineru/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'remote', remoteEndpoint: 'ftp://mineru.example.com' }),
    });
    expect(r.status).toBe(400);
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('POST /:moduleId/start returns running status', async () => {
    await repo.upsert({ moduleId: 'embedding', status: 'installed', mode: 'local' });
    const r = await app.request('/api/modules/embedding/start', { method: 'POST' });
    const json: any = await r.json();
    expect(json.status.status).toBe('running');
  });

  it('POST /mineru/start returns installing and activates local config after health passes', async () => {
    let resolveStart!: (value: unknown) => void;
    (startMinerULocalContainer as ReturnType<typeof vi.fn>).mockImplementation(
      () => new Promise((resolve) => {
        resolveStart = resolve;
      }),
    );
    await repo.upsert({
      moduleId: 'mineru',
      status: 'installed',
      mode: 'local',
      gpuRequired: true,
      processType: 'docker',
      installedAt: new Date(),
      configVersion: 1,
    });

    const r = await app.request('/api/modules/mineru/start', { method: 'POST' });
    const json: any = await r.json();
    expect(r.status).toBe(200);
    expect(json.status.status).toBe('installing');
    expect(startMinerULocalContainer).toHaveBeenCalledTimes(1);

    resolveStart({
      status: 'running',
      port: 8001,
      healthUrl: 'http://127.0.0.1:8001/health',
      device: 'cpu',
    });

    await vi.waitFor(async () => {
      expect((await repo.get('mineru'))?.status).toBe('running');
    });

    const state = await repo.get('mineru');
    expect(state!.status).toBe('running');
    expect(state!.startedAt).toBeInstanceOf(Date);

    const rawConfig = await settingsRepo.get('mineru_config');
    const mineruConfig = rawConfig ? JSON.parse(rawConfig) : {};
    expect(mineruConfig.mode).toBe('local');
    expect(mineruConfig.apiUrl).toBe('http://mineru:8001');
    expect(mineruConfig.enabled).toBe(true);
  });

  it('POST /mineru/stop uses the dedicated manager and clears startedAt', async () => {
    await repo.upsert({
      moduleId: 'mineru',
      status: 'running',
      mode: 'local',
      processType: 'docker',
      startedAt: new Date(),
      installedAt: new Date(),
      configVersion: 1,
    });

    const r = await app.request('/api/modules/mineru/stop', { method: 'POST' });
    const json: any = await r.json();

    expect(r.status).toBe(200);
    expect(json.status.status).toBe('stopped');
    expect(stopMinerULocalContainer).toHaveBeenCalledTimes(1);
    const state = await repo.get('mineru');
    expect(state!.status).toBe('installed');
    expect(state!.startedAt).toBeNull();
  });

  it('PUT /mineru/config switches remote to local and clears remote fields', async () => {
    await repo.upsert({
      moduleId: 'mineru',
      status: 'running',
      mode: 'remote',
      remoteEndpoint: 'http://mineru.example.com:8001',
      remoteApiKey: 'legacy-key',
      remoteProtocol: 'mineru-rest',
      processType: 'docker',
      startedAt: new Date(),
      installedAt: new Date(),
      configVersion: 1,
    });

    const r = await app.request('/api/modules/mineru/config', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'local' }),
    });

    expect(r.status).toBe(200);
    expect(stopMinerULocalContainerInBackground).toHaveBeenCalledTimes(1);
    const state = await repo.get('mineru');
    expect(state!.mode).toBe('local');
    expect(state!.status).toBe('installed');
    expect(state!.remoteEndpoint).toBeNull();
    expect(state!.remoteApiKey).toBeNull();
    expect(state!.remoteProtocol).toBeNull();
    expect(state!.startedAt).toBeNull();

    const rawConfig = await settingsRepo.get('mineru_config');
    const mineruConfig = rawConfig ? JSON.parse(rawConfig) : {};
    expect(mineruConfig.mode).toBe('local');
    expect(mineruConfig.apiUrl).toBe('http://mineru:8001');
    expect(mineruConfig.enabled).toBe(false);
  });

  it('rejects invalid moduleId', async () => {
    const r = await app.request('/api/modules/invalid/install', { method: 'POST' });
    expect(r.status).toBe(400);
  });

  // --- B4.1: uninstall, stop, first-run-status ---

  it('POST /:moduleId/uninstall transitions state to not_installed', async () => {
    // Seed: module is installed
    await repo.upsert({
      moduleId: 'embedding',
      status: 'installed',
      mode: 'local',
      weightsPath: '/tmp/fake',
      weightsSizeMb: 100,
    });
    const r = await app.request('/api/modules/embedding/uninstall', { method: 'POST' });
    expect(r.status).toBe(200);
    const json: any = await r.json();
    expect(json.success).toBe(true);
    const state = await repo.get('embedding');
    expect(state!.status).toBe('not_installed');
    expect(state!.mode).toBe('disabled');
  });

  it('POST /:moduleId/uninstall rejects invalid moduleId', async () => {
    const r = await app.request('/api/modules/invalid/uninstall', { method: 'POST' });
    expect(r.status).toBe(400);
  });

  it('POST /:moduleId/stop returns stopped status and resets DB status to installed', async () => {
    // Seed: module is in running state
    await repo.upsert({
      moduleId: 'embedding',
      status: 'running',
      mode: 'local',
      startedAt: new Date(),
    });
    const r = await app.request('/api/modules/embedding/stop', { method: 'POST' });
    expect(r.status).toBe(200);
    const json: any = await r.json();
    expect(json.status.status).toBe('stopped');
    const state = await repo.get('embedding');
    expect(state!.status).toBe('installed');
    expect(state!.startedAt).toBeNull();
  });

  it('POST /:moduleId/stop rejects invalid moduleId', async () => {
    const r = await app.request('/api/modules/invalid/stop', { method: 'POST' });
    expect(r.status).toBe(400);
  });

  it('GET /first-run-status returns hasBundle and isFirstRun shape', async () => {
    // No modules configured in beforeEach, and data/_bundled typically absent in test env
    const r = await app.request('/api/modules/first-run-status');
    expect(r.status).toBe(200);
    const json: any = await r.json();
    expect(typeof json.hasBundle).toBe('boolean');
    expect(typeof json.isFirstRun).toBe('boolean');
    // Without bundle dir present, isFirstRun must be false
    if (!json.hasBundle) {
      expect(json.isFirstRun).toBe(false);
    }
  });

  it('GET /first-run-status reports not-first-run when a module is configured', async () => {
    await repo.upsert({ moduleId: 'embedding', status: 'installed', mode: 'local' });
    const r = await app.request('/api/modules/first-run-status');
    const json: any = await r.json();
    expect(json.isFirstRun).toBe(false);
  });

});
