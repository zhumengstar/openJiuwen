// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import { buildConversationViewModel } from './conversationModel.js';
import {
  evidenceStateLabel,
  groundedFooterText,
  runtimeKindLabel,
} from './evidencePresentation.js';
import {
  collectOntologyEvidence,
  collectTurnEvidence,
  parseOntologyContextOutput,
  parseOntologyEvidenceOutput,
  parseRuntimeEvidenceOutput,
} from './ontologyEvidenceDisplay.js';

// Synthetic receipts shared with the backend contract tests.
const fixture = JSON.parse(
  readFileSync(
    new URL('./__fixtures__/evidence_receipt.v1.json', import.meta.url),
    'utf8',
  ),
);

const response = {
  contract: 'OntologyEvidenceSearch/v1',
  success: true,
  status: 'resolved',
  result_code: 'EVIDENCE_FOUND',
  ontology_id: 'eco',
  ontology_version: '1.0.0',
  ontology_epoch: 'epoch-1',
  index_generation: 'generation-1',
  query: 'ECO 输入参数',
  retrieval: { mode: 'lexical_graph' },
  hits: [
    {
      evidence_id: 'ont_ev_one',
      resource: 'operation',
      key: 'ECO变更影响分析计算',
      title: 'ECO变更影响分析计算',
      source_path: 'operations/ECO变更影响分析计算.md',
      relevance_score: 0.82,
    },
    {
      evidence_id: 'ont_ev_two',
      resource: 'object',
      key: 'ECO受影响对象',
      title: 'ECO受影响对象',
      source_path: 'objects/ECO受影响对象.md',
      relevance_score: 0.66,
    },
  ],
};

test('parses the complete ontology evidence search contract', () => {
  const parsed = parseOntologyEvidenceOutput(JSON.stringify(response));
  assert.equal(parsed.preview_truncated, false);
  assert.equal(parsed.hits.length, 2);
  assert.equal(parsed.query, 'ECO 输入参数');
});

test('recovers complete hits from a truncated historical preview', () => {
  const full = JSON.stringify(response);
  const truncated = `${full.slice(0, full.indexOf('},{') + 1)},`;
  const parsed = parseOntologyEvidenceOutput(truncated);
  assert.equal(parsed.preview_truncated, true);
  assert.equal(parsed.hits.length, 1);
  assert.equal(parsed.hits[0].evidence_id, 'ont_ev_one');
});

test('collects, ranks, deduplicates and marks evidence loaded by ontology_context', () => {
  const segments = [
    {
      type: 'tool',
      meta: {
        tool_name: 'ontology_evidence_search',
        output_preview: JSON.stringify(response),
      },
    },
    {
      type: 'tool',
      meta: {
        tool_name: 'ontology_context',
        input: { resource: 'operation', key: 'ECO变更影响分析计算' },
      },
    },
  ];
  const result = collectOntologyEvidence(segments);
  assert.equal(result.hits.length, 2);
  assert.equal(result.hits[0].evidence_id, 'ont_ev_one');
  assert.equal(result.hits[0].loaded, true);
  assert.equal(result.hits[0].ontology_id, 'eco');
  assert.equal(result.hits[0].ontology_version, '1.0.0');
  assert.equal(result.hits[1].loaded, false);
  assert.equal(result.retrievalMode, 'lexical_graph');
});

