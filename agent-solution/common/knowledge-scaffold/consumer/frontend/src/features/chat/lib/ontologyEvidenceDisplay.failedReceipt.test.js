// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// Acceptance test from the failed business_data_search issue: a failed query
// must not be counted as Grounded RUN evidence or derive ontology lineage. The
// tool.finished payloads are synthetic and built from the shared receipt fixture.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import { buildConversationViewModel } from './conversationModel.js';
import {
  evidenceStateLabel,
  groundedFooterText,
} from './evidencePresentation.js';
import {
  LEGACY_AGENT_STREAM_EVENT,
  LEGACY_AGENT_STREAM_PROTOCOL,
} from './legacyAgentEvent.js';
import { buildMessagesFromEvents } from './messageBuilder.js';
import { collectTurnEvidence } from './ontologyEvidenceDisplay.js';

const fixture = JSON.parse(
  readFileSync(
    new URL('./__fixtures__/evidence_receipt.v1.json', import.meta.url),
    'utf8',
  ),
);
const { receipts } = fixture;

const INPUT = {
  ontology_id: 'demo-shop',
  entity: 'Widget',
  query: '查询 Widget 中编号为 W-001 的记录',
};
const GRAPH_FAILURE = {
  success: false,
  provider: 'demo_graph',
  error_code: 'GRAPH_AGENT_ERROR',
  message: 'Max iterations reached without completion',
};

// The model-visible receipt keeps its five fields; only the projection gains status.
const modelReceipt = (receipt) => ({
  evidence_id: receipt.evidence_id,
  persistence_status: receipt.persistence_status,
  grounding_status: receipt.grounding_status,
  grounding_warnings: receipt.grounding_warnings,
  derived_from: receipt.derived_from,
});

const finishedPayload = ({ status, outputPreview, projection }) => ({
  tool_call_id: 'call-1',
  tool_name: 'business_data_search',
  output_truncated: false,
  elapsed_ms: 12,
  status,
  output_preview: outputPreview,
  error: '',
  output_projection: projection,
});

const outputPreview = (name, receipt) => {
  const metadata = {
    evidence_capability: 'enabled',
    runtime_evidence: modelReceipt(receipt),
  };
  if (name === 'no_data_source') {
    return [
      "Error: 本体 'demo-shop' 未配置业务数据源",
      '',
      '<runtime-evidence>',
      JSON.stringify(metadata),
      '</runtime-evidence>',
    ].join('\n');
  }
  const body = name === 'graph_failure' ?
    GRAPH_FAILURE :
    { success: true, provider: 'demo_graph', entity: 'Widget', summary: '命中 1 条记录。' };
  return JSON.stringify({ ...body, ...metadata });
};

const projectionFields = (name) => {
  if (name === 'no_data_source') {
    return { contract: 'BusinessDataEvidenceProjection/v1', message: '' };
  }
  const body = name === 'graph_failure' ?
    GRAPH_FAILURE :
    { success: true, provider: 'demo_graph', entity: 'Widget' };
  return { ...body, contract: 'BusinessDataEvidenceProjection/v1', message: body.message || '' };
};

// Matches the backend: an 'Error:' text body carries no error code, so the
// no-data-source receipt has a null outcome_code.
const RECEIPT_BY_CASE = {
  graph_failure: receipts.failed,
  no_data_source: { ...receipts.failed, outcome_code: null },
  success: receipts.success,
};

// After the fix: projection success follows the tool status, runtime_evidence
// gains status/kind and the EvidenceReceipt/v1 copy is the last projection key.
const fixedCase = (name) => {
  const receipt = RECEIPT_BY_CASE[name];
  const failed = receipt.status === 'failed';
  return finishedPayload({
    status: failed ? 'error' : 'completed',
    outputPreview: outputPreview(name, receipt),
    projection: {
      ...projectionFields(name),
      success: !failed,
      evidence_capability: 'enabled',
      runtime_evidence: { ...modelReceipt(receipt), status: receipt.status, kind: receipt.kind },
      evidence_receipts: [receipt],
    },
  });
};

// Sessions recorded before the fix: no receipt status, and the no-data-source
// projection still claimed success.
const legacyCase = (name) => {
  const receipt = RECEIPT_BY_CASE[name];
  const failed = receipt.status === 'failed';
  return finishedPayload({
    status: failed ? 'error' : 'completed',
    outputPreview: outputPreview(name, receipt),
    projection: {
      success: name !== 'graph_failure',
      ...projectionFields(name),
      evidence_capability: 'enabled',
      runtime_evidence: modelReceipt(receipt),
    },
  });
};

