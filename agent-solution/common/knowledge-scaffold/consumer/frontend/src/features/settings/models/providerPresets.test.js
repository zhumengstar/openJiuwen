// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { applyProviderPreset, MODEL_PROVIDERS } from './providerPresets.js';

test('provider selection fills and replaces known preset URLs', () => {
  assert.equal(
    applyProviderPreset({ base_url: '' }, 'deepseek').base_url,
    MODEL_PROVIDERS.deepseek.baseUrl,
  );
  assert.equal(
    applyProviderPreset(
      { base_url: MODEL_PROVIDERS.deepseek.baseUrl },
      'glm',
    ).base_url,
    MODEL_PROVIDERS.glm.baseUrl,
  );
  assert.equal(
    applyProviderPreset(
      { base_url: MODEL_PROVIDERS.glm.baseUrl },
      'openai_compatible',
    ).base_url,
    '',
  );
});

test('provider selection preserves a manually entered compatible endpoint', () => {
  const customUrl = 'https://gateway.example.com/v1';
  assert.equal(
    applyProviderPreset({ base_url: customUrl }, 'deepseek').base_url,
    customUrl,
  );
});
