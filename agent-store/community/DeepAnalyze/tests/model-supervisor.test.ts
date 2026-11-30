// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';

// Mock child_process and execFile
const mockSpawn = vi.fn();
const mockExecFile = vi.fn();
vi.mock('node:child_process', () => ({
  spawn: (...args: any[]) => mockSpawn(...args),
  execFile: (...args: any[]) => mockExecFile(...args),
}));
vi.mock('node:util', async (orig) => ({
  ...(await orig<any>()),
  promisify: (fn: any) => (...args: any[]) => fn(...args, () => {}),
}));

import { getModelSupervisor, _resetSupervisor, _resetComposeCliCache } from '../src/server/model-supervisor.ts';

const mockRepo: any = {
  get: vi.fn(),
  upsert: vi.fn(async (s: any) => s),
};

beforeEach(() => {
  _resetSupervisor();
  _resetComposeCliCache();
  vi.clearAllMocks();
});

describe('ModelSupervisor', () => {
  it('returns disabled status when module state is missing', async () => {
    mockRepo.get.mockResolvedValue(null);
    const sup = getModelSupervisor();
    const status = await sup.startService(mockRepo, 'embedding');
    expect(status.status).toBe('disabled');
  });

  it('refuses to start not_installed module', async () => {
    mockRepo.get.mockResolvedValue({
      moduleId: 'embedding',
      status: 'not_installed',
      mode: 'local',
      processType: 'subprocess',
    });
    const sup = getModelSupervisor();
    const status = await sup.startService(mockRepo, 'embedding');
    expect(status.status).toBe('error');
    expect(status.error).toMatch(/not installed/i);
  });

  it('starts subprocess service when module is installed', async () => {
    mockRepo.get.mockResolvedValue({
      moduleId: 'embedding',
      status: 'installed',
      mode: 'local',
      processType: 'subprocess',
      weightsPath: 'data/models/bge-m3',
      gpuRequired: true,
    });
    mockSpawn.mockReturnValue({
      pid: 12345,
      on: vi.fn(),
      stdout: { on: vi.fn() },
      stderr: { on: vi.fn() },
    });
    const sup = getModelSupervisor();
    const status = await sup.startService(mockRepo, 'embedding');
    expect(status.status).toBe('running');
    expect(status.pid).toBe(12345);
    expect(mockSpawn).toHaveBeenCalled();
    expect(mockRepo.upsert).toHaveBeenCalledWith(expect.objectContaining({
      moduleId: 'embedding',
      status: 'running',
      startedAt: expect.any(Date),
    }));
  });

  it('delegates MinerU ownership to its dedicated manager without starting Docker', async () => {
    mockRepo.get.mockResolvedValue({
      moduleId: 'mineru',
      status: 'installed',
      mode: 'local',
      processType: 'docker',
      gpuRequired: true,
    });
    mockExecFile.mockImplementation((cmd, args, opts, cb) => cb(null, 'Container Started', ''));
    const sup = getModelSupervisor();
    const status = await sup.startService(mockRepo, 'mineru');
    expect(status.status).toBe('error');
    expect(status.error).toMatch(/managed by mineru-local-manager/);
    expect(mockExecFile).not.toHaveBeenCalled();
    expect(mockSpawn).not.toHaveBeenCalled();
    expect(mockRepo.upsert).not.toHaveBeenCalled();
  });

  it('stopService stops running subprocess', async () => {
    mockSpawn.mockReturnValue({
      pid: 999,
      on: vi.fn(),
      stdout: { on: vi.fn() },
      stderr: { on: vi.fn() },
      kill: vi.fn(),
    });
    const sup = getModelSupervisor();
    // Pretend it's running
    (sup as any).running.set('embedding', { pid: 999, port: 11435, process: { kill: vi.fn() }, repo: mockRepo });
    await sup.stopService('embedding');
    expect(mockRepo.upsert).toHaveBeenCalledWith(expect.objectContaining({
      moduleId: 'embedding',
      status: 'installed', // back to installed (not running)
    }));
  });

  it('ASR envExtras passes WHISPER_DEVICE env override taking precedence over gpuRequired', async () => {
    process.env.WHISPER_DEVICE = 'cpu';
    process.env.WHISPER_DEVICE_ID = '6';
    process.env.WHISPER_BACKEND = 'openai-whisper';
    process.env.WHISPER_MODEL_SIZE = 'base';
    mockRepo.get.mockResolvedValue({
      moduleId: 'asr',
      status: 'installed',
      mode: 'local',
      processType: 'subprocess',
      gpuRequired: true, // gpuRequired says cuda, but env override says cpu
    });
    mockSpawn.mockReturnValue({
      pid: 222,
      on: vi.fn(),
      stdout: { on: vi.fn() },
      stderr: { on: vi.fn() },
    });
    const sup = getModelSupervisor();
    await sup.startService(mockRepo, 'asr');
    const spawnCall = mockSpawn.mock.calls[0];
    const env = spawnCall[2].env;
    expect(env.WHISPER_DEVICE).toBe('cpu'); // env override wins
    expect(env.WHISPER_DEVICE_ID).toBe('6');
    expect(env.WHISPER_BACKEND).toBe('openai-whisper');
    expect(env.WHISPER_MODEL_SIZE).toBe('base');
    delete process.env.WHISPER_DEVICE;
    delete process.env.WHISPER_DEVICE_ID;
    delete process.env.WHISPER_BACKEND;
    delete process.env.WHISPER_MODEL_SIZE;
  });

  it('ASR envExtras falls back to gpuRequired when env not set', async () => {
    delete process.env.WHISPER_DEVICE;
    delete process.env.WHISPER_DEVICE_ID;
    delete process.env.WHISPER_BACKEND;
    delete process.env.WHISPER_MODEL_SIZE;
    mockRepo.get.mockResolvedValue({
      moduleId: 'asr',
      status: 'installed',
      mode: 'local',
      processType: 'subprocess',
      gpuRequired: true,
    });
    mockSpawn.mockReturnValue({
      pid: 333,
      on: vi.fn(),
      stdout: { on: vi.fn() },
      stderr: { on: vi.fn() },
    });
    const sup = getModelSupervisor();
    await sup.startService(mockRepo, 'asr');
    const env = mockSpawn.mock.calls[0][2].env;
    expect(env.WHISPER_DEVICE).toBe('cuda'); // inferred from gpuRequired
    expect(env.WHISPER_DEVICE_ID).toBe('0'); // default
  });

  it('embedding envExtras passes EMBEDDING_DEVICE env override', async () => {
    process.env.EMBEDDING_DEVICE = 'cuda';
    process.env.EMBEDDING_DEVICE_ID = '5';
    mockRepo.get.mockResolvedValue({
      moduleId: 'embedding',
      status: 'installed',
      mode: 'local',
      processType: 'subprocess',
      gpuRequired: false, // gpuRequired says cpu, but env override says cuda
      weightsPath: 'data/models/bge-m3',
    });
    mockSpawn.mockReturnValue({
      pid: 444,
      on: vi.fn(),
      stdout: { on: vi.fn() },
      stderr: { on: vi.fn() },
    });
    const sup = getModelSupervisor();
    await sup.startService(mockRepo, 'embedding');
    const env = mockSpawn.mock.calls[0][2].env;
    expect(env.EMBEDDING_DEVICE).toBe('cuda'); // env override wins
    expect(env.EMBEDDING_DEVICE_ID).toBe('5');
    delete process.env.EMBEDDING_DEVICE;
    delete process.env.EMBEDDING_DEVICE_ID;
  });
});
