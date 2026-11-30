// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import { observabilityEntryVisible } from './entry.js';

const readSource = (path) => readFileSync(new URL(path, import.meta.url), 'utf8');
const relativeImports = (source) =>
  [...source.matchAll(/(?:from|import\()\s*'(?<specifier>\.[^']+)'/g)].map((match) => match.groups.specifier);

test('the navigation entry is shown only when collection is known to be on', () => {
  const everyone = () => true;
  const enabled = { loaded: true, enabled: true, error: '' };
  assert.equal(observabilityEntryVisible(everyone, enabled), true);
  assert.equal(observabilityEntryVisible(everyone, { ...enabled, enabled: false }), false);
  assert.equal(observabilityEntryVisible(everyone, { loaded: false, enabled: false }), false, 'unknown status');
  assert.equal(observabilityEntryVisible(() => false, enabled), false);
  assert.equal(observabilityEntryVisible(undefined, enabled), false);
  assert.equal(
    observabilityEntryVisible(everyone, { ...enabled, error: '读取观测状态失败' }),
    true,
    'a failed re-read keeps the last known state',
  );
});

test('the app shell only loads the small entry module eagerly', () => {
  const appShell = readSource('../../app/AppShell.jsx');
  assert.match(appShell, /from '\.\.\/features\/observability';/);
  assert.doesNotMatch(appShell, /features\/observability\/(?:hooks|model|index)/);
  assert.match(appShell, /const showObservability = observabilityEntryVisible\(can, observabilityStatus\);/);
  assert.match(appShell, /\{showObservability &&\s*navBtn\('observability'/);

  assert.deepEqual(relativeImports(readSource('./entry.js')), ['../../shared/api/auth.js', './api.js']);
  const index = readSource('./index.js');
  assert.deepEqual(
    relativeImports(index).sort(),
    ['./ObservabilityFeature.jsx', './ObservabilitySettingsPanel.jsx', './entry.js'],
  );
  assert.match(index, /lazy\(\(\) => import\('\.\/ObservabilityFeature\.jsx'\)\)/);
  assert.match(index, /lazy\(\(\) => import\('\.\/ObservabilitySettingsPanel\.jsx'\)\)/);
});
