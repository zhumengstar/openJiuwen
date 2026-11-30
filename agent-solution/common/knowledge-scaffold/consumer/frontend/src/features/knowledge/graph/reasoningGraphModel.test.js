// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import {
  buildConversationGraphReasoningSteps, prepareGraphReasoningTurns, resolveGraphReasoningSelection,
} from './graphRuntime.js';
import { buildReasoningFrame } from './reasoningGraphModel.js';
import { layoutOntologyGraph, ontologyEdgePath } from './ontologyGraphLayout.js';

// All nodes, identifiers, and tool calls in these tests are synthetic.
const graph = {
  nodes: [
    {
      id: 'operation:review', type: 'operation', key: 'review', label: '示例审核', source: 'operations/review.md'
    },
    {
      id: 'object:asset', type: 'object', key: 'asset', label: '示例资产', source: 'objects/asset.md'
    },
    {
      id: 'object:request', type: 'object', key: 'request', label: '示例申请', source: 'objects/request.md'
    },
    { id: 'object:unrelated', type: 'object', key: 'unrelated', label: '独立对象' },
  ],
  edges: [
    { source: 'operation:review', target: 'object:asset', type: 'uses' },
    { source: 'object:asset', target: 'object:request', type: 'references' },
  ],
};

const tool = (key, input, extra = {}) => ({
  key,
  kind: 'tool',
  toolCallId: key,
  toolName: 'ontology_context',
  status: 'finished',
  input,
  ...extra,
});
const stepsForTurn = (targetGraph, turn, ontologyId) =>
  buildConversationGraphReasoningSteps(targetGraph, prepareGraphReasoningTurns([turn]), ontologyId);

