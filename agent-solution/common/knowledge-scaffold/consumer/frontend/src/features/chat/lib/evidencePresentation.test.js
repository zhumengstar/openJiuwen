// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import {
  evidenceCounts,
  evidenceRecordStatus,
  evidenceStateLabel,
  groundedFooterText,
  providerEvidenceLines,
  runtimeDetailLabels,
  runtimeHitUsable,
  runtimeKindLabel,
  turnEvidenceStatusText,
} from './evidencePresentation.js';

const runtimeHit = (extra = {}) => ({
  evidence_id: 'ev_0123456789abcdef0123456789abcdef',
  kind: 'provider_query',
  status: 'success',
  grounding_status: 'grounded',
  ...extra,
});

test('runtime row labels put failure ahead of grounding', () => {
  assert.equal(evidenceStateLabel(runtimeHit({ status: 'failed' }), true), '失败');
  assert.equal(evidenceStateLabel(runtimeHit({ status: 'error' }), true), '失败');
  assert.equal(evidenceStateLabel(runtimeHit({ status: 'canceled' }), true), '已取消');
  assert.equal(evidenceStateLabel(runtimeHit({ status: 'partial' }), true), '部分结果');
  assert.equal(evidenceStateLabel(runtimeHit(), true), 'Grounded');
  assert.equal(evidenceStateLabel(runtimeHit({ kind: undefined }), true), 'Grounded');
  assert.equal(evidenceStateLabel(runtimeHit({ kind: 'script_execution' }), true), '依据已定位');
  assert.equal(evidenceStateLabel(runtimeHit({ grounding_status: 'not_applicable' }), true), '已记录');
  assert.equal(evidenceStateLabel(runtimeHit({ grounding_status: 'unverified' }), true), '待核验');
  assert.equal(
    evidenceStateLabel(runtimeHit({ evidence_id: null, persistence_status: 'pending' }), true),
    '证据落库超时，未能确认',
  );
  assert.equal(
    evidenceStateLabel(runtimeHit({ evidence_id: null, persistence_status: 'persist_failed' }), true),
    '证据未落库',
  );
  assert.equal(evidenceStateLabel({ loaded: true }), '已查回');
  assert.equal(evidenceStateLabel({ loaded: false }), '已命中');
  assert.equal(runtimeHitUsable(runtimeHit({ status: 'error' })), false);
  assert.equal(runtimeHitUsable(runtimeHit({ status: 'partial' })), true);
});

test('runtime kind labels cover queries, executions and plugin hints', () => {
  assert.equal(runtimeKindLabel(runtimeHit()), '业务查询');
  assert.equal(runtimeKindLabel({ kind: 'script_execution' }), '脚本计算');
  assert.equal(runtimeKindLabel({ kind: 'deterministic_execution' }), '确定性计算');
  assert.equal(runtimeKindLabel({ kind: 'authoritative_result' }), '权威结果');
  assert.equal(runtimeKindLabel({ kind: 'solver_execution', kind_label: '求解计算' }), '求解计算');
  assert.equal(runtimeKindLabel({ kind: 'solver_execution' }), '运行事实');
  assert.equal(runtimeKindLabel({ kind: 'solver_execution' }, { kind: 'script_execution' }), '脚本计算');
  assert.deepEqual(Object.values(runtimeDetailLabels('provider_query')), ['业务对象', 'Provider', '读取时间']);
  assert.deepEqual(Object.values(runtimeDetailLabels('')), ['业务对象', 'Provider', '读取时间']);
  assert.deepEqual(Object.values(runtimeDetailLabels('script_execution')), ['业务操作', '执行工具', '执行时间']);
});

test('counts only treat ontology hits and non-failed runtime facts as usable evidence', () => {
  const evidence = {
    ontology: [{ evidence_id: 'ont_ev_one' }, { evidence_id: 'ont_ev_two' }],
    runtime: [
      runtimeHit(),
      runtimeHit({ status: 'partial', grounding_status: 'unverified' }),
      runtimeHit({ status: 'failed' }),
      runtimeHit({ status: 'cancelled' }),
    ],
    unpersisted: { failed: 1, pending: 1, persistFailed: 2 },
  };

  assert.deepEqual(evidenceCounts(evidence), {
    ontologyChunks: 2,
    runtime: 4,
    runtimeUsable: 2,
    runtimeFailed: 3,
    runtimeGrounded: 1,
    pending: 1,
    persistFailed: 2,
    usable: 4,
  });
  assert.equal(evidenceCounts({ ...evidence, counts: { usable: 9 } }).usable, 9);
  assert.equal(groundedFooterText(evidence), '1/2 Grounded · 3 条失败 · 1 条未确认 · 2 条未落库');
  assert.equal(groundedFooterText({ ontology: [], runtime: [runtimeHit()] }), '1/1 Grounded');
  assert.equal(groundedFooterText({ ontology: [], runtime: [] }), '');
});

