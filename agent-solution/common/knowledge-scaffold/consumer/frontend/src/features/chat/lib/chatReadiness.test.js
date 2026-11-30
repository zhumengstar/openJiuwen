// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import test from 'node:test';
import assert from 'node:assert/strict';
import { getChatReadiness, resolveAvailableModelId } from './chatReadiness.js';
import { getChatDataSourceStatus } from './chatDataSourceStatus.js';
const ready = {
  workspaceReady: true, modelAvailable: true,
  dataSourceStatus: getChatDataSourceStatus(null)
};
test('no model blocks sending and offers configuration only to administrators', () => {
  for (const canConfigureModel of [true, false]) {
    const status = getChatReadiness({ ...ready, modelAvailable: false, canConfigureModel });
    assert.equal(status.canSend, false);
    assert.equal(status.kicker, '模型尚未就绪');
    assert.equal(status.action, canConfigureModel ? 'configure-model' : 'retry-models');
  }
});
test('loading and failed dependencies cannot advertise readiness', () => {
  for (const state of [{ workspaceReady: false }, { modelsLoading: true },
    { modelsError: true }, { ontologiesLoading: true }, { ontologiesError: 'failed' }]) {
    assert.equal(getChatReadiness({ ...ready, ...state }).canSend, false);
  }
});
test('models error has a retry action and outranks missing-model state', () => {
  assert.equal(getChatReadiness({ ...ready, modelsError: true, modelAvailable: false }).action, 'retry-models');
});
test('missing business data does not block knowledge-only questions', () => {
  const status = getChatReadiness({
    ...ready, dataSourceStatus:
    getChatDataSourceStatus({ business_data: { configured: false, ready: false } })
  });
  assert.equal(status.canSend, true);
  assert.equal(status.action, 'configure-data');
});
test('available model and loaded knowledge preserve ready state', () => {
  assert.equal(getChatReadiness(ready).canSend, true);
});

test('new chats recover from removed preferences and invalid defaults', () => {
  const profiles = [{ id: 'synthetic-first' }, { id: 'synthetic-default' }];
  assert.equal(resolveAvailableModelId({
    profiles, preferredId: 'synthetic-first', defaultId: 'synthetic-default'
  }), 'synthetic-first');
  assert.equal(resolveAvailableModelId({
    profiles, preferredId: 'removed', defaultId: 'synthetic-default'
  }), 'synthetic-default');
  assert.equal(resolveAvailableModelId({ profiles, preferredId: 'removed', defaultId: 'removed' }), 'synthetic-first');
  assert.equal(resolveAvailableModelId({ profiles: [], preferredId: 'removed' }), '');
});

test('unavailable locked models explain why historical sessions cannot send', () => {
  const status = getChatReadiness({ ...ready, modelAvailable: false, lockedModelUnavailable: true });
  assert.equal(status.canSend, false);
  assert.equal(status.kicker, '当前会话模型不可用');
  assert.equal(status.action, 'retry-models');
});