test('projects static source evidence directly from structured ontology context', () => {
  const contextOutput = {
    contract: 'OntologyContext/v2',
    success: true,
    ontology_id: 'eco',
    resource: 'object',
    key: 'ECO变更单',
    section: null,
    content: 'ECO 变更单对象定义。',
    context_meta: {
      ontology_version: '1.0.0',
      ontology_epoch: 'epoch-1',
      index_generation: 'generation-1',
      source_path: 'objects/ECO变更单.md',
      source_evidence_ids: ['ont_ev_context_one', 'ont_ev_context_two'],
    },
  };
  assert.equal(parseOntologyContextOutput(JSON.stringify(contextOutput)).key, 'ECO变更单');

  const result = collectTurnEvidence([{
    type: 'tool',
    meta: {
      tool_name: 'ontology_context',
      input: { resource: 'object', key: 'ECO变更单' },
      output_preview: JSON.stringify(contextOutput),
    },
  }]);

  assert.equal(result.ontology.length, 2);
  assert.equal(result.runtime.length, 0);
  assert.equal(result.ontology[0].title, 'ECO变更单');
  assert.equal(result.ontology[0].loaded, true);
  assert.equal(result.ontologyEpoch, 'epoch-1');
  assert.equal(result.retrievalMode, 'direct_context');
});

test('projects Runtime Fact receipt from business data search output', () => {
  const output = JSON.stringify({
    success: true,
    message: '业务数据查询成功。',
    runtime_evidence: {
      evidence_id: 'ev_69067acabf6749079898fd9ade68ea6f',
      persistence_status: 'persisted',
      grounding_status: 'unverified',
      grounding_warnings: ['selector unresolved'],
      derived_from: [],
    },
  });
  assert.equal(parseRuntimeEvidenceOutput(output).receipt.grounding_status, 'unverified');

  const result = collectTurnEvidence([{
    type: 'tool',
    meta: {
      tool_name: 'business_data_search',
      input: { entity: 'ECO变更单', query: '查询 ECO-001 详细信息' },
      output_preview: output,
    },
  }]);

  assert.equal(result.ontology.length, 0);
  assert.equal(result.runtime.length, 1);
  assert.equal(result.runtime[0].title, 'ECO变更单查询');
  assert.equal(result.runtime[0].evidence_id, 'ev_69067acabf6749079898fd9ade68ea6f');
  assert.equal(result.runtime[0].grounding_status, 'unverified');
});

test('projects ontology lineage from a grounded Runtime Fact even when the model skipped search', () => {
  const output = JSON.stringify({
    success: true,
    runtime_evidence: {
      evidence_id: 'ev_grounded_eco001',
      persistence_status: 'persisted',
      grounding_status: 'grounded',
      grounding_warnings: [],
      derived_from: ['ont_ev_eco_object_one', 'ont_ev_eco_object_two'],
    },
  });
  const result = collectTurnEvidence([{
    type: 'tool',
    meta: {
      tool_name: 'business_data_search',
      input: { entity: 'ECO变更单', query: '查询 ECO-001 详细信息' },
      output_preview: output,
    },
  }]);

  assert.equal(result.ontology.length, 2);
  assert.equal(result.ontology[0].origin, 'runtime_grounding');
  assert.equal(result.ontology[0].title, 'ECO变更单');
  assert.equal(result.runtime.length, 1);
  assert.equal(result.runtime[0].grounding_status, 'grounded');
});

test('combines explicit search hits, loaded context and runtime facts without duplicates', () => {
  const contextOutput = {
    contract: 'OntologyContext/v2',
    success: true,
    ontology_id: 'eco',
    resource: 'operation',
    key: 'ECO变更影响分析计算',
    content: '完整流程定义。',
    context_meta: {
      ontology_version: '1.0.0',
      ontology_epoch: 'epoch-1',
      index_generation: 'generation-1',
      source_path: 'operations/ECO变更影响分析计算.md',
      source_evidence_ids: ['ont_ev_one'],
    },
  };
  const runtimeOutput = JSON.stringify({
    runtime_evidence: {
      evidence_id: 'ev_69067acabf6749079898fd9ade68ea6f',
      persistence_status: 'persisted',
      grounding_status: 'grounded',
      derived_from: ['ont_ev_one'],
    },
  });
  const result = collectTurnEvidence([
    { type: 'tool', meta: { tool_name: 'ontology_evidence_search', output_preview: JSON.stringify(response) } },
    {
      type: 'tool',
      meta: {
        tool_name: 'ontology_context',
        input: { resource: 'operation', key: 'ECO变更影响分析计算' },
        output_preview: JSON.stringify(contextOutput),
      },
    },
    {
      type: 'tool',
      meta: {
        tool_name: 'business_data_search',
        input: { entity: 'ECO受影响对象', query: '查询 ECO-001' },
        output_preview: runtimeOutput,
      },
    },
  ]);

  assert.equal(result.ontology.length, 2);
  assert.equal(result.ontology[0].evidence_id, 'ont_ev_one');
  assert.equal(result.ontology[0].loaded, true);
  assert.equal(result.runtime.length, 1);
  assert.deepEqual(result.runtime[0].derived_from, ['ont_ev_one']);
});

