// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// Task 9: module_states integration with capability-dispatcher
// =============================================================================
// Verifies that transcribeAudio() reads from module_states to determine the
// effective ASR mode (disabled / local / remote) instead of using the old
// hardcoded local-first priority.
// =============================================================================

import { describe, it, expect, vi, beforeAll, afterAll, beforeEach } from 'vitest';
import { getPool, closePool } from '../src/store/pg.ts';
import { PgModuleStatesRepo, MODULE_IDS } from '../src/store/repos/module-states.ts';
import type { ModuleState } from '../src/store/repos/module-states.ts';
import { getRepos, resetRepos } from '../src/store/repos/index.ts';

// Mock global.fetch for the remote ASR test path.
const fetchMock = vi.fn();
global.fetch = fetchMock as any;

import { ASRConfigurationError, CapabilityDispatcher } from '../src/models/capability-dispatcher.ts';

describe('module_states integration with capability-dispatcher', () => {
  let repo: PgModuleStatesRepo;
  let dispatcher: CapabilityDispatcher;
  let originalModuleStates: ModuleState[] = [];
  let originalProviderSettings: any = null;

  beforeAll(async () => {
    const pool = await getPool();
    repo = new PgModuleStatesRepo(pool);
    dispatcher = new CapabilityDispatcher();
    originalModuleStates = await repo.list();
    const repos = await getRepos();
    originalProviderSettings = structuredClone(await repos.settings.getProviderSettings());
  });

  afterAll(async () => {
    for (const id of MODULE_IDS) {
      try { await repo.delete(id); } catch { /* ignore */ }
    }
    // Restore the complete pre-test snapshot. Deleting every module row or only
    // removing the test provider would destroy existing deployments' defaults.
    try {
      const repos = await getRepos();
      for (const state of originalModuleStates) {
        await repo.upsert(state);
      }
      if (originalProviderSettings) {
        await repos.settings.saveProviderSettings(originalProviderSettings);
      }
      resetRepos();
    } catch { /* ignore */ }
    await closePool();
  });

  beforeEach(async () => {
    for (const id of MODULE_IDS) {
      try { await repo.delete(id); } catch { /* ignore */ }
    }
    if (originalProviderSettings) {
      const repos = await getRepos();
      await repos.settings.saveProviderSettings(structuredClone(originalProviderSettings));
      resetRepos();
    }
    fetchMock.mockReset();
  });

  it('throws when ASR module is disabled (no module_states row)', async () => {
    // No upsert — module is effectively disabled
    await expect(
      dispatcher.transcribeAudio(new ArrayBuffer(8), 'test.wav'),
    ).rejects.toMatchObject({
      name: 'ASRConfigurationError',
      message: expect.stringMatching(/disabled/i),
    });
  });

  it('classifies a missing remote ASR provider as a configuration error', async () => {
    await repo.upsert({ moduleId: 'asr', status: 'installed', mode: 'remote' });
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    settings.defaults.audio_transcribe = '';
    await repos.settings.saveProviderSettings(settings);
    resetRepos();

    await expect(
      dispatcher.transcribeAudio(new ArrayBuffer(8), 'test.wav'),
    ).rejects.toBeInstanceOf(ASRConfigurationError);
  });

  it('reports an explicitly bound custom OpenAI ASR provider as capable', async () => {
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    settings.providers.push({
      id: 'custom-asr-capability-test',
      name: 'Custom ASR capability test',
      type: 'openai-compatible',
      registryId: 'custom_openai',
      endpoint: 'https://api.example.com/v1',
      apiKey: 'test-key',
      model: 'whisper-1',
      maxTokens: 0,
      supportsToolUse: false,
      enabled: true,
    });
    settings.defaults.audio_transcribe = 'custom-asr-capability-test';
    await repos.settings.saveProviderSettings(settings);
    resetRepos();

    await expect(dispatcher.getSystemCapabilities()).resolves.toMatchObject({
      audioTranscription: true,
    });
  });

  it('throws when ASR mode=local but status is not running', async () => {
    await repo.upsert({ moduleId: 'asr', status: 'installed', mode: 'local' });
    await expect(
      dispatcher.transcribeAudio(new ArrayBuffer(8), 'test.wav'),
    ).rejects.toThrow(/start it in Settings/i);
  });

  it('calls remote ASR provider when mode=remote', async () => {
    // Configure a remote ASR provider in settings
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    const remoteProvider = {
      id: 'remote-whisper-test',
      name: 'Remote Whisper (test)',
      type: 'openai-compatible',
      endpoint: 'https://api.example.com/v1',
      apiKey: 'sk-test-key',
      model: 'whisper-1',
      maxTokens: 0,
      supportsToolUse: false,
      enabled: true,
    };
    const existingIdx = settings.providers.findIndex((p: any) => p.id === 'remote-whisper-test');
    if (existingIdx >= 0) {
      settings.providers[existingIdx] = remoteProvider;
    } else {
      settings.providers.push(remoteProvider);
    }
    settings.defaults.audio_transcribe = 'remote-whisper-test';
    await repos.settings.saveProviderSettings(settings);

    // Reset cached repos so resolveProvider() picks up the new settings
    resetRepos();

    await repo.upsert({
      moduleId: 'asr',
      status: 'not_installed',
      mode: 'remote',
    });

    // Mock fetch to return a successful transcription response
    fetchMock.mockResolvedValueOnce({
      ok: true,
      json: async () => ({ text: 'hello world', language: 'en', duration: 5.0 }),
      text: async () => '',
    });

    const result = await dispatcher.transcribeAudio(new ArrayBuffer(8), 'test.wav');
    expect(result.text).toBe('hello world');
    expect(result.language).toBe('en');
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // Verify the fetch URL includes the audio/transcriptions endpoint
    const callArgs = fetchMock.mock.calls[0];
    expect(String(callArgs[0])).toContain('/audio/transcriptions');
  });

  it('retries remote ASR once without response_format when the provider returns an empty 400', async () => {
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    const remoteProvider = {
      id: 'remote-whisper-test',
      name: 'Remote Whisper (test)',
      type: 'openai-compatible',
      endpoint: 'https://api.example.com/v1',
      apiKey: 'sk-test-key',
      model: 'Qwen/Qwen3-ASR-1.7B',
      maxTokens: 0,
      supportsToolUse: false,
      enabled: true,
    };
    const existingIdx = settings.providers.findIndex((p: any) => p.id === 'remote-whisper-test');
    if (existingIdx >= 0) {
      settings.providers[existingIdx] = remoteProvider;
    } else {
      settings.providers.push(remoteProvider);
    }
    settings.defaults.audio_transcribe = 'remote-whisper-test';
    await repos.settings.saveProviderSettings(settings);
    resetRepos();

    await repo.upsert({
      moduleId: 'asr',
      status: 'not_installed',
      mode: 'remote',
    });

    fetchMock
      .mockResolvedValueOnce({
        ok: false,
        status: 400,
        text: async () => '',
      })
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ text: 'transcribed fallback', language: 'en', duration: 4 }),
      });

    const result = await dispatcher.transcribeAudio(new ArrayBuffer(8), 'test.wav');

    expect(result.text).toBe('transcribed fallback');
    expect(fetchMock).toHaveBeenCalledTimes(2);

    const firstForm = fetchMock.mock.calls[0][1].body as FormData;
    const retryForm = fetchMock.mock.calls[1][1].body as FormData;
    expect(firstForm.get('response_format')).toBe('verbose_json');
    expect(retryForm.get('response_format')).toBeNull();
    expect(retryForm.get('model')).toBe('Qwen/Qwen3-ASR-1.7B');
  });
});
