// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({
  mineruParse: vi.fn(),
  settingsGet: vi.fn(),
  sharp: vi.fn(),
}));

vi.mock('../src/store/repos/index.js', () => ({
  getRepos: vi.fn(async () => ({
    settings: {
      get: mocks.settingsGet,
    },
  })),
}));

vi.mock('../src/services/document-processors/mineru-processor.js', () => ({
  MinerUProcessor: class {
    canHandle(fileType: string): boolean {
      return ['pdf', 'docx', 'pptx', 'png', 'jpg', 'jpeg'].includes(fileType);
    }

    getStepLabel(): string {
      return 'mineru_parsing';
    }

    parse(filePath: string, options?: Record<string, unknown>) {
      return options === undefined
        ? mocks.mineruParse(filePath)
        : mocks.mineruParse(filePath, options);
    }
  },
}));

vi.mock('../src/models/router.js', () => ({
  ModelRouter: class {
    async initialize(): Promise<void> {
      return undefined;
    }

    getDefaultModelStrict(): null {
      return null;
    }

    getDefaultModel(): null {
      return null;
    }
  },
}));

vi.mock('../src/models/capability-dispatcher.js', () => ({
  CapabilityDispatcher: class {},
}));

vi.mock('../src/models/provider-registry.js', () => ({
  getSupportsVision: vi.fn(() => false),
}));

vi.mock('sharp', () => ({
  default: (...args: unknown[]) => mocks.sharp(...args),
}));

vi.mock('node:fs', () => ({
  readFileSync: vi.fn(() => Buffer.from('image-data')),
  mkdirSync: vi.fn(),
}));

import {
  DEFAULT_STRATEGIES,
  getFileTypeCategory,
} from '../src/services/document-processors/pipeline-strategies.js';
import { PipelineOrchestrator } from '../src/services/document-processors/pipeline-orchestrator.js';
import { ProcessorFactory } from '../src/services/document-processors/processor-factory.js';
import { ImageProcessor } from '../src/services/document-processors/image-processor.js';

describe('Docling offboarding', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    (ProcessorFactory as unknown as { instance: unknown }).instance = null;
    mocks.sharp.mockReturnValue({
      metadata: async () => ({
        width: 10,
        height: 20,
        format: 'png',
      }),
    });
  });

  it('uses MinerU and dedicated processors in default strategies', () => {
    const pipelines = DEFAULT_STRATEGIES.flatMap((strategy) =>
      strategy.pipelines.map((entry) => entry.pipeline),
    );

    expect(pipelines).not.toContain('docling');
    expect(DEFAULT_STRATEGIES.find((strategy) => strategy.fileType === 'pdf')?.pipelines)
      .toEqual([{ pipeline: 'mineru', priority: 1 }]);
    expect(DEFAULT_STRATEGIES.find((strategy) => strategy.fileType === 'image')?.pipelines)
      .toEqual([{ pipeline: 'image', priority: 1 }]);
    expect(getFileTypeCategory('doc')).toBe('doc_legacy');
  });

  it('normalizes historical Docling strategies to supported pipelines', async () => {
    mocks.settingsGet.mockImplementation(async (key: string) => {
      if (key === 'pipeline_strategies') {
        return JSON.stringify([
          { fileType: 'pdf', pipelines: [{ pipeline: 'docling', priority: 1 }] },
          { fileType: 'image', pipelines: [{ pipeline: 'docling', priority: 1 }] },
          { fileType: 'video', pipelines: [{ pipeline: 'docling', priority: 1 }] },
          { fileType: 'text', pipelines: [{ pipeline: 'docling', priority: 1 }] },
        ]);
      }
      if (key === 'mineru_config') {
        return JSON.stringify({ enabled: true });
      }
      return null;
    });

    const orchestrator = new PipelineOrchestrator();
    await orchestrator.initialize();
    const strategies = orchestrator.getStrategies();

    expect(strategies.find((strategy) => strategy.fileType === 'pdf')?.pipelines)
      .toEqual([{ pipeline: 'mineru', priority: 1 }]);
    expect(strategies.find((strategy) => strategy.fileType === 'image')?.pipelines)
      .toEqual([{ pipeline: 'image', priority: 1 }]);
    expect(strategies.find((strategy) => strategy.fileType === 'video')?.pipelines)
      .toEqual([{ pipeline: 'video', priority: 1 }]);
    expect(strategies.find((strategy) => strategy.fileType === 'text')?.pipelines)
      .toEqual([{ pipeline: 'text', priority: 1 }]);
  });

  it('maps historical Docling channels to MinerU backends', async () => {
    mocks.mineruParse.mockResolvedValue({
      text: 'parsed',
      metadata: {},
      success: true,
    });
    const factory = ProcessorFactory.getInstance();

    expect(factory.canParseWithChannel('pdf', 'docling')).toBe(true);
    expect(factory.canParseWithChannel('pdf', 'docling-vlm')).toBe(true);

    await factory.parseWithChannel('/tmp/a.pdf', 'pdf', 'docling');
    await factory.parseWithChannel('/tmp/a.pdf', 'pdf', 'docling-vlm');

    expect(mocks.mineruParse).toHaveBeenNthCalledWith(1, '/tmp/a.pdf', {
      mineruBackend: 'pipeline',
    });
    expect(mocks.mineruParse).toHaveBeenNthCalledWith(2, '/tmp/a.pdf', {
      mineruBackend: 'hybrid-auto-engine',
    });
  });

  it('keeps image parsing successful when MinerU OCR succeeds', async () => {
    mocks.mineruParse.mockResolvedValueOnce({
      text: 'OCR text',
      metadata: {},
      success: true,
    });

    const result = await new ImageProcessor().parse('/tmp/a.png');

    expect(result.success).toBe(true);
    expect(result.text).toContain('OCR text');
    expect(result.metadata.hasOcrText).toBe(true);
    expect(mocks.mineruParse).toHaveBeenCalledWith('/tmp/a.png');
  });

  it('keeps image VLM output when MinerU OCR fails', async () => {
    mocks.mineruParse.mockResolvedValueOnce({
      text: '',
      metadata: {},
      success: false,
      error: 'MinerU unavailable',
    });

    const result = await new ImageProcessor().parse('/tmp/a.png');

    expect(result.success).toBe(true);
    expect(result.text).toContain('图像内容描述');
    expect(result.text).toContain('无OCR文字');
    expect(result.metadata.hasOcrText).toBe(false);
  });
});
