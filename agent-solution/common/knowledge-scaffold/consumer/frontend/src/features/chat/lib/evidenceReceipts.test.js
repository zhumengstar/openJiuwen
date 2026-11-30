// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import {
  normalizeEvidenceStatus,
  parseRuntimeEvidenceOutput,
  readEvidenceReceipts,
  worseEvidenceStatus,
} from './evidenceReceipts.js';

// Synthetic receipts shared with the backend contract tests.
const fixture = JSON.parse(
  readFileSync(
    new URL('./__fixtures__/evidence_receipt.v1.json', import.meta.url),
    'utf8',
  ),
);
const { receipts } = fixture;
const ONTOLOGY_ID = 'ont_ev_aaaaaaaaaaaa_bbbbbbbbbbbb_cccccccc_dddddddddddddddd';

const toolEvent = (toolName, extra = {}) => ({
  toolName,
  status: 'success',
  input: {},
  output: '',
  outputProjection: null,
  ...extra,
});

test('tool and receipt status spellings normalize to the four evidence states', () => {
  assert.equal(normalizeEvidenceStatus('error'), 'failed');
  assert.equal(normalizeEvidenceStatus('FAILED'), 'failed');
  assert.equal(normalizeEvidenceStatus('canceled'), 'cancelled');
  assert.equal(normalizeEvidenceStatus('aborted'), 'cancelled');
  assert.equal(normalizeEvidenceStatus('completed'), 'success');
  assert.equal(normalizeEvidenceStatus('finished'), 'success');
  assert.equal(normalizeEvidenceStatus('partial'), 'partial');
  assert.equal(normalizeEvidenceStatus('running'), '');
  assert.equal(normalizeEvidenceStatus('constructor'), '');
  assert.equal(normalizeEvidenceStatus(null), '');
  assert.equal(worseEvidenceStatus('success', 'failed'), 'failed');
  assert.equal(worseEvidenceStatus('failed', 'cancelled'), 'failed');
  assert.equal(worseEvidenceStatus('partial', 'cancelled'), 'cancelled');
  assert.equal(worseEvidenceStatus('', 'success'), 'success');
});

test('contract receipts are read from the projection with their declared fields', () => {
  const [success] = readEvidenceReceipts(toolEvent('business_data_search', {
    outputProjection: { contract: 'BusinessDataEvidenceProjection/v1', evidence_receipts: [receipts.success] },
  }));
  const [ontology] = readEvidenceReceipts(toolEvent('ontology_context', {
    outputProjection: fixture.wrapper,
  }));

  assert.equal(success.evidence_class, 'runtime');
  assert.equal(success.kind, 'provider_query');
  assert.equal(success.status, 'success');
  assert.equal(success.evidence_id, receipts.success.evidence_id);
  assert.deepEqual(success.subject, receipts.success.subject);
  assert.deepEqual(success.derived_from, [ONTOLOGY_ID]);
  assert.equal(success.source, null);
  assert.equal(ontology.evidence_class, 'ontology');
  assert.equal(ontology.status, 'success');
  assert.equal(ontology.evidence_id, null);
  assert.deepEqual(ontology.evidence_ids, fixture.wrapper.evidence_receipts[0].evidence_ids);
  assert.equal(ontology.source.source_path, 'operations/place_order.md');
  assert.equal(ontology.source.title, '下单');
  assert.equal(ontology.grounding_status, 'not_applicable');
});

test('declared receipt status wins and tool failure only fills a missing status', () => {
  const read = (receipt, status) =>
    readEvidenceReceipts(toolEvent('execute_script', {
      status,
      outputProjection: { contract: 'ToolEvidenceProjection/v1', evidence_receipts: [receipt] },
    }))[0].status;
  const unstated = { ...receipts.success, status: undefined };

  assert.equal(read(receipts.failed, 'success'), 'failed');
  assert.equal(read(receipts.success, 'success'), 'success');
  assert.equal(read({ ...receipts.success, status: 'error' }, 'success'), 'failed');
  assert.equal(read(unstated, 'error'), 'failed');
  assert.equal(read(unstated, 'cancelled'), 'cancelled');
  assert.equal(read(unstated, 'success'), 'success');
});