test('prefers bounded evidence projections when public output previews are truncated', () => {
  const contextProjection = {
    contract: 'OntologyContext/v2',
    success: true,
    ontology_id: 'eco',
    resource: 'object',
    key: 'ECO变更单',
    content: 'ECO 变更单对象定义。',
    context_meta: {
      ontology_epoch: 'epoch-projected',
      source_path: 'objects/ECO变更单.md',
      source_evidence_ids: ['ont_ev_projected'],
    },
  };
  const runtimeProjection = {
    contract: 'BusinessDataEvidenceProjection/v1',
    runtime_evidence: {
      evidence_id: 'ev_projected',
      persistence_status: 'persisted',
      grounding_status: 'grounded',
      derived_from: ['ont_ev_projected'],
    },
  };
  const result = collectTurnEvidence([
    {
      key: 'context-block',
      kind: 'tool',
      toolName: 'ontology_context',
      input: { resource: 'object', key: 'ECO变更单' },
      output: '{"contract":"OntologyContext/v2","content":"truncated',
      outputProjection: contextProjection,
      outputTruncated: true,
    },
    {
      key: 'business-block',
      kind: 'business_data',
      toolName: 'business_data_search',
      input: { entity: 'ECO变更单', query: '查询 ECO-001' },
      output: '{"rows":[',
      outputProjection: runtimeProjection,
      outputTruncated: true,
    },
  ]);

  assert.equal(result.ontology.length, 1);
  assert.equal(result.ontology[0].evidence_id, 'ont_ev_projected');
  assert.equal(result.runtime.length, 1);
  assert.equal(result.runtime[0].evidence_id, 'ev_projected');
  assert.equal(result.ontologyEpoch, 'epoch-projected');
});

const { receipts: fixtureReceipts } = fixture;
const SCRIPT_EVIDENCE_ID = 'ev_5c41f2a07b9e4d16a3c8e0f9b2d7a614';
const SOLVER_EVIDENCE_ID = 'ev_9a0b1c2d3e4f5061728394a5b6c7d8e9';
const DETERMINISTIC_EVIDENCE_ID = 'ev_1f2e3d4c5b6a79880716253443526170';
const [OPERATION_EVIDENCE_ID] = fixtureReceipts.ontology.evidence_ids;
const BUSINESS_INPUT = {
  ontology_id: 'demo-shop',
  entity: 'Widget',
  query: '查询 Widget 中编号为 W-001 的记录',
};

const legacyRuntimeEvidence = (receipt) => ({
  evidence_id: receipt.evidence_id,
  persistence_status: receipt.persistence_status,
  grounding_status: receipt.grounding_status,
  grounding_warnings: receipt.grounding_warnings,
  derived_from: receipt.derived_from,
});

const businessProjection = (receipt, extra = {}) => ({
  contract: 'BusinessDataEvidenceProjection/v1',
  success: receipt.status !== 'failed',
  message: '',
  evidence_capability: 'enabled',
  runtime_evidence: {
    ...legacyRuntimeEvidence(receipt),
    status: receipt.status,
    kind: receipt.kind,
  },
  ...extra,
  evidence_receipts: [receipt],
});

