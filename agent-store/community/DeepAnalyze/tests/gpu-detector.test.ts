// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, it, expect, vi, beforeEach } from 'vitest';
import { execFile } from 'node:child_process';
import { detectGpu, parseNvidiaSmi, parseNpuSmi, classifyGpuTier } from '../src/server/gpu-detector.ts';

// Mock execFile
vi.mock('node:child_process', () => ({
  execFile: vi.fn(),
}));

// Mock promisify to preserve execFile callback signature (err, stdout, stderr)
vi.mock('node:util', () => ({
  promisify: (fn: (...args: any[]) => void) =>
    (...args: any[]) =>
      new Promise((resolve, reject) => {
        fn(...args, (err: Error | null, stdout?: string, stderr?: string) => {
          if (err) reject(err);
          else resolve({ stdout, stderr });
        });
      }),
}));

describe('classifyGpuTier', () => {
  it('returns none for 0 VRAM', () => {
    expect(classifyGpuTier(0, false)).toBe('none');
  });
  it('returns none when no nvidia', () => {
    expect(classifyGpuTier(8000, false)).toBe('none');
  });
  it('returns low for < 8GB nvidia', () => {
    expect(classifyGpuTier(4096, true)).toBe('low');
    expect(classifyGpuTier(8191, true)).toBe('low');
  });
  it('returns high for >= 8GB nvidia', () => {
    expect(classifyGpuTier(8192, true)).toBe('high');
    expect(classifyGpuTier(24576, true)).toBe('high');
  });
  it('returns high for Ascend NPU with >= 8GB HBM', () => {
    expect(classifyGpuTier(0, false, 65536, true)).toBe('high');
    expect(classifyGpuTier(0, false, 8192, true)).toBe('high');
  });
  it('returns low for Ascend NPU with < 8GB HBM', () => {
    expect(classifyGpuTier(0, false, 4096, true)).toBe('low');
  });
  it('returns none when no accelerator', () => {
    expect(classifyGpuTier(0, false, 0, false)).toBe('none');
  });
});

describe('parseNvidiaSmi', () => {
  it('parses typical nvidia-smi output', () => {
    const sample = 'NVIDIA GeForce RTX 4090, 24576 MiB, 12.4\n';
    const info = parseNvidiaSmi(sample);
    expect(info.deviceName).toBe('NVIDIA GeForce RTX 4090');
    expect(info.vramMB).toBe(24576);
    expect(info.cudaVersion).toBe('12.4');
  });
  it('returns null on malformed output', () => {
    expect(parseNvidiaSmi('garbage')).toBeNull();
  });
});

describe('parseNpuSmi', () => {
  it('parses typical npu-smi info output', () => {
    const sample = [
      '+------------------------------------------------------------------------------------------------+',
      '| npu-smi 24.1.0.3                 Version: 24.1.0.3                                             |',
      '+---------------------------+---------------+----------------------------------------------------+',
      '| NPU   Name                | Health        | Power(W)    Temp(C)           Hugepages-Usage(page)|',
      '| Chip                      | Bus-Id        | AICore(%)   Memory-Usage(MB)  HBM-Usage(MB)        |',
      '+===========================+===============+====================================================+',
      '| 0     910B3               | OK            | 102.8       51                0    / 0             |',
      '| 0                         | 0000:C1:00.0  | 0           0    / 0          3408 / 65536         |',
      '+===========================+===============+====================================================+',
    ].join('\n');
    const info = parseNpuSmi(sample);
    expect(info).not.toBeNull();
    expect(info!.npuName).toBe('910B3');
    expect(info!.hbmMB).toBe(65536);
  });
  it('returns null on malformed output', () => {
    expect(parseNpuSmi('garbage')).toBeNull();
  });
  it('returns null when no HBM value found', () => {
    const sample = '| 0     910B3               | OK            |';
    expect(parseNpuSmi(sample)).toBeNull();
  });
});

describe('detectGpu', () => {
  beforeEach(() => vi.clearAllMocks());

  it('returns none when no accelerator available', async () => {
    (execFile as any).mockImplementation((cmd, args, opts, cb) => {
      cb(new Error('not found'));
    });
    const info = await detectGpu();
    expect(info.tier).toBe('none');
    expect(info.hasNvidia).toBe(false);
    expect(info.hasAscend).toBe(false);
  });

  it('detects high-tier NVIDIA GPU', async () => {
    (execFile as any).mockImplementation((cmd, args, opts, cb) => {
      if (cmd === 'nvidia-smi') {
        cb(null, 'NVIDIA GeForce RTX 4090, 24576 MiB, 12.4\n', '');
      } else {
        cb(new Error('not found'));
      }
    });
    const info = await detectGpu();
    expect(info.tier).toBe('high');
    expect(info.hasNvidia).toBe(true);
    expect(info.hasAscend).toBe(false);
    expect(info.vramMB).toBe(24576);
    expect(info.hbmMB).toBe(0);
  });

  it('detects low-tier NVIDIA GPU', async () => {
    (execFile as any).mockImplementation((cmd, args, opts, cb) => {
      if (cmd === 'nvidia-smi') {
        cb(null, 'NVIDIA T4, 4096 MiB, 12.0\n', '');
      } else {
        cb(new Error('not found'));
      }
    });
    const info = await detectGpu();
    expect(info.tier).toBe('low');
    expect(info.hasNvidia).toBe(true);
  });

  it('detects high-tier Ascend NPU when nvidia-smi unavailable', async () => {
    const npuSmiOutput = [
      '+------------------------------------------------------------------------------------------------+',
      '| npu-smi 24.1.0.3                 Version: 24.1.0.3                                             |',
      '+===========================+===============+====================================================+',
      '| 0     910B3               | OK            | 102.8       51                0    / 0             |',
      '| 0                         | 0000:C1:00.0  | 0           0    / 0          3408 / 65536         |',
      '+===========================+===============+====================================================+',
    ].join('\n');
    (execFile as any).mockImplementation((cmd, args, opts, cb) => {
      if (cmd === 'nvidia-smi') {
        cb(new Error('command not found'));
      } else if (cmd === 'npu-smi') {
        cb(null, npuSmiOutput, '');
      } else {
        cb(new Error('not found'));
      }
    });
    const info = await detectGpu();
    expect(info.tier).toBe('high');
    expect(info.hasNvidia).toBe(false);
    expect(info.hasAscend).toBe(true);
    expect(info.hbmMB).toBe(65536);
    expect(info.vramMB).toBe(0);
    expect(info.npuName).toBe('910B3');
    expect(info.deviceName).toBe('910B3');
  });
});