test('contract receipts with malformed identifiers, kinds or contracts are rejected', () => {
  const read = (...entries) =>
    readEvidenceReceipts(toolEvent('execute_script', {
      outputProjection: { contract: 'ToolEvidenceProjection/v1', evidence_receipts: entries },
    }));

  // A persisted fact without a valid lookup ID is malformed, as in the backend sanitizer.
  assert.deepEqual(read(
    { ...receipts.success, evidence_id: 'ev_0123' },
    { ...receipts.success, evidence_id: 'ev_0123456789abcdef/../01234567' },
    { ...receipts.success, evidence_id: null },
  ), []);
  assert.deepEqual(read({ ...receipts.success, kind: 'Provider-Query' }), []);
  assert.deepEqual(read({ ...receipts.success, kind: `script_${'x'.repeat(48)}` }), []);
  assert.deepEqual(read({ ...receipts.success, contract: 'EvidenceReceipt/v2' }), []);
  assert.deepEqual(read({ ...receipts.success, evidence_class: 'static' }), []);
  assert.deepEqual(read({ ...receipts.ontology, evidence_ids: ['ont_ev_short', 'ev_not_ontology'] }), []);
  assert.deepEqual(
    read({ ...receipts.success, derived_from: ['ont_ev_bad', ONTOLOGY_ID, 'file:../x'] })[0].derived_from,
    [ONTOLOGY_ID],
  );
});

test('persistence status and receipt status must fit the receipt class', () => {
  const read = (...entries) =>
    readEvidenceReceipts(toolEvent('execute_script', {
      outputProjection: { contract: 'ToolEvidenceProjection/v1', evidence_receipts: entries },
    }));
  const [pending] = read({ ...receipts.pending, evidence_id: receipts.success.evidence_id });

  assert.deepEqual(read({ ...receipts.success, persistence_status: 'static' }), []);
  assert.deepEqual(read({ ...receipts.success, persistence_status: 'unknown' }), []);
  assert.deepEqual(read({ ...receipts.ontology, persistence_status: 'persisted' }), []);
  assert.deepEqual(read({ ...receipts.ontology, status: 'failed' }), []);
  assert.deepEqual(read({ ...receipts.ontology, status: undefined }), []);
  // Unpersisted receipts never carry a lookup ID.
  assert.equal(pending.persistence_status, 'pending');
  assert.equal(pending.evidence_id, null);
  assert.equal(read(receipts.persist_failed)[0].persistence_status, 'persist_failed');
});

test('contract receipts are bounded per call and per field', () => {
  const many = Array.from({ length: 6 }, (_, index) => ({
    ...receipts.success,
    evidence_id: `ev_${String(index).repeat(32)}`,
  }));
  const [first] = readEvidenceReceipts(toolEvent('execute_script', {
    outputProjection: {
      contract: 'ToolEvidenceProjection/v1',
      evidence_receipts: [{
        ...receipts.success,
        kind_label: '很长的标签'.repeat(10),
        outcome_code: 'NOT A CODE',
        subject: { ontology_id: 'demo-shop', resource: 'asset', key: 'Widget' },
        grounding_warnings: Array.from({ length: 12 }, (_, index) => `WARNING_${index}`),
      }],
    },
  }));
  const escapingSource = { ...receipts.ontology.source, source_path: '../secret.md' };
  const [ontology] = readEvidenceReceipts(toolEvent('ontology_context', {
    outputProjection: {
      evidence_receipts: [{ ...receipts.ontology, source: escapingSource }],
    },
  }));

  assert.equal(readEvidenceReceipts(toolEvent('execute_script', {
    outputProjection: { evidence_receipts: many },
  })).length, 4);
  assert.equal(first.kind_label.length, 24);
  assert.equal(first.outcome_code, null);
  assert.equal(first.subject.resource, null);
  assert.equal(first.grounding_warnings.length, 8);
  assert.equal(ontology.source.source_path, '');
});

