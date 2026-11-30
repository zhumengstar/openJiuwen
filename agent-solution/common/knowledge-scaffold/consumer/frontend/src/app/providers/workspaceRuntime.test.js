// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { clearWorkspaceRuntime } from './workspaceRuntime.js';

test('workspace switch clears streams, message caches and session state', () => {
  const calls = [];
  clearWorkspaceRuntime({
    streamManager: {
      clearAllCaches: () => calls.push('clear-caches'),
    },
    chat: {
      resetSessionsState: () => calls.push('reset-sessions'),
    },
  });

  assert.deepEqual(calls, ['clear-caches', 'reset-sessions']);
});
