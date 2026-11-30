// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import type { ModuleState } from '../src/store/repos/module-states.ts';

const { mockExecFile } = vi.hoisted(() => ({
  mockExecFile: vi.fn(),
}));

vi.mock('node:child_process', () => ({
  execFile: (...args: any[]) => mockExecFile(...args),
  spawn: vi.fn(),
}));

import { getModelSupervisor, _resetSupervisor } from '../src/server/model-supervisor.ts';

const MINERU_INSTALLED: ModuleState = {
  moduleId: 'mineru',
  status: 'installed',
  mode: 'local',
  weightsPath: null,
  weightsSizeMb: null,
  gpuRequired: true,
  processType: 'docker',
  remoteEndpoint: null,
  remoteApiKey: null,
  remoteProtocol: null,
  vlmBackend: null,
  lastError: null,
  installedAt: new Date('2026-01-01T00:00:00Z'),
  startedAt: null,
  configVersion: 1,
};

function makeRepo() {
  return {
    get: vi.fn(async (_id: string): Promise<ModuleState | null> => MINERU_INSTALLED),
    upsert: vi.fn(async (state: any) => state),
  } as any;
}

describe('ModelSupervisor MinerU boundary', () => {
  beforeEach(() => {
    _resetSupervisor();
    mockExecFile.mockReset();
  });

  afterEach(() => {
    _resetSupervisor();
  });

  it('rejects MinerU startup without invoking Docker or writing state', async () => {
    const repo = makeRepo();
    const status = await getModelSupervisor().startService(repo, 'mineru');

    expect(status).toEqual({
      status: 'error',
      error: 'MinerU is managed by mineru-local-manager',
    });
    expect(mockExecFile).not.toHaveBeenCalled();
    expect(repo.get).not.toHaveBeenCalled();
    expect(repo.upsert).not.toHaveBeenCalled();
  });

  it('treats MinerU stop as a supervisor no-op without invoking Docker', async () => {
    const status = await getModelSupervisor().stopService('mineru');

    expect(status).toEqual({ status: 'stopped' });
    expect(mockExecFile).not.toHaveBeenCalled();
  });
});
