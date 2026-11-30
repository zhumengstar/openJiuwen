// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { CONFIG_CENTER_SCOPES } from './configCenterScopes.js';

test('personal settings does not duplicate the model pool entry', () => {
  assert.equal(
    CONFIG_CENTER_SCOPES.personal.sections.some(
      (section) => section.id === 'models',
    ),
    false,
  );
  assert.equal(
    CONFIG_CENTER_SCOPES.global.sections.some(
      (section) => section.id === 'llm' && section.name === '模型池',
    ),
    true,
  );
});

test('run observability is configured once, globally and by administrators only', () => {
  const globalSections = CONFIG_CENTER_SCOPES.global.sections;
  const workspaceSectionIds = CONFIG_CENTER_SCOPES.workspace.sections.map(({ id }) => id);
  const observability = globalSections.find(({ id }) => id === 'observability');

  assert.equal(observability?.name, '运行观测');
  assert.equal(observability?.adminOnly, true);
  assert.equal(globalSections.some(({ id }) => id === 'platform'), false);
  assert.equal(globalSections.some(({ id }) => id === 'system'), true);
  assert.equal(workspaceSectionIds.includes('wsobs'), false);
  assert.equal(workspaceSectionIds.includes('conn'), false);
  assert.equal(workspaceSectionIds.includes('bind'), false);
});