test('turn status text no longer calls a failed-only turn a fixed runtime fact', () => {
  const ontology = [{ evidence_id: 'ont_ev_one' }];
  const failed = [runtimeHit({ status: 'failed' })];

  assert.equal(turnEvidenceStatusText({ ontology, runtime: [runtimeHit()] }), '本体依据与运行证据已分层');
  assert.equal(turnEvidenceStatusText({ ontology, runtime: [] }), '本体依据已查回');
  assert.equal(turnEvidenceStatusText({ ontology, runtime: failed }), '本体依据已查回');
  assert.equal(turnEvidenceStatusText({ ontology: [], runtime: [runtimeHit()] }), '运行证据已固化');
  assert.equal(turnEvidenceStatusText({ ontology: [], runtime: failed }), '运行步骤失败，未形成可用依据');
  const unconfirmed = (unpersisted) => turnEvidenceStatusText({ ontology: [], runtime: [], unpersisted });
  assert.equal(unconfirmed({ failed: 1, pending: 1 }), '运行步骤失败，未形成可用依据');
  assert.equal(unconfirmed({ pending: 1 }), '证据落库超时，未能确认');
  assert.equal(unconfirmed({ persistFailed: 1 }), '证据未落库');
});

test('record status lets a failed record or hit beat grounding', () => {
  const record = { kind: 'provider_query', status: 'success', grounding_status: 'grounded', validity: {} };
  const status = (overrides) => evidenceRecordStatus({ isRuntime: true, hit: runtimeHit(), record, ...overrides });

  assert.deepEqual(status({ record: null }), { label: '校验中', tone: 'active' });
  assert.deepEqual(status({}), { label: 'Grounded', tone: 'active' });
  assert.deepEqual(status({ record: { ...record, status: 'failed' } }), { label: '失败', tone: 'inactive' });
  assert.deepEqual(status({ record: { ...record, status: 'error' } }), { label: '失败', tone: 'inactive' });
  assert.deepEqual(status({ hit: runtimeHit({ status: 'failed' }) }), { label: '失败', tone: 'inactive' });
  assert.deepEqual(status({ record: { ...record, status: 'partial' } }), { label: '部分结果', tone: 'warning' });
  assert.deepEqual(
    status({ record: { ...record, kind: 'script_execution' } }),
    { label: '依据已定位', tone: 'active' },
  );
  assert.deepEqual(
    status({ record: { ...record, grounding_status: 'unverified' } }),
    { label: '待核验', tone: 'warning' },
  );
  assert.deepEqual(
    evidenceRecordStatus({ record: { validity: { active: false } }, hit: {}, isRuntime: false }),
    { label: '已失效', tone: 'inactive' },
  );
  assert.deepEqual(
    evidenceRecordStatus({ record: { validity: { active: true } }, hit: {}, isRuntime: false }),
    { label: '当前有效', tone: 'active' },
  );
});

test('provider evidence renders as bounded plain-text kind and ref lines for executions only', () => {
  const providerEvidence = Array.from({ length: 20 }, (_, index) => ({
    kind: index === 0 ? '' : 'artifact',
    provider_evidence_ref: `artifact://run/${index}`,
  }));
  const provenance = { provider_evidence: [{ kind: 'script_sha256' }, 'raw', ...providerEvidence] };
  const lines = providerEvidenceLines({ kind: 'script_execution', provenance });

  assert.equal(lines.length, 16);
  assert.equal(lines[0], '执行凭据: artifact://run/0');
  assert.equal(lines[1], 'artifact: artifact://run/1');
  assert.deepEqual(providerEvidenceLines(null), []);
  // Raw provider refs of business queries stay out of the panel.
  assert.deepEqual(providerEvidenceLines({ kind: 'provider_query', provenance }), []);
  assert.deepEqual(providerEvidenceLines({ provenance }), []);
});