const businessBlock = ({ status = 'finished', projection = null, output = '' } = {}) => ({
  kind: 'business_data',
  toolName: 'business_data_search',
  status,
  input: BUSINESS_INPUT,
  output,
  outputProjection: projection,
});

const executionReceipt = (overrides = {}) => ({
  ...fixtureReceipts.success,
  kind: 'script_execution',
  kind_label: '脚本计算',
  tool_name: 'execute_script',
  evidence_id: SCRIPT_EVIDENCE_ID,
  subject: { ontology_id: 'demo-shop', resource: 'operation', key: 'place_order' },
  derived_from: [OPERATION_EVIDENCE_ID],
  ...overrides,
});

const evidenceWrapper = (...receipts) => ({
  contract: 'ToolEvidenceProjection/v1',
  evidence_receipts: receipts,
});

const toolBlock = (toolName, extra = {}) => ({
  kind: 'tool',
  toolName,
  status: 'finished',
  input: {},
  ...extra,
});

const turnBlocks = (streamSegments) => {
  const [turn] = buildConversationViewModel([
    { id: 'evidence-turn', role: 'assistant', status: 'finished', streamSegments },
  ]).turns;
  return turn.blocks;
};

test('failed runtime receipts stay visible but are not Grounded, counted or ontology lineage', () => {
  const { failed } = fixtureReceipts;
  const evidence = collectTurnEvidence([
    businessBlock({
      status: 'error',
      projection: businessProjection(failed, { error_code: 'GRAPH_AGENT_ERROR' }),
    }),
  ]);
  const [hit] = evidence.runtime;

  assert.equal(evidence.runtime.length, 1);
  assert.equal(hit.status, 'failed');
  assert.equal(hit.outcome_code, 'GRAPH_AGENT_ERROR');
  assert.equal(hit.snippet, '本次执行失败，结果不作为回答依据。');
  assert.deepEqual(hit.derived_from, failed.derived_from);
  assert.equal(evidenceStateLabel(hit, true), '失败');
  assert.equal(evidence.ontology.length, 0);
  assert.equal(evidence.counts.usable, 0);
  assert.equal(evidence.counts.runtimeFailed, 1);
  assert.equal(evidence.counts.runtimeGrounded, 0);
  assert.equal(groundedFooterText(evidence), '1 条失败');
});

test('legacy sessions without a receipt status are failed when only the tool status failed', () => {
  const legacyEvidence = legacyRuntimeEvidence(fixtureReceipts.success);
  const legacyProjection = {
    contract: 'BusinessDataEvidenceProjection/v1',
    success: true,
    message: '',
    runtime_evidence: legacyEvidence,
  };
  const taggedOutput = [
    "Error: 本体 'demo-shop' 未配置业务数据源",
    '',
    '<runtime-evidence>',
    JSON.stringify({ evidence_capability: 'enabled', runtime_evidence: legacyEvidence }),
    '</runtime-evidence>',
  ].join('\n');
  const rawSegment = {
    type: 'tool',
    toolStatus: 'error',
    meta: {
      tool_name: 'business_data_search',
      status: 'error',
      input: BUSINESS_INPUT,
      output_projection: legacyProjection,
    },
  };
  const unstatusedFailure = {
    type: 'tool',
    meta: {
      tool_name: 'business_data_search',
      input: BUSINESS_INPUT,
      output_projection: { ...legacyProjection, success: false },
    },
  };

  for (const segment of [
    businessBlock({ status: 'error', projection: legacyProjection }),
    businessBlock({ status: 'error', output: taggedOutput }),
    rawSegment,
    unstatusedFailure,
  ]) {
    const evidence = collectTurnEvidence([segment]);
    assert.equal(evidence.runtime.length, 1);
    assert.equal(evidence.runtime[0].status, 'failed');
    assert.equal(evidence.ontology.length, 0);
    assert.equal(evidence.counts.usable, 0);
  }
});

