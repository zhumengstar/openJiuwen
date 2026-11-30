// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const currentDir = dirname(fileURLToPath(import.meta.url));
const panelSource = readFileSync(join(currentDir, 'EvidencePanel.jsx'), 'utf8');
const chatCssSource = readFileSync(join(currentDir, '../chat.css'), 'utf8');

// Labels, counts and provider evidence filtering are covered behaviourally in
// evidencePresentation.test.js; these checks only pin the delegation.
test('evidence panel delegates state, kind and footer rules to presentation helpers', () => {
  assert.equal(panelSource.includes('provider_query'), false);
  assert.equal(/grounding_status\s*===\s*['"]grounded['"]/u.test(panelSource), false);
  assert.equal(/\.filter\(\s*\(?hit\)?\s*=>\s*hit\.grounding_status/u.test(panelSource), false);
  assert.match(panelSource, /from\s+['"]\.\.\/lib\/evidencePresentation['"]/u);
  for (const helper of [
    'evidenceStateLabel',
    'groundedFooterText',
    'turnEvidenceStatusText',
    'runtimeKindLabel',
    'evidenceRecordStatus',
    'runtimeDetailLabels',
  ]) {
    assert.match(panelSource, new RegExp(`\\b${helper}\\(`, 'u'), helper);
  }
  assert.match(panelSource, /=\s*providerEvidenceLines\(\s*record\s*\)/u);
});

test('failed runtime rows use literal classes that the CSS selector check can reach', () => {
  assert.match(
    panelSource,
    /className=\{`turn-evidence-row-state \$\{[^}]*\?\s*'failed'\s*:\s*''\s*\}`\}/u,
  );
  assert.match(panelSource, /className="turn-evidence-failed-count"/u);
  assert.match(chatCssSource, /\.turn-evidence-row-state\.failed\s*\{[^}]*var\(--crit\)/u);
  assert.match(chatCssSource, /\.turn-evidence-failed-count\s+b\s*\{[^}]*var\(--crit\)/u);
});

test('execution details use kind-dependent labels and plain-text provider evidence', () => {
  for (const field of ['subject', 'provider', 'time']) {
    assert.match(panelSource, new RegExp(`<dt>\\{\\s*detailLabels\\.${field}\\s*\\}</dt>`, 'u'), field);
  }
  assert.match(panelSource, /providerEvidence\.map\(\s*\(\s*line\s*,\s*index\s*\)\s*=>\s*\(\s*<code\b/u);
  assert.match(panelSource, /业务查询与计算执行结果固化后的 Runtime Fact 回执/u);
  assert.match(panelSource, /涉及本体、业务查询或计算执行时/u);
});