// Path A: the persisted segment shape used by ontologyEvidenceDisplay.test.js.
const viaSegment = (payload) =>
  collectTurnEvidence([{ type: 'tool', meta: { ...payload, input: INPUT } }]);

// Path B: agent events -> buildMessagesFromEvents -> buildConversationViewModel -> turn.blocks.
const viaEvents = (payload, publicStatus) => {
  let seq = 0;
  const envelope = (type, eventPayload) => {
    seq += 1;
    return {
      event: LEGACY_AGENT_STREAM_EVENT,
      data: {
        protocol: LEGACY_AGENT_STREAM_PROTOCOL,
        type,
        payload: eventPayload,
        run_id: 'run-demo',
        event_id: `run-demo:${seq}`,
        seq,
        ts: 1000 + seq * 10,
      },
    };
  };
  const messages = buildMessagesFromEvents([
    envelope('turn.started', {}),
    envelope('tool.started', {
      tool_name: 'business_data_search',
      tool_call_id: payload.tool_call_id,
      input: INPUT,
    }),
    envelope('tool.finished', { ...payload, status: publicStatus }),
    envelope('token.delta', { channel: 'content', text: '回答' }),
    envelope('turn.finished', { status: 'success', final_output: '回答' }),
  ]);
  const [turn] = buildConversationViewModel(messages).turns;
  const toolBlock = turn.blocks.find(
    (block) => block.toolName === 'business_data_search',
  );
  return { toolBlock, evidence: collectTurnEvidence(turn.blocks) };
};

const assertFailedRun = (evidence, outcomeCode) => {
  const [hit] = evidence.runtime;
  assert.equal(evidence.runtime.length, 1);
  assert.equal(hit.status, 'failed');
  if (outcomeCode !== undefined) {
    assert.equal(hit.outcome_code, outcomeCode);
  }
  assert.equal(evidenceStateLabel(hit, true), '失败');
  assert.equal(evidence.ontology.length, 0);
  assert.equal(evidence.counts.usable, 0);
  assert.equal(evidence.counts.runtimeFailed, 1);
  assert.equal(groundedFooterText(evidence), '1 条失败');
};

for (const name of ['graph_failure', 'no_data_source']) {
  test(`failed business_data_search (${name}) is a failed RUN without ontology lineage`, () => {
    const payload = fixedCase(name);
    const outcomeCode = name === 'graph_failure' ? 'GRAPH_AGENT_ERROR' : null;
    assert.equal(payload.status, 'error');
    assert.equal(payload.output_projection.success, false);

    assertFailedRun(viaSegment(payload), outcomeCode);
    for (const publicStatus of ['failed', 'error']) {
      const { toolBlock, evidence } = viaEvents(payload, publicStatus);
      assert.equal(toolBlock.status, 'error');
      assertFailedRun(evidence, outcomeCode);
    }
  });

  test(`expected: failed business_data_search (${name}) is not shown as Grounded RUN evidence`, () => {
    const { toolBlock, evidence } = viaEvents(fixedCase(name), 'failed');
    assert.equal(toolBlock.status, 'error');
    const [hit] = evidence?.runtime || [];
    assert.ok(
      !hit || hit.status === 'failed' || hit.grounding_status !== 'grounded',
      `工具状态 ${toolBlock.status}，却计为 Grounded RUN 证据`,
    );
  });

  test(`sessions recorded before the fix mark ${name} failed from the tool status`, () => {
    const payload = legacyCase(name);
    assert.equal(
      Object.hasOwn(payload.output_projection.runtime_evidence, 'status'),
      false,
    );
    assertFailedRun(viaSegment(payload));
    assertFailedRun(viaEvents(payload, 'error').evidence);
  });
}

test('control: successful business_data_search is counted as Grounded RUN evidence', () => {
  for (const payload of [fixedCase('success'), legacyCase('success')]) {
    const { toolBlock, evidence } = viaEvents(payload, 'completed');
    const [hit] = evidence.runtime;
    assert.notEqual(toolBlock.status, 'error');
    assert.equal(evidence.runtime.length, 1);
    assert.equal(hit.status, 'success');
    assert.equal(evidenceStateLabel(hit, true), 'Grounded');
    assert.equal(groundedFooterText(evidence), '1/1 Grounded');
    assert.equal(evidence.ontology.length, 1);
    assert.equal(evidence.counts.usable, 2);
    assert.equal(evidence.counts.usable, evidence.all.length);
    assert.equal(toolBlock.parsedOutput.evidence_receipts, undefined);
  }
});
