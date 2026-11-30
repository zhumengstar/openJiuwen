// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';

process.env.MINERU_HEALTH_TIMEOUT_MS = '1';

const mockExecFile = vi.fn();
vi.mock('node:child_process', () => ({
  execFile: (...args: any[]) => mockExecFile(...args),
}));

vi.mock('node:util', () => ({
  promisify: (fn: (...args: any[]) => void) =>
    (...args: any[]) =>
      new Promise((resolve, reject) => {
        fn(...args, (err: Error | null, stdout?: string, stderr?: string) => {
          if (err) { reject(err); } else { resolve({ stdout, stderr }); }
        });
      }),
}));

import {
  getMinerULocalStatus,
  startMinerULocalContainer,
  stopMinerULocalContainer,
} from '../src/server/mineru-local-manager.ts';

interface DockerOutputs {
  ps?: string;
  imageExists?: boolean;
  upFails?: boolean;
}

function mockDockerCommands(outputs: DockerOutputs = {}) {
  const imageExists = outputs.imageExists ?? true;
  mockExecFile.mockImplementation((cmd: string, args: string[], _opts: unknown, cb: any) => {
    if (cmd === 'docker' && args[0] === '--version') {
      cb(null, 'Docker version 24', '');
      return;
    }
    if (cmd === 'docker' && args[0] === 'compose' && args[1] === 'version') {
      cb(null, 'Docker Compose version v2', '');
      return;
    }
    if (cmd === 'docker' && args[0] === 'image' && args[1] === 'inspect') {
      if (imageExists) {
        cb(null, '[]', '');
      } else {
        cb(new Error('No such image'));
      }
      return;
    }
    if (args.includes('ps')) {
      cb(null, outputs.ps ?? '', '');
      return;
    }
    if (args.includes('up')) {
      if (outputs.upFails) {
        cb(new Error('compose build failed'));
      } else {
        cb(null, 'Container Started', '');
      }
      return;
    }
    if (args.includes('stop')) {
      cb(null, '', '');
      return;
    }
    cb(new Error(`Unexpected command: ${cmd} ${args.join(' ')}`));
  });
}

function findCommand(predicate: (args: string[]) => boolean) {
  return mockExecFile.mock.calls.find(([cmd, args]: [string, string[]]) =>
    cmd === 'docker' && predicate(args),
  );
}

beforeEach(() => {
  mockExecFile.mockReset();
  mockDockerCommands();
  vi.stubGlobal('fetch', vi.fn(async () => new Response('{}', { status: 200 })));
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('getMinerULocalStatus', () => {
  it('returns unavailable when Docker is missing', async () => {
    mockExecFile.mockImplementation((_cmd: string, _args: string[], _opts: unknown, cb: any) => {
      cb(new Error('not found'));
    });

    const info = await getMinerULocalStatus();

    expect(info.status).toBe('unavailable');
    expect(info.error).toBe('Docker not available');
  });

  it('returns running only when the container and health endpoint are healthy', async () => {
    const previousDevice = process.env.MINERU_DEVICE;
    process.env.MINERU_DEVICE = 'cuda';
    try {
      mockDockerCommands({
        ps: JSON.stringify({ Id: 'xyz', State: 'running' }),
      });
      const info = await getMinerULocalStatus();

      expect(info.status).toBe('running');
      expect(info.containerId).toBe('xyz');
      expect(info.device).toBe('cuda');
      expect(fetch).toHaveBeenCalledWith(expect.stringContaining('/health'), expect.anything());
    } finally {
      if (previousDevice === undefined) {
        delete process.env.MINERU_DEVICE;
      } else {
        process.env.MINERU_DEVICE = previousDevice;
      }
    }
  });

  it('returns error when a running container fails its health check', async () => {
    mockDockerCommands({
      ps: JSON.stringify({ Id: 'xyz', State: 'running' }),
    });
    vi.stubGlobal('fetch', vi.fn(async () => new Response('unhealthy', { status: 500 })));

    const info = await getMinerULocalStatus();

    expect(info.status).toBe('error');
    expect(info.error).toContain('health check failed');
  });
});

describe('startMinerULocalContainer', () => {
  it('uses the verified 0.7.6 GPU image without rebuilding when it exists', async () => {
    const info = await startMinerULocalContainer(true);
    const upCall = findCommand((args) => args.includes('up'));

    expect(info.status).toBe('running');
    expect(info.device).toBe('cuda');
    expect(upCall).toBeDefined();
    expect(upCall![2].env.MINERU_IMAGE).toBe('da/mineru:0.7.6-gpu');
    expect(upCall![1]).not.toContain('--build');
    expect(upCall![2].env.MINERU_DEVICE).toBe('cuda');
    expect(upCall![2].env.MINERU_IMAGE).toBe('da/mineru:0.7.6-gpu');
  });

  it('builds once when the CPU image is missing', async () => {
    mockDockerCommands({ imageExists: false });

    const info = await startMinerULocalContainer(false);
    const upCall = findCommand((args) => args.includes('up'));

    expect(info.status).toBe('running');
    expect(info.device).toBe('cpu');
    expect(upCall![2].env.MINERU_IMAGE).toBe('da/mineru:0.7.6-cpu');
    expect(upCall![1]).toContain('--build');
  });

  it('returns an error when Compose cannot start the service', async () => {
    mockDockerCommands({ upFails: true });

    const info = await startMinerULocalContainer(false);

    expect(info.status).toBe('error');
    expect(info.error).toBe('compose build failed');
  });
});

describe('stopMinerULocalContainer', () => {
  it('calls docker compose stop for the mineru service', async () => {
    const info = await stopMinerULocalContainer();

    expect(info.status).toBe('stopped');
    expect(findCommand((args) => args.includes('stop'))![1]).toContain('mineru');
  });
});