test('successful legacy sessions keep a Grounded runtime fact and its ontology lineage', () => {
  const evidence = collectTurnEvidence([
    businessBlock({
      projection: {
        contract: 'BusinessDataEvidenceProjection/v1',
        success: true,
        runtime_evidence: legacyRuntimeEvidence(fixtureReceipts.success),
      },
    }),
  ]);
  const [hit] = evidence.runtime;
  const [lineage] = evidence.ontology;

  assert.equal(hit.status, 'success');
  assert.equal(hit.kind, 'provider_query');
  assert.equal(hit.title, 'Widget查询');
  assert.equal(hit.snippet, '业务查询结果已固化为可查回的运行事实。');
  assert.equal(evidenceStateLabel(hit, true), 'Grounded');
  assert.equal(groundedFooterText(evidence), '1/1 Grounded');
  assert.equal(lineage.resource, 'object');
  assert.equal(lineage.title, 'Widget');
  assert.equal(evidence.counts.usable, 2);
  assert.equal(evidence.counts.usable, evidence.all.length);
});

test('merging the same runtime fact keeps the worse status in either order', () => {
  const { success, failed } = fixtureReceipts;
  const succeeded = businessBlock({ projection: businessProjection(success) });
  const failedAgain = businessBlock({
    status: 'error',
    projection: businessProjection({ ...failed, evidence_id: success.evidence_id }),
  });

  for (const blocks of [[succeeded, failedAgain], [failedAgain, succeeded]]) {
    const evidence = collectTurnEvidence(blocks);
    assert.equal(evidence.runtime.length, 1);
    assert.equal(evidence.runtime[0].status, 'failed');
    assert.equal(evidence.runtime[0].snippet, '本次执行失败，结果不作为回答依据。');
    assert.equal(evidence.ontology.length, 0);
    assert.equal(evidence.counts.usable, 0);
  }
});

test('execution receipts in the evidence wrapper become runtime facts with their own kind', () => {
  const evidence = collectTurnEvidence([
    toolBlock('execute_script', {
      input: { operation_key: 'place_order' },
      output: JSON.stringify({ success: true, rows: 3 }),
      outputProjection: evidenceWrapper(executionReceipt()),
    }),
  ]);
  const [hit] = evidence.runtime;
  const [lineage] = evidence.ontology;

  assert.equal(hit.evidence_id, SCRIPT_EVIDENCE_ID);
  assert.equal(hit.kind, 'script_execution');
  assert.equal(hit.tool_name, 'execute_script');
  assert.equal(hit.subject, 'place_order');
  assert.equal(hit.subject_resource, 'operation');
  assert.equal(hit.title, 'place_order');
  assert.equal(hit.snippet, '执行结果已固化为可查回的运行事实。');
  assert.equal(runtimeKindLabel(hit), '脚本计算');
  assert.equal(evidenceStateLabel(hit, true), '依据已定位');
  assert.equal(lineage.evidence_id, OPERATION_EVIDENCE_ID);
  assert.equal(lineage.origin, 'runtime_grounding');
  assert.equal(lineage.resource, 'operation');
  assert.equal(lineage.key, 'place_order');
});

