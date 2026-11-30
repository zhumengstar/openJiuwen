// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import {
  buildConversationGraphReasoningSteps, graphEdgeIdentity, prepareGraphReasoningTurns, resolveGraphReasoningSelection,
} from './graphRuntime.js';
import { buildReasoningFrame } from './reasoningGraphModel.js';

// Synthetic ontology references exercise the canonical conversation model.
const graph = {
  nodes: [
    { id: 'operation:review', type: 'operation', key: 'review' },
    { id: 'object:asset', type: 'object', key: 'asset', source: 'objects/asset.md' },
    { id: 'object:supplier', type: 'object', key: 'supplier' },
  ],
  edges: [{ source: 'object:asset', target: 'object:supplier', type: 'provided_by' }],
};
const tool = (key, input, extra = {}) => ({
  key, kind: 'tool', toolName: 'ontology_context', status: 'finished', input, ...extra,
});
const stepsForTurn = (targetGraph, turn, ontologyId) =>
  buildConversationGraphReasoningSteps(targetGraph, prepareGraphReasoningTurns([turn]), ontologyId);

test('completed turns retain visited nodes without inheriting a later running status', () => {
  const turns = [
    { key: 'first', status: 'finished', blocks: [tool('first', { resource: 'object', key: 'supplier' })] },
    { key: 'second', status: 'running', blocks: [tool('second', { resource: 'object', key: 'asset' })] },
  ];
  const steps = buildConversationGraphReasoningSteps(graph, prepareGraphReasoningTurns(turns), 'package-demo');
  const frame = buildReasoningFrame(graph, steps);
  assert.deepEqual([...frame.visitedNodes], ['object:supplier', 'object:asset']);
  assert.ok(steps.every((step) => !step.live));
});

