// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { packageDisplayLabel, packagePluginReason } from './packagePresentation.js';

test('package selector labels distinguish display names from stable ids', () => {
  assert.equal(
    packageDisplayLabel({ name: '知识包示例', id: 'knowledge_package_demo' }),
    '知识包示例（knowledge_package_demo）',
  );
  assert.equal(
    packageDisplayLabel({
      name: 'knowledge_package_demo',
      id: 'knowledge_package_demo',
    }),
    'knowledge_package_demo',
  );
  assert.equal(packageDisplayLabel({ id: 'knowledge_package_demo' }), 'knowledge_package_demo');
});

test('plugin reason is shown only when some operations cannot run', () => {
  const withStatus = (state, reason) => ({
    id: 'knowledge_package_demo',
    plugin_status: { state, reason_code: state, reason, extensions: [] },
  });

  assert.equal(packagePluginReason(withStatus('partial', '1 个操作契约无效')), '1 个操作契约无效');
  assert.equal(
    packagePluginReason(withStatus('unavailable', '1 个操作所需的插件能力（solver_workflow）未启用')),
    '1 个操作所需的插件能力（solver_workflow）未启用',
  );
  assert.equal(packagePluginReason(withStatus('stale', '插件已更新，待重新校验')), '插件已更新，待重新校验');
  assert.equal(packagePluginReason(withStatus('pending', '插件校验待执行')), '插件校验待执行');
});

test('plugin reason is empty for healthy, plugin-free or older payloads', () => {
  assert.equal(packagePluginReason({ plugin_status: { state: 'ok', reason: '' } }), '');
  assert.equal(packagePluginReason({ plugin_status: { state: 'not_required', reason: 'ignored' } }), '');
  assert.equal(packagePluginReason({ id: 'knowledge_package_demo' }), '');
  assert.equal(packagePluginReason({ plugin_status: null }), '');
  assert.equal(packagePluginReason({ plugin_status: 'partial' }), '');
  assert.equal(packagePluginReason(null), '');
  assert.equal(packagePluginReason({ plugin_status: { state: 'partial', reason: '  ' } }), '');
});