test('solver and sub-agent executions are read through the conversation model, deterministic receipts are not', () => {
  const deterministicProjection = {
    result: { total: 3 },
    evidence_receipts: [executionReceipt({
      kind: 'deterministic_execution',
      kind_label: '确定性计算',
      evidence_id: DETERMINISTIC_EVIDENCE_ID,
    })],
  };
  const blocks = turnBlocks([
    {
      type: 'tool',
      state: 'completed',
      finished: true,
      meta: {
        name: 'execute_script',
        tool_call_id: 'deterministic',
        status: 'completed',
        output_projection: deterministicProjection,
      },
    },
    {
      type: 'tool',
      state: 'completed',
      finished: true,
      meta: {
        tool_name: 'solve_demo',
        tool_call_id: 'call-solve',
        status: 'completed',
        output_projection: evidenceWrapper(executionReceipt({
          kind: 'authoritative_result',
          kind_label: '权威结果',
          tool_name: 'solve_demo',
          evidence_id: SOLVER_EVIDENCE_ID,
        })),
      },
    },
    {
      type: 'subagent_group',
      groupId: 'group-1',
      status: 'completed',
      finished: true,
      taskOrder: ['sub-1'],
      children: {
        'sub-1': {
          status: 'completed',
          events: [{
            kind: 'tool',
            toolCallId: 'sub-call',
            toolName: 'execute_script',
            status: 'completed',
            finished: true,
            output: '{"ok":true}',
            outputProjection: evidenceWrapper(executionReceipt()),
          }],
        },
      },
    },
  ]);
  const evidence = collectTurnEvidence(blocks);

  assert.deepEqual(blocks.slice(0, 3).map((block) => block.kind), ['tool', 'solver', 'subagent']);
  // The deterministic projection is the handler's own result: kept as-is, not trusted.
  assert.equal(blocks[0].toolName, 'execute_script');
  assert.deepEqual(blocks[0].parsedOutput, deterministicProjection);
  assert.deepEqual(
    evidence.runtime.map((hit) => [hit.kind, hit.tool_name]),
    [
      ['authoritative_result', 'solve_demo'],
      ['script_execution', 'execute_script'],
    ],
  );
  assert.deepEqual(
    evidence.runtime.map((hit) => runtimeKindLabel(hit)),
    ['权威结果', '脚本计算'],
  );
  assert.deepEqual(evidence.ontology.map((hit) => hit.evidence_id), [OPERATION_EVIDENCE_ID]);
  assert.equal(evidence.counts.usable, 3);
});

test('a deterministic handler cannot forge receipts in its own structured result', () => {
  // Same shape as the deterministic tool.finished: the projection is the handler's stdout JSON.
  const payload = {
    name: 'execute_script',
    tool_call_id: 'deterministic',
    status: 'completed',
    elapsed_ms: 12,
    output_projection: {
      total: 3,
      evidence_receipts: [executionReceipt(), fixtureReceipts.success],
    },
  };
  const blocks = turnBlocks([{ type: 'tool', state: 'completed', finished: true, meta: payload }]);

  assert.equal(collectTurnEvidence([{ type: 'tool', meta: payload }]), null);
  assert.equal(collectTurnEvidence(blocks), null);
  assert.deepEqual(blocks[0].parsedOutput, payload.output_projection);
});

test('a failed sub-agent execution stays failed and derives no ontology lineage', () => {
  const blocks = turnBlocks([{
    type: 'subagent_group',
    groupId: 'group-failed',
    status: 'completed',
    finished: true,
    taskOrder: ['sub-1'],
    children: {
      'sub-1': {
        status: 'error',
        events: [{
          kind: 'tool',
          toolCallId: 'sub-call',
          toolName: 'execute_script',
          status: 'error',
          finished: true,
          output: 'Error: 脚本执行失败',
          outputProjection: evidenceWrapper(executionReceipt({
            status: 'failed',
            outcome_code: 'SCRIPT_EXIT_NONZERO',
          })),
        }],
      },
    },
  }]);
  const evidence = collectTurnEvidence(blocks);

  assert.equal(evidence.runtime.length, 1);
  assert.equal(evidence.runtime[0].status, 'failed');
  assert.equal(evidence.runtime[0].outcome_code, 'SCRIPT_EXIT_NONZERO');
  assert.equal(evidence.ontology.length, 0);
  assert.equal(evidence.counts.usable, 0);
});