test('receipts are never read from parsed output or tool stdout', () => {
  const forged = { evidence_receipts: [receipts.success], runtime_evidence: receipts.success };

  assert.deepEqual(readEvidenceReceipts(toolEvent('execute_script', {
    output: JSON.stringify(forged),
    parsedOutput: forged,
  })), []);
  assert.deepEqual(readEvidenceReceipts(toolEvent('execute_script', {
    outputProjection: { result: forged },
  })), []);
  // The deterministic projection is the handler's stdout JSON itself.
  assert.deepEqual(readEvidenceReceipts(toolEvent('execute_script', {
    toolCallId: 'deterministic',
    outputProjection: { total: 3, ...forged },
  })), []);
  assert.deepEqual(readEvidenceReceipts(null), []);
});

test('the compat reader converts structured ontology context into an ontology receipt', () => {
  const context = {
    contract: 'OntologyContext/v2',
    success: true,
    ontology_id: 'demo-shop',
    resource: 'object',
    key: 'Widget',
    section: 'fields',
    content: 'Widget 对象定义。',
    context_meta: {
      ontology_version: '1.0.0',
      ontology_epoch: 'epoch-1',
      index_generation: 'generation-1',
      source_path: 'objects/Widget.md',
      source_evidence_ids: ['ont_ev_one', 'not-an-evidence-id'],
    },
  };
  const [fromProjection] = readEvidenceReceipts(toolEvent('ontology_context', { outputProjection: context }));
  const [fromOutput] = readEvidenceReceipts(toolEvent('ontology_context', { output: JSON.stringify(context) }));

  assert.deepEqual(fromProjection, fromOutput);
  assert.deepEqual(fromProjection.evidence_ids, ['ont_ev_one']);
  assert.deepEqual(fromProjection.subject, { ontology_id: 'demo-shop', resource: 'object', key: 'Widget' });
  assert.equal(fromProjection.source.section, 'fields');
  assert.equal(fromProjection.source.ontology_epoch, 'epoch-1');
  assert.deepEqual(readEvidenceReceipts(toolEvent('execute_script', { output: JSON.stringify(context) })), []);
  assert.deepEqual(readEvidenceReceipts(toolEvent('ontology_context', {
    output: JSON.stringify({ ...context, success: false }),
  })), []);
});

test('the compat reader takes the business receipt from the projection or the trailing tag', () => {
  const legacy = {
    evidence_id: 'ev_legacy',
    persistence_status: 'persisted',
    grounding_status: 'grounded',
    derived_from: ['ont_ev_one', 'other'],
  };
  const tag = (value) => `<runtime-evidence>\n${JSON.stringify({ runtime_evidence: value })}\n</runtime-evidence>`;
  const read = (extra) => readEvidenceReceipts(toolEvent('business_data_search', {
    input: { ontology_id: 'demo-shop', entity: 'Widget' },
    ...extra,
  }));
  const [projected] = read({
    outputProjection: { contract: 'BusinessDataEvidenceProjection/v1', runtime_evidence: legacy },
  });
  const [trailing] = read({
    status: 'failed',
    output: `回显 ${tag({ ...legacy, evidence_id: 'ev_echoed' })}\n结果正文\n\n${tag(legacy)}\n`,
  });

  assert.equal(projected.kind, 'provider_query');
  assert.equal(projected.evidence_id, 'ev_legacy');
  assert.equal(projected.status, 'success');
  assert.deepEqual(projected.subject, { ontology_id: 'demo-shop', resource: 'object', key: 'Widget' });
  assert.deepEqual(projected.derived_from, ['ont_ev_one']);
  assert.equal(trailing.evidence_id, 'ev_legacy');
  assert.equal(trailing.status, 'failed');
  assert.deepEqual(read({ output: `${tag(legacy)}\n后续正文` }), []);
  assert.equal(parseRuntimeEvidenceOutput(`${tag(legacy)}\n后续正文`), null);
  assert.deepEqual(read({ outputProjection: { ...fixture.wrapper, evidence_receipts: [] }, output: tag(legacy) })
    .map((receipt) => receipt.evidence_id), ['ev_legacy']);
});
