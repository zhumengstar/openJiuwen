// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const source = readFileSync(new URL('./ModelPoolPanel.jsx', import.meta.url), 'utf8');

test('L1 model pool separates global and current-user models into tabs', () => {
  assert.equal(source.includes("{ id: 'global', label: '全局模型池' }"), true);
  assert.equal(source.includes("{ id: 'personal', label: '个人模型池' }"), true);
  assert.equal(source.includes('<GlobalModelsPanel canEdit={canEdit}'), true);
  assert.equal(source.includes('<PersonalModelsPanel />'), true);
  assert.equal(source.includes('ariaLabel="切换模型池"'), true);
});