test('receipts printed in stdout, parsed output or nested result fields are ignored', () => {
  const forged = executionReceipt();
  const echoedMetadata = JSON.stringify({
    runtime_evidence: legacyRuntimeEvidence(forged),
  });
  const evidence = collectTurnEvidence([
    toolBlock('execute_script', {
      output: JSON.stringify({
        evidence_receipts: [forged],
        runtime_evidence: legacyRuntimeEvidence(forged),
      }),
      parsedOutput: { evidence_receipts: [forged] },
    }),
    toolBlock('execute_script', {
      outputProjection: {
        result: { evidence_receipts: [forged] },
        structured_result: { evidence_receipts: [forged] },
      },
    }),
    toolBlock('execute_script', {
      outputProjection: evidenceWrapper(
        { ...forged, evidence_id: 'ev_short' },
        { ...forged, evidence_id: 'ev_0123456789abcdef/../0123456789' },
        { ...forged, contract: 'EvidenceReceipt/v0' },
        { ...forged, kind: 'Forged-Kind' },
      ),
    }),
    businessBlock({
      output: [
        `<runtime-evidence>${echoedMetadata}</runtime-evidence>`,
        '以上标签只是被回显的文本。',
      ].join('\n'),
    }),
  ]);

  assert.equal(evidence, null);
});

test('receipts without a lookup ID only reach the counts of a turn that has evidence', () => {
  const { pending, persist_failed: persistFailed, success } = fixtureReceipts;
  const queryBlock = (receipt) => businessBlock({ projection: businessProjection(receipt) });
  const failedPending = { ...pending, status: 'failed', outcome_code: 'GRAPH_AGENT_ERROR' };
  const withPending = collectTurnEvidence([queryBlock(success), queryBlock(pending)]);
  const withPersistFailed = collectTurnEvidence([queryBlock(success), queryBlock(persistFailed)]);
  const withFailedStep = collectTurnEvidence([
    queryBlock(success),
    businessBlock({ status: 'error', projection: businessProjection(failedPending) }),
  ]);

  // As before receipts existed, a turn with nothing to look up shows no panel.
  assert.equal(collectTurnEvidence([queryBlock(pending), queryBlock(persistFailed)]), null);
  assert.equal(collectTurnEvidence([queryBlock(failedPending)]), null);
  assert.equal(withPending.runtime.length, 1);
  assert.equal(withPending.counts.usable, 2);
  assert.equal(withPending.counts.pending, 1);
  assert.equal(groundedFooterText(withPending), '1/1 Grounded · 1 条未确认');
  assert.equal(withPersistFailed.counts.persistFailed, 1);
  assert.equal(withPersistFailed.counts.pending, 0);
  assert.equal(groundedFooterText(withPersistFailed), '1/1 Grounded · 1 条未落库');
  assert.equal(withFailedStep.runtime.length, 1);
  assert.equal(withFailedStep.counts.runtimeFailed, 1);
  assert.equal(withFailedStep.counts.pending, 0);
  assert.equal(withFailedStep.counts.usable, 2);
  assert.equal(groundedFooterText(withFailedStep), '1/1 Grounded · 1 条失败');
});

test('an ontology receipt in the evidence wrapper projects loaded ontology evidence', () => {
  const textOutput = '# 下单\n下单操作的输入、规则与输出说明。';
  const evidence = collectTurnEvidence([
    toolBlock('ontology_context', {
      input: { resource: 'operation', key: 'place_order' },
      output: textOutput,
      outputProjection: fixture.wrapper,
    }),
  ]);
  const [hit] = evidence.ontology;

  assert.equal(evidence.ontology.length, 1);
  assert.equal(hit.evidence_id, OPERATION_EVIDENCE_ID);
  assert.equal(hit.origin, 'context');
  assert.equal(hit.loaded, true);
  assert.equal(hit.title, '下单');
  assert.equal(hit.resource, 'operation');
  assert.equal(hit.source_path, 'operations/place_order.md');
  assert.equal(evidence.ontologyId, 'demo-shop');
  assert.equal(evidence.retrievalMode, 'direct_context');
  assert.equal(evidence.counts.usable, 1);
  assert.equal(
    collectTurnEvidence([toolBlock('ontology_context', { output: textOutput })]),
    null,
  );
});