test('explicit graph projections keep node types and recorded relation semantics', () => {
  const turn = {
    status: 'finished',
    blocks: [tool('query', {}, {
      toolName: 'business_data_search',
      parsedOutput: {
        nodes: [{ id: 'object:asset', type: 'object' }, { id: 'object:supplier', type: 'object' }],
        relationships: [{ source: 'asset', target: 'supplier', type: 'provided_by' }],
      },
    })],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  const frame = buildReasoningFrame(graph, steps);
  assert.deepEqual([...frame.visitedNodes], ['object:asset', 'object:supplier']);
  assert.equal(frame.edges[0].key, graphEdgeIdentity(graph.edges[0]));
  assert.equal(frame.edges[0].visited, true);
});

test('prose, business records, and unknown tool arguments cannot imply ontology visits', () => {
  const turn = {
    blocks: [
      tool('prose', {}, { output: 'asset supplier review' }),
      tool('records', {}, { parsedOutput: { records: [{ id: 'object:asset', name: 'supplier' }] } }),
      tool('unknown', { resource: 'object', key: 'asset' }, {
        toolName: 'synthetic_unknown', parsedOutput: { key: 'supplier' },
      }),
    ],
  };
  assert.deepEqual(stepsForTurn(graph, turn, 'package-demo'), []);
});

test('retired arguments, tool names, and resource aliases do not create visits', () => {
  const turn = {
    blocks: [
      tool('old-query', { element_class: 'asset' }, { toolName: 'business_data_search' }),
      tool('old-execution', { operation_key: 'review' }, { toolName: 'execute_operation' }),
      tool('old-resource', { resource_type: 'object', key: 'asset' }),
      tool('string-input', JSON.stringify({ resource: 'object', key: 'asset' })),
      ...[
        ['objects', 'asset'], ['entity', 'asset'], ['entities', 'asset'],
        ['operations', 'review'], ['logic', 'review'], ['logics', 'review'],
      ].map(([resource, key]) => tool(resource, { resource, key })),
    ],
  };
  assert.deepEqual(stepsForTurn(graph, turn, 'package-demo'), []);
});

test('replay ignores alternate ontology reference fields and collection names', () => {
  const turn = {
    blocks: [tool('alternate-fields', {}, {
      parsedOutput: {
        vertices: [{ id: 'object:asset' }],
        links: [{ source: 'asset', target: 'supplier' }],
        paths: [{ source: 'asset', target: 'supplier' }],
        relations: [{ source: 'asset', target: 'supplier' }],
        nodes: [
          { node_id: 'object:asset' }, { nodeId: 'object:supplier' }, { entity_type: 'asset' },
          { resource_type: 'object', key: 'asset' },
        ],
        relationships: [
          { from: 'asset', to: 'supplier' }, { start: 'asset', end: 'supplier' },
          { start_node: 'asset', end_node: 'supplier' }, { source_id: 'asset', target_id: 'supplier' },
        ],
      },
    })],
  };
  assert.deepEqual(stepsForTurn(graph, turn, 'package-demo'), []);
});

test('replay consumes parsed output without reparsing raw or unnormalized payloads', () => {
  const output = { hits: [{ resource: 'object', key: 'asset' }] };
  const turn = {
    blocks: [
      tool('raw', {}, { output: JSON.stringify(output) }),
      tool('projection', {}, { outputProjection: output }),
      tool('unparsed', {}, { parsedOutput: JSON.stringify(output) }),
      tool('untyped-root', {}, { parsedOutput: { source_path: 'objects/asset.md' } }),
    ],
  };
  assert.deepEqual(stepsForTurn(graph, turn, 'package-demo'), []);
});

test('package selection ignores obsolete selected ontology argument aliases', () => {
  const selected = { selected_ontology_id: 'package-old', selected_ontology_version: '1.0.0' };
  const turns = prepareGraphReasoningTurns([{
    blocks: [tool('old-scope', selected, { parsedOutput: selected })],
  }]);
  assert.deepEqual(resolveGraphReasoningSelection(turns), { ontologyId: '', version: '' });
});

test('nested canonical child items retain references and isolate repeated tool identifiers', () => {
  const turn = {
    status: 'running',
    blocks: [{
      kind: 'subagent',
      group: {
        children: [
          { items: [tool('shared-call', { resource: 'object', key: 'asset' }, { status: 'running' })] },
          {
            items: [{
              kind: 'subagent', subtype: 'group', children: [
                { items: [tool('shared-call', { resource: 'object', key: 'supplier' })] },
              ]
            }]
          },
        ]
      },
    }],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.equal(steps.length, 2);
  assert.equal(new Set(steps.map((step) => step.key)).size, 2);
  assert.deepEqual(steps.map((step) => step.live), [true, false]);
});

test('explicit tool scope excludes another package even when nodes have the same names', () => {
  const turn = {
    blocks: [tool('read', { ontology_id: 'package-first', resource: 'object', key: 'asset' })],
  };
  assert.equal(stepsForTurn(graph, turn, 'package-first').length, 1);
  assert.deepEqual(stepsForTurn(graph, turn, 'package-second'), []);
});

test('unscoped calls in a turn using multiple packages cannot assume the displayed package', () => {
  const turn = {
    blocks: [
      tool('first', { ontology_id: 'package-first', resource: 'object', key: 'asset' }),
      tool('second', { ontology_id: 'package-second', resource: 'object', key: 'supplier' }),
      tool('unknown', { resource: 'operation', key: 'review' }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-first');
  assert.deepEqual(steps.map((step) => step.nodeIds), [['object:asset']]);
});

test('missing and equal timestamps keep source order stable across updates to a tool call', () => {
  const turn = {
    status: 'running',
    blocks: [
      tool('first', { resource: 'object', key: 'asset' }, { status: 'running' }),
      tool('second', { resource: 'object', key: 'supplier' }),
      tool('first', { resource: 'object', key: 'asset' }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(steps.map((step) => step.nodeIds), [['object:asset'], ['object:supplier']]);
  assert.ok(steps.every((step) => !step.live));
});

test('automatic selection uses the latest parallel call instead of the last child in the group', () => {
  const turn = {
    blocks: [{
      kind: 'subagent',
      group: {
        children: [
          {
            items: [tool('latest', { ontology_id: 'package-latest', resource: 'object', key: 'asset' },
              { startedAt: 3000 })],
          },
          {
            items: [tool('earlier', { ontology_id: 'package-earlier', resource: 'object', key: 'asset' },
              { startedAt: 2000 })],
          },
        ]
      },
    }],
  };
  assert.deepEqual(resolveGraphReasoningSelection(prepareGraphReasoningTurns([turn])), {
    ontologyId: 'package-latest', version: '',
  });
});

test('parallel calls from different versions select and replay the same snapshot', () => {
  const versioned = (key, node, version, startedAt) => tool(key, {
    ontology_id: 'package-demo', resource: 'object', key: node,
  }, { startedAt, parsedOutput: { ontology_id: 'package-demo', ontology_version: version } });
  const turn = {
    blocks: [{
      kind: 'subagent',
      group: {
        children: [
          { items: [versioned('latest', 'asset', '2.0.0', 2000)] },
          { items: [versioned('earlier', 'supplier', '1.0.0', 1000)] },
        ],
      },
    }, tool('unversioned', { resource: 'object', key: 'supplier' }, { startedAt: 3000 })],
  };
  const preparedTurns = prepareGraphReasoningTurns([turn]);
  const selection = resolveGraphReasoningSelection(preparedTurns);
  assert.deepEqual(selection, { ontologyId: 'package-demo', version: '2.0.0' });
  for (const [version, node] of [['2.0.0', 'asset'], ['1.0.0', 'supplier']]) {
    const steps = buildConversationGraphReasoningSteps({ ...graph, version }, preparedTurns, selection.ontologyId);
    assert.deepEqual(steps.map((step) => step.nodeIds), [[`object:${node}`]]);
  }
});

test('selection and replay reuse normalized calls without rereading their payloads', () => {
  let inputReads = 0;
  const turn = {
    blocks: [{
      key: 'read', kind: 'tool', toolName: 'ontology_context',
      get input() {
        inputReads += 1;
        return { ontology_id: 'package-demo', resource: 'object', key: 'asset' };
      },
    }],
  };
  const preparedTurns = prepareGraphReasoningTurns([turn]);
  const selection = resolveGraphReasoningSelection(preparedTurns);
  assert.equal(buildConversationGraphReasoningSteps(graph, preparedTurns, selection.ontologyId).length, 1);
  assert.equal(buildConversationGraphReasoningSteps(graph, preparedTurns, selection.ontologyId).length, 1);
  assert.equal(inputReads, 1);
});

test('evidence receipts on tool projections leave replay steps and nodes unchanged', () => {
  const receipt = {
    contract: 'EvidenceReceipt/v1',
    evidence_class: 'runtime',
    kind: 'provider_query',
    subject: { ontology_id: 'package-demo', resource: 'object', key: 'supplier' },
    derived_from: ['ont_ev_aaaaaaaaaaaa_bbbbbbbbbbbb_cccccccc_dddddddddddddddd'],
  };
  const wrapper = { contract: 'ToolEvidenceProjection/v1', evidence_receipts: [receipt] };
  const output = { nodes: [{ id: 'object:asset', type: 'object' }] };
  const turnWith = (queryExtra = {}, readExtra = {}) => ({
    status: 'finished',
    blocks: [
      tool('query', {}, { toolName: 'business_data_search', parsedOutput: output, ...queryExtra }),
      tool('read', { resource: 'operation', key: 'review' }, readExtra),
    ],
  });
  const baseline = stepsForTurn(graph, turnWith(), 'package-demo');
  // The conversation model keeps receipts on outputProjection and out of parsedOutput.
  const projected = stepsForTurn(graph, turnWith(
    { outputProjection: { ...output, evidence_receipts: [receipt] } },
    { outputProjection: wrapper },
  ), 'package-demo');
  // Even a leaked receipt key is not an ontology reference for replay.
  const leaked = stepsForTurn(graph, turnWith(
    { parsedOutput: { ...output, evidence_receipts: [receipt] } },
    { parsedOutput: wrapper },
  ), 'package-demo');

  assert.deepEqual(baseline.map((step) => step.nodeIds), [['object:asset'], ['operation:review']]);
  assert.deepEqual(projected, baseline);
  assert.deepEqual(leaked, baseline);
  assert.deepEqual(
    [...buildReasoningFrame(graph, projected).visitedNodes],
    [...buildReasoningFrame(graph, baseline).visitedNodes],
  );
});