test('replay follows tool order and only matches structured references to graph nodes', () => {
  const turn = {
    runId: 'run-demo',
    status: 'running',
    blocks: [
      { kind: 'reasoning', text: 'review asset request' },
      tool('read-operation', { resource: 'operation', key: 'review' }),
      tool('read-object', { resource: 'object', key: 'asset' }, { status: 'running' }),
      tool('unrelated-tool', {}, { output: 'request asset review' }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(steps.map((step) => step.nodeIds), [['operation:review'], ['object:asset']]);
  assert.equal(steps[0].live, false);
  assert.equal(steps[1].live, true);
});

test('session replay accumulates turns and keeps repeated tool identities distinct', () => {
  const first = {
    key: 'turn-first', status: 'running',
    blocks: [tool('shared-call', { ontology_id: 'package-demo', resource: 'operation', key: 'review' }, {
      status: 'running', parsedOutput: { ontology_id: 'package-demo', ontology_version: '1.0.0' },
    })],
  };
  const next = {
    key: 'turn-next', status: 'running',
    blocks: [tool('shared-call', { resource: 'object', key: 'asset' }, { status: 'running' })],
  };
  const steps = buildConversationGraphReasoningSteps(graph, prepareGraphReasoningTurns([first, next]), 'package-demo');
  assert.deepEqual(steps.map((step) => step.turnNumber), [1, 2]);
  assert.equal(new Set(steps.map((step) => step.key)).size, 2);
  assert.deepEqual(steps.map((step) => step.live), [false, true]);
  assert.equal(buildReasoningFrame(graph, steps).edges[0].visited, false);
  assert.equal(buildReasoningFrame(graph, steps).edges[0].connected, true);
  const answerOnly = { key: 'turn-answer', status: 'finished', blocks: [] };
  const history = [first, next, answerOnly];
  assert.deepEqual(resolveGraphReasoningSelection(prepareGraphReasoningTurns(history)), {
    ontologyId: 'package-demo', version: '1.0.0',
  });
  const continued = buildConversationGraphReasoningSteps(graph, prepareGraphReasoningTurns(history), 'package-demo');
  assert.deepEqual(continued.map((step) => step.key), steps.map((step) => step.key));
  assert.equal(continued.some((step) => step.live), false);
});

test('session replay excludes older package versions including unversioned calls within those turns', () => {
  const first = {
    key: 'turn-old', status: 'finished', blocks: [
      tool('versioned', { ontology_id: 'package-demo', resource: 'operation', key: 'review' }, {
        parsedOutput: { ontology_id: 'package-demo', ontology_version: '1.0.0' },
      }),
      tool('unversioned', { resource: 'object', key: 'asset' }),
    ],
  };
  const next = {
    key: 'turn-current', status: 'finished', blocks: [
      tool('versioned', { ontology_id: 'package-demo', resource: 'object', key: 'request' }, {
        parsedOutput: { ontology_id: 'package-demo', ontology_version: '2.0.0' },
      }),
    ],
  };
  const steps = buildConversationGraphReasoningSteps(
    { ...graph, version: '2.0.0' }, prepareGraphReasoningTurns([first, next]), 'package-demo',
  );
  assert.deepEqual(steps.map((step) => step.nodeIds), [['object:request']]);
  assert.equal(steps[0].turnNumber, 2);
});

test('accessing both endpoints highlights their relation context without recording a traversal', () => {
  const steps = [
    { nodeIds: ['operation:review'] },
    { nodeIds: ['object:asset'] },
    { nodeIds: ['object:unrelated'] },
  ];
  const initial = buildReasoningFrame(graph, steps, 0);
  const linked = buildReasoningFrame(graph, steps, 1);
  const unrelated = buildReasoningFrame(graph, steps, 2);
  assert.equal(initial.edges.some((edge) => edge.visited), false);
  assert.equal(linked.edges[0].connected, true);
  assert.equal(linked.edges[0].relatedToCurrent, true);
  assert.equal(linked.edges[0].active, false);
  assert.equal(linked.edges[0].action, null);
  assert.equal(linked.edges[1].visited, false);
  assert.equal(unrelated.edges[0].visited, false);
  assert.equal(unrelated.edges[0].connected, true);
  assert.equal(unrelated.edges[0].relatedToCurrent, false);
  assert.equal(unrelated.edges.some((edge) => edge.active), false);
  assert.equal(unrelated.edges.length, graph.edges.length);
  assert.equal(buildReasoningFrame(graph, steps, -1).visitedNodes.size, 0);
  const simultaneous = buildReasoningFrame(graph, [{ nodeIds: ['operation:review', 'object:asset'] }]);
  assert.equal(simultaneous.edges[0].connected, true);
  assert.equal(simultaneous.edges.some((edge) => edge.active || edge.visited), false);
});

test('a single object query does not propagate to its incoming relations or adjacent operations', () => {
  const fanInGraph = {
    ...graph,
    edges: [...graph.edges, { source: 'object:request', target: 'object:asset', type: 'references' }],
  };
  const turn = {
    blocks: [
      tool('read-operation', { resource: 'operation', key: 'review' }),
      tool('read-request', { resource: 'object', key: 'request' }),
      tool('read-object', { resource: 'object', key: 'asset' }),
      tool('query-data', { entity: 'asset' }, {
        toolName: 'business_data_search', parsedOutput: { nodes: [{ id: 'operation:review' }] },
      }),
    ],
  };
  const steps = stepsForTurn(fanInGraph, turn, 'package-demo');
  const queried = buildReasoningFrame(fanInGraph, steps, 3);
  assert.deepEqual(steps[3].actionNodeIds, ['object:asset']);
  assert.deepEqual([...queried.activeNodes], ['object:asset']);
  assert.equal(queried.nodeActions.get('operation:review').label, '读取操作');
  assert.equal(queried.nodeActions.get('object:request').label, '读取实体');
  assert.equal(queried.nodeActions.get('object:asset').label, '查询数据');
  assert.ok(queried.edges.every((edge) => edge.connected && !edge.active && !edge.visited && !edge.action));

  const reading = buildReasoningFrame(fanInGraph, steps, 2);
  assert.equal(reading.nodeActions.get('object:asset').label, '读取实体');
  assert.ok(reading.edges.every((edge) => !edge.action));
});

test('repeated tool accesses retain the ontology topology and keep actions on their actual target', () => {
  const turn = {
    blocks: [
      tool('read-operation', { resource: 'operation', key: 'review' }),
      tool('read-object', { resource: 'object', key: 'asset' }),
      tool('query-object', { entity: 'asset', query: '示例条件' }, { toolName: 'business_data_search' }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  const frame = buildReasoningFrame(graph, steps);
  assert.equal(frame.edges.length, graph.edges.length);
  assert.equal(frame.edges[0].connected, true);
  assert.equal(frame.edges[0].relatedToCurrent, true);
  assert.equal(frame.edges[1].connected, false);
  assert.equal(frame.nodeActions.get('object:asset').label, '查询数据');
  assert.equal(frame.nodeActions.get('operation:review').label, '读取操作');
  assert.equal(frame.edges.some((edge) => edge.visited || edge.action), false);

  const earlier = buildReasoningFrame(graph, steps, 1);
  assert.equal(earlier.nodeActions.get('object:asset').label, '读取实体');
  assert.equal(buildReasoningFrame(graph, steps, 0).edges[0].connected, false);
  assert.equal(buildReasoningFrame(graph, steps, -1).edges.some((edge) => edge.connected), false);
});

test('an explicit relation record activates only its matching link and survives later unrelated accesses', () => {
  const turn = {
    blocks: [
      tool('read-request', { resource: 'object', key: 'request' }),
      tool('query-path', { entity: 'asset' }, {
        toolName: 'business_data_search',
        parsedOutput: { relationships: [{ source: 'review', target: 'asset', type: 'uses' }] },
      }),
      tool('query-object', { entity: 'asset' }, { toolName: 'business_data_search' }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(steps[1].relations, [{ source: 'operation:review', target: 'object:asset', type: 'uses' }]);
  const linked = buildReasoningFrame(graph, steps, 1);
  assert.equal(linked.edges[0].active, true);
  assert.equal(linked.edges[0].action.label, '查询数据');
  assert.equal(linked.edges[1].action, null);
  assert.equal(linked.nodeActions.has('operation:review'), false);
  const later = buildReasoningFrame(graph, steps, 2);
  assert.equal(later.edges[0].visited, true);
  assert.equal(later.edges[0].active, false);
  assert.equal(later.edges[0].action.key, steps[1].key);
  assert.equal(later.nodeActions.get('object:asset').key, steps[2].key);
  assert.equal(buildReasoningFrame(graph, steps, 0).edges[0].action, null);
});

test('relation matching respects direction, type, and ambiguity between parallel links', () => {
  const parallel = {
    ...graph,
    edges: [...graph.edges, { source: 'operation:review', target: 'object:asset', type: 'mentions' }],
  };
  const frameFor = (relation, targetGraph = parallel) => {
    const turn = {
      blocks: [tool('query', { entity: 'asset' }, {
        toolName: 'business_data_search', parsedOutput: { relationships: [relation] },
      })],
    };
    return buildReasoningFrame(targetGraph, stepsForTurn(targetGraph, turn, 'package-demo'));
  };
  const endpoints = { source: 'review', target: 'asset' };
  assert.deepEqual(frameFor({ ...endpoints, type: 'uses' }).edges.map((edge) => edge.visited), [true, false, false]);
  assert.ok(frameFor(endpoints).edges.every((edge) => !edge.visited));
  assert.ok(frameFor({ ...endpoints, type: 'unknown' }).edges.every((edge) => !edge.visited));
  assert.ok(frameFor({ source: 'asset', target: 'review', type: 'uses' }).edges.every((edge) => !edge.visited));
  assert.equal(frameFor(endpoints, graph).edges[0].visited, true);
  const ambiguous = {
    ...graph, nodes: [...graph.nodes, { id: 'object:review', type: 'object', key: 'review' }],
  };
  assert.ok(frameFor({ ...endpoints, type: 'uses' }, ambiguous).edges.every((edge) => !edge.visited));
});

test('relation matching uses canonical types without borrowing labels or type aliases', () => {
  const targetGraph = {
    ...graph,
    edges: [
      { source: 'object:asset', target: 'object:request', type: 'references', label: '审核依据' },
      { source: 'object:asset', target: 'object:request', type: 'related' },
    ],
  };
  for (const fields of [{ type: '审核依据' }, { relation_type: 'references' }, { label: 'references' }]) {
    const steps = stepsForTurn(targetGraph, {
      blocks: [tool('query', { entity: 'asset' }, {
        toolName: 'business_data_search',
        parsedOutput: { edges: [{ source: 'asset', target: 'request', ...fields }] },
      })],
    }, 'package-demo');
    assert.ok(buildReasoningFrame(targetGraph, steps).edges.every((edge) => !edge.visited));
  }
});

test('context actions use the requested resource when output also references other node types', () => {
  const turn = {
    blocks: [tool('read-operation', { resource: 'operation', key: 'review' }, {
      parsedOutput: { nodes: [{ id: 'object:asset' }] },
    })],
  };
  const [step] = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(step.nodeIds, ['operation:review']);
  assert.deepEqual(step.actionNodeIds, ['operation:review']);
  assert.equal(step.resource, 'operation');
  assert.equal(step.label, '读取操作');
});

test('execution, search, and unknown tools keep distinct action labels', () => {
  const labels = [
    ['execute_script', '执行计算'],
    ['ontology_evidence_search', '检索本体证据'],
    ['synthetic_unknown', '访问本体'],
  ];
  labels.forEach(([toolName, expected]) => {
    const [step] = stepsForTurn(graph, {
      blocks: [tool('action', { operation_key: 'review' }, {
        toolName, parsedOutput: { nodes: [{ id: 'operation:review' }] },
      })],
    }, 'package-demo');
    assert.equal(step.label, expected);
  });
});

test('automatic selection reads the ontology version from a structured tool projection', () => {
  const turn = {
    blocks: [tool('read', { ontology_id: 'package-demo', resource: 'object', key: 'asset' }, {
      parsedOutput: { ontology_id: 'package-demo', ontology_version: '1.2.0' },
    })],
  };
  const preparedTurns = prepareGraphReasoningTurns([turn]);
  assert.deepEqual(resolveGraphReasoningSelection(preparedTurns), { ontologyId: 'package-demo', version: '1.2.0' });
  assert.deepEqual(resolveGraphReasoningSelection(preparedTurns, { ontologyId: 'package-demo', version: '1.0.0' }), {
    ontologyId: 'package-demo', version: '1.0.0',
  });
});

test('another package cannot activate identically named nodes', () => {
  const turn = {
    blocks: [tool('foreign', { ontology_id: 'package-other', resource: 'object', key: 'asset' })],
  };
  assert.deepEqual(stepsForTurn(graph, turn, 'package-demo'), []);
  const mixed = {
    blocks: [
      tool('matching', { ontology_id: 'package-demo', resource: 'object', key: 'asset' }),
      tool('foreign', { ontology_id: 'package-other', resource: 'object', key: 'request' }),
    ],
  };
  const steps = stepsForTurn(graph, mixed, 'package-demo');
  assert.deepEqual(steps.map((step) => step.nodeIds), [['object:asset']]);
});

test('automatic selection never borrows a version from a different package', () => {
  const turn = {
    blocks: [
      tool('old', { ontology_id: 'package-old' }, {
        parsedOutput: { ontology_id: 'package-old', ontology_version: '9.0.0' },
      }),
      tool('new', { ontology_id: 'package-new', resource: 'object', key: 'asset' }),
    ]
  };
  assert.deepEqual(resolveGraphReasoningSelection(prepareGraphReasoningTurns([turn])), {
    ontologyId: 'package-new', version: '',
  });
});

test('references from another version cannot activate the displayed snapshot', () => {
  const turn = {
    blocks: [tool('wrong-version', { ontology_id: 'package-demo', resource: 'object', key: 'asset' }, {
      parsedOutput: { ontology_id: 'package-demo', ontology_version: '2.0.0' },
    })]
  };
  assert.deepEqual(stepsForTurn({ ...graph, version: '1.0.0' }, turn, 'package-demo'), []);
});

test('finishing one tool call updates its step and terminal runs never keep pulsing', () => {
  const turn = {
    runId: 'run-demo',
    status: 'cancelled',
    blocks: [
      tool('same-call', { resource: 'object', key: 'asset' }, { status: 'running' }),
      tool('same-call', { resource: 'object', key: 'asset' }, { status: 'error', error: 'synthetic error' }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.equal(steps.length, 1);
  assert.equal(steps[0].live, false);
  assert.equal(steps[0].error, true);
});

test('an explicit resource type disambiguates an operation and object with the same key', () => {
  const ambiguousGraph = {
    nodes: [
      { id: 'operation:shared', type: 'operation', key: 'shared' },
      { id: 'object:shared', type: 'object', key: 'shared' },
    ], edges: []
  };
  const turn = { blocks: [tool('read', { resource: 'operation', key: 'shared' })] };
  const steps = stepsForTurn(ambiguousGraph, turn, 'package-demo');
  assert.deepEqual(steps[0].nodeIds, ['operation:shared']);
});

test('context action labels follow the declared resource with opaque node identifiers', () => {
  const targetGraph = {
    nodes: [{ id: 'node-demo', type: 'operation', key: 'review' }], edges: [],
  };
  const [step] = stepsForTurn(targetGraph, {
    blocks: [tool('read', { resource: 'operation', key: 'review' })],
  }, 'package-demo');
  assert.equal(step.label, '读取操作');
});

test('relation lookup avoids scanning every edge for each historical relation', () => {
  const edges = Array.from({ length: 128 }, (_, index) => ({
    source: `node-${index}`, target: `node-${index + 1}`, type: 'related',
  }));
  let sourceReads = 0;
  const steps = edges.slice(0, 64).map((edge, index) => ({
    key: `step-${index}`, nodeIds: [edge.source, edge.target],
    relations: [{
      get source() { sourceReads += 1; return edge.source; },
      target: edge.target, type: edge.type,
    }],
  }));
  const frame = buildReasoningFrame({ edges }, steps);
  assert.equal(frame.edges.filter((edge) => edge.visited).length, steps.length);
  assert.ok(sourceReads <= steps.length * 2, 'Each relation should look up its endpoint pair directly');
});

test('script arguments and ordinary result records cannot become execution targets', () => {
  const turn = {
    blocks: [tool('execute', {
      operation_key: 'review',
      arguments: { name: 'asset', key: 'request', object: 'unrelated' },
    }, {
      toolName: 'execute_script',
      parsedOutput: { records: [{ name: 'asset', key: 'request' }] },
    })],
  };
  const [step] = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(step.actionNodeIds, ['operation:review']);
  assert.deepEqual(step.nodeIds, ['operation:review']);
  assert.deepEqual(step.relations, []);
});

test('exact identifiers preserve punctuation and ambiguous aliases fail closed', () => {
  const targetGraph = {
    nodes: [
      { id: 'object:asset_a', type: 'object', key: 'asset_a', label: 'shared' },
      { id: 'object:asset-a', type: 'object', key: 'asset-a', label: 'shared' },
    ],
    edges: [],
  };
  for (const key of ['asset_a', 'asset-a']) {
    const turn = { blocks: [tool('read', { resource: 'object', key })] };
    const [step] = stepsForTurn(targetGraph, turn, 'package-demo');
    assert.deepEqual(step.nodeIds, [`object:${key}`]);
  }
  const ambiguous = { blocks: [tool('read', { resource: 'object', key: 'shared' })] };
  const wrongType = { blocks: [tool('read', { resource: 'operation', key: 'asset_a' })] };
  assert.deepEqual(stepsForTurn(targetGraph, ambiguous, 'package-demo'), []);
  assert.deepEqual(stepsForTurn(targetGraph, wrongType, 'package-demo'), []);
});

test('parallel child tools replay in start order rather than child traversal or completion order', () => {
  const turn = {
    blocks: [{
      kind: 'subagent',
      group: {
        children: [
          {
            items: [
              tool('first', { resource: 'operation', key: 'review' }, { startedAt: 1000, endedAt: 9000 }),
              tool('third', { resource: 'object', key: 'request' }, { startedAt: 3000, endedAt: 4000 }),
            ]
          },
          { items: [tool('second', { resource: 'object', key: 'asset' }, { startedAt: 2000, endedAt: 5000 })] },
        ],
      },
    }],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(steps.map((step) => step.nodeIds[0]), ['operation:review', 'object:asset', 'object:request']);
  assert.deepEqual(steps.map((step) => step.timestamp), [1000, 2000, 3000]);
});

test('the shared event order takes precedence over clock skew between child tools', () => {
  const turn = {
    blocks: [
      tool('second', { resource: 'object', key: 'asset' }, { sourceOrder: 2, startedAt: 1000 }),
      tool('first', { resource: 'operation', key: 'review' }, { sourceOrder: 1, startedAt: 2000 }),
      tool('third', { resource: 'object', key: 'request' }, { sourceOrder: 3, startedAt: 1000 }),
    ],
  };
  const steps = stepsForTurn(graph, turn, 'package-demo');
  assert.deepEqual(steps.map((step) => step.nodeIds[0]), ['operation:review', 'object:asset', 'object:request']);
});

test('context projections retain their nested version and tool inputs retain their package scope', () => {
  const turn = {
    blocks: [tool('read', { ontology_id: 'package-demo', resource: 'object', key: 'asset' }, {
      parsedOutput: {
        ontology_id: 'package-demo', resource: 'object', key: 'asset',
        context_meta: { ontology_version: '1.2.0', source_path: 'objects/asset.md' },
      },
    })],
  };
  assert.deepEqual(resolveGraphReasoningSelection(prepareGraphReasoningTurns([turn])), {
    ontologyId: 'package-demo', version: '1.2.0',
  });
  assert.deepEqual(stepsForTurn({ ...graph, version: '1.0.0' }, turn, 'package-demo'), []);
});

test('unscoped calls in an earlier package cannot leak into another package replay', () => {
  const turns = [
    {
      key: 'first', blocks: [
        tool('scoped', { ontology_id: 'package-first', resource: 'operation', key: 'review' }),
        tool('unscoped', { resource: 'object', key: 'request' }),
      ]
    },
    { key: 'second', blocks: [tool('scoped', { ontology_id: 'package-second', resource: 'object', key: 'asset' })] },
  ];
  const steps = buildConversationGraphReasoningSteps(graph, prepareGraphReasoningTurns(turns), 'package-second');
  assert.deepEqual(steps.map((step) => step.nodeIds), [['object:asset']]);
  assert.equal(steps[0].turnNumber, 2);
});

test('nested subagent references and truncated structured projections remain replayable', () => {
  const turn = {
    runId: 'run-demo',
    status: 'finished',
    blocks: [{
      kind: 'subagent',
      group: {
        children: [{
          items: [tool('nested', {}, {
            output: '{"hits":[',
            parsedOutput: { hits: [{ resource: 'object', key: 'asset', source_path: 'objects/asset.md' }] },
          })]
        }]
      },
    }],
  };
  assert.deepEqual(stepsForTurn(graph, turn, 'package-demo')[0].nodeIds, ['object:asset']);
});

test('radial positions remain fixed as playback advances and edge geometry is finite', () => {
  const layout = layoutOntologyGraph(graph.nodes);
  assert.equal(layout.positions.size, graph.nodes.length);
  const operation = layout.positions.get('operation:review');
  const object = layout.positions.get('object:asset');
  assert.ok(Math.hypot(operation.x - 360, operation.y - 360) < Math.hypot(object.x - 360, object.y - 360));
  const edge = ontologyEdgePath(operation, object);
  assert.equal(edge.path.includes('NaN'), false);
  assert.ok(Number.isFinite(edge.label.x) && Number.isFinite(edge.label.y));
  for (const [source, target] of [[operation, object], [object, operation]]) {
    const { angle } = ontologyEdgePath(source, target).label;
    assert.ok(angle >= -90 && angle <= 90, 'Link labels remain upright in either direction');
  }
});
