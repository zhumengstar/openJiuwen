// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { JSDOM } from 'jsdom';
import React, { act } from 'react';
import { createServer } from 'vite';

const vite = await createServer({
  root: fileURLToPath(new URL('../', import.meta.url)),
  appType: 'custom', logLevel: 'silent', server: { middlewareMode: true },
  plugins: [{
    name: 'deferred-chat-graph',
    enforce: 'pre',
    resolveId(source, importer) {
      if (source === '../knowledge' && importer?.replaceAll('\\', '/').endsWith('/chat/ChatWorkspace.jsx')) {
        return '\0test-knowledge-feature';
      }
      return null;
    },
    load(id) {
      if (id !== '\0test-knowledge-feature') {
        return null;
      }
      return [
        "export {",
        "  packageDisplayLabel,",
        "  packagePluginReason,",
        "} from '/src/features/knowledge/lib/packagePresentation.js';",
        'export const loadOntologyReasoningGraph = () => globalThis.loadOntologyGraphModuleForTest();',
      ].join('\n');
    },
  }],
});
const { default: OntologyReasoningGraph } = await vite.ssrLoadModule(
  '/src/features/knowledge/graph/OntologyReasoningGraph.jsx',
);
const { default: OntologyGraphPanel } = await vite.ssrLoadModule(
  '/src/features/knowledge/graph/OntologyGraphPanel.jsx',
);
const { default: TracePanel } = await vite.ssrLoadModule('/src/features/chat/components/TracePanel.jsx');
const { default: ChatWorkspace } = await vite.ssrLoadModule('/src/features/chat/ChatWorkspace.jsx');
const { AuthCtx } = await vite.ssrLoadModule('/src/features/auth/useAuthContext.js');
const { buildConversationViewModel } = await vite.ssrLoadModule('/src/features/chat/lib/conversationModel.js');
const { setAuthToken } = await vite.ssrLoadModule('/src/shared/api/auth.js');
after(() => vite.close());

// Synthetic graph and trace data; no customer or runtime data is used.
const graph = {
  name: '示例知识包', version: '1.0.0',
  nodes: [
    { id: 'operation:review', type: 'operation', key: 'review', label: '示例审核' },
    { id: 'object:asset', type: 'object', key: 'asset', label: '示例资产' },
    { id: 'object:request', type: 'object', key: 'request', label: '示例申请' },
  ],
  edges: [{ source: 'operation:review', target: 'object:asset', type: 'uses', origin: 'ontology_definition' }],
};
const turn = (keys = ['review', 'asset'], status = 'running') => ({
  key: 'turn-demo', runId: 'run-demo', status,
  blocks: keys.map((key, index) => ({
    key: `call-${index}`, kind: 'tool', toolName: 'ontology_context', status,
    input: { resource: key === 'review' ? 'operation' : 'object', key },
  })),
});
const jsonResponse = (data, status = 200) => new Response(JSON.stringify(data), {
  status, headers: { 'Content-Type': 'application/json' },
});

const staticGraph = {
  ...graph,
  stats: { operation_count: 1, object_count: 2 },
  nodes: graph.nodes.map((node) => node.key === 'request' ? node : {
    ...node, source: `${node.type === 'operation' ? 'operations' : 'objects'}/${node.key}.md`,
  }),
  edges: [
    { ...graph.edges[0], confidence: 'explicit', origin: 'document_link' },
    {
      source: 'object:asset', target: 'object:request', type: 'references',
      confidence: 'inferred', origin: 'text_match',
    },
  ],
};

const neighborhoodGraph = {
  ...staticGraph,
  nodes: [...staticGraph.nodes, { id: 'object:isolated', type: 'object', label: '示例独立对象' }],
  edges: [
    ...staticGraph.edges,
    { source: 'object:request', target: 'operation:review', type: 'references' },
    { source: 'object:request', target: 'object:asset', type: 'mentions', origin: 'text_match' },
    { source: 'operation:review', target: 'object:asset', type: 'mentions', origin: 'text_match' },
    { source: 'object:asset', target: 'object:missing', type: 'references' },
  ],
};

async function withGraph(fetchImpl, run, testGlobals = {}) {
  const dom = new JSDOM('<!doctype html><div id="root"></div>', { url: 'http://localhost/' });
  const replacements = {
    window: dom.window, document: dom.window.document, HTMLElement: dom.window.HTMLElement,
    Event: dom.window.Event, KeyboardEvent: dom.window.KeyboardEvent, localStorage: dom.window.localStorage,
    IS_REACT_ACT_ENVIRONMENT: true, fetch: fetchImpl,
    ...testGlobals,
  };
  const originals = new Map(Object.keys(replacements).map((key) =>
    [key, Object.getOwnPropertyDescriptor(globalThis, key)],
  ));
  Object.entries(replacements).forEach(([key, value]) =>
    Object.defineProperty(globalThis, key, { configurable: true, writable: true, value }),
  );
  await setAuthToken('synthetic-graph-session');
  dom.window.localStorage.setItem('onto_agent_workspace_id', 'workspace_demo');
  const { createRoot } = await import('react-dom/client');
  const root = createRoot(document.getElementById('root'));
  const flush = () => act(() => new Promise((resolve) => setTimeout(resolve, 0)));
  const render = async (props = {}, component = OntologyReasoningGraph) => {
    await act(() => root.render(React.createElement(component, {
      ontologyId: 'package-demo', version: '1.0.0', scopeKey: 'workspace_demo:session_demo', turns: [turn()], ...props,
    })));
    await flush();
  };
  const click = async (selector) => {
    const button = document.querySelector(selector);
    assert.ok(button, `Missing control: ${selector}`);
    await act(() => button.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true })));
  };
  try {
    await run({ render, click, flush });
  } finally {
    await act(() => root.unmount());
    dom.window.close();
    originals.forEach((descriptor, key) => {
      if (descriptor) {
        Object.defineProperty(globalThis, key, descriptor);
      } else {
        delete globalThis[key];
      }
    });
  }
}

test('live accesses update nodes, pause keeps a snapshot, and following catches up', async () => {
  await withGraph(async () => jsonResponse(graph), async ({ render, click }) => {
    await render();
    const visited = () => document.querySelector('.reasoning-visited-count b').textContent;
    assert.equal(visited(), '2');
    assert.equal(document.querySelector('[data-node-id="object:asset"]').dataset.state, 'active');
    await click('[aria-label="暂停联动"]');
    await render({ turns: [turn(['review', 'asset', 'request'])] });
    assert.equal(visited(), '2');
    assert.equal(document.querySelector('.reasoning-status').textContent, '回放已暂停');
    await click('.reasoning-follow');
    assert.equal(visited(), '3');
    assert.equal(document.querySelector('[data-node-id="object:request"]').dataset.state, 'active');
  });
});

test('the canvas distinguishes reading an entity from querying its data during replay', async () => {
  await withGraph(async () => jsonResponse(graph), async ({ render, click }) => {
    const queryTurn = turn(['review', 'asset'], 'finished');
    queryTurn.blocks.push({
      key: 'query-data', kind: 'tool', toolName: 'business_data_search', status: 'finished',
      input: { entity: 'asset' },
    });
    await render({ turns: [queryTurn] });
    const node = () => document.querySelector('[data-node-id="object:asset"]');
    const nodeAction = () => node().querySelector('.reasoning-node-action').textContent;
    const edge = () => document.querySelector('.reasoning-edge');
    assert.equal(nodeAction(), '查询数据');
    assert.equal(document.querySelector('.reasoning-edge-label'), null);
    assert.equal(document.querySelector('.reasoning-edge-flow'), null);
    assert.equal(edge().dataset.state, 'related');
    assert.equal(edge().dataset.emphasized, 'true');
    assert.equal(document.querySelectorAll('.reasoning-node').length, graph.nodes.length);
    assert.equal(document.querySelectorAll('.reasoning-edge').length, graph.edges.length);
    assert.equal(node().querySelector('.reasoning-node-label').textContent, '示例资产');
    assert.equal(edge().querySelector('title').textContent, '两端节点已访问 · 本体关系：使用');

    await click('[aria-label^="步骤 2："]');
    assert.equal(nodeAction(), '读取实体');
    assert.equal(document.querySelector('.reasoning-edge-label'), null);
    await click('[aria-label^="步骤 1："]');
    assert.equal(document.querySelector('.reasoning-edge-label'), null);
    assert.equal(edge().dataset.state, 'unvisited');
    assert.equal(edge().dataset.emphasized, 'false');
    assert.equal(edge().querySelector('title').textContent, '本体关系：使用');
    assert.equal(document.querySelector('.reasoning-node-action').textContent, '读取操作');
  });
});

test('a recorded relation animates without marking other links into the same object', async () => {
  const fanInGraph = {
    ...graph,
    edges: [...graph.edges, { source: 'object:request', target: 'object:asset', type: 'references' }],
  };
  await withGraph(async () => jsonResponse(fanInGraph), async ({ render, click }) => {
    const queryTurn = turn(['review', 'request', 'asset']);
    queryTurn.blocks.push({
      key: 'query-path', kind: 'tool', toolName: 'business_data_search', status: 'running',
      input: { entity: 'asset' },
      parsedOutput: { relationships: [{ source: 'review', target: 'asset', type: 'uses' }] },
    });
    await render({ turns: [queryTurn] });
    assert.equal(document.querySelectorAll('.reasoning-edge-label').length, 1);
    assert.equal(document.querySelector('.reasoning-edge-label').textContent, '查询数据');
    assert.equal(document.querySelectorAll('.reasoning-edge-flow').length, 1);
    assert.equal(document.querySelectorAll('.reasoning-edge[data-state="related"]').length, 1);
    assert.match(document.querySelector('.reasoning-edge > title').textContent, /查询数据.*使用/u);
    await click('[aria-label^="步骤 3："]');
    assert.equal(document.querySelector('.reasoning-edge-label'), null);
    assert.equal(document.querySelector('.reasoning-edge-flow'), null);
    await click('[aria-label^="步骤 4："]');
    assert.equal(document.querySelectorAll('.reasoning-edge-label').length, 1);
    assert.equal(document.querySelector('.reasoning-edge-flow'), null);
  });
});

test('current actions stay emphasized among many related nodes and dim only when the next step starts', async () => {
  const queryGraph = {
    ...graph,
    nodes: [...graph.nodes,
      { id: 'object:record', type: 'object', key: 'record', label: '示例记录' },
      { id: 'object:rule', type: 'object', key: 'rule', label: '示例规则' },
    ],
    edges: [...graph.edges, ...['request', 'record', 'rule'].map((key) => ({
      source: `object:${key}`, target: 'object:asset', type: 'references',
    }))],
  };
  await withGraph(async () => jsonResponse(queryGraph), async ({ render, click }) => {
    const currentTurn = turn(['review', 'asset', 'request', 'record', 'rule']);
    currentTurn.blocks.push({
      key: 'query-asset', kind: 'tool', toolName: 'business_data_search', status: 'running',
      input: { entity: 'asset' }, parsedOutput: { relationships: queryGraph.edges },
    });
    await render({ turns: [currentTurn] });
    const action = (key) => document.querySelector(`[data-node-id="${key}"] .reasoning-node-action`);
    assert.equal(document.querySelectorAll('.reasoning-node[data-state="active"]').length, 5);
    await click('[data-node-id="operation:review"]');
    assert.equal(action('object:asset').textContent, '查询数据');
    assert.equal(action('object:asset').dataset.emphasized, 'true');
    assert.equal(action('object:asset').classList.contains('reasoning-transient-label'), false);
    assert.equal(action('operation:review').dataset.emphasized, 'false',
      'Referenced nodes retain only historical actions',
    );
    for (const label of document.querySelectorAll('.reasoning-edge-label')) {
      assert.equal(label.dataset.emphasized, 'true');
      assert.equal(label.dataset.visible, 'true', 'Current recorded actions remain readable in a dense step');
    }
    const nextTurn = {
      ...currentTurn,
      blocks: [...currentTurn.blocks, {
        key: 'query-request', kind: 'tool', toolName: 'business_data_search', status: 'running',
        input: { entity: 'request' },
      }],
    };
    await render({ turns: [nextTurn] });
    assert.equal(action('object:asset').dataset.emphasized, 'false');
    assert.equal(action('object:request').dataset.emphasized, 'true');
    assert.ok([...document.querySelectorAll('.reasoning-edge-label')].every((label) =>
      label.dataset.emphasized === 'false',
    ));
    await click('[aria-label="暂停联动"]');
    assert.equal(action('object:request').dataset.emphasized, 'true', 'Pausing keeps the current action readable');
  });
});

test('history can replay, seek, select nodes, zoom, and leave fullscreen with Escape', async () => {
  await withGraph(async () => jsonResponse(graph), async ({ render, click }) => {
    await render({ turns: [turn(['review', 'asset', 'request'], 'finished')] });
    assert.equal(document.querySelector('[aria-label="重置图谱视图"]'), null);
    await click('[aria-label="从头回放"]');
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '1');
    await click('[aria-label^="步骤 2："]');
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '2');
    await click('[data-node-id="object:request"]');
    assert.match(document.querySelector('[aria-label="节点详情"]').textContent, /示例申请.*当前进度未访问/u);
    await click('[aria-label="放大图谱"]');
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /125%/u);
    await click('[aria-label="重置图谱视图"]');
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /100%/u);
    assert.equal(document.querySelector('[aria-label="重置图谱视图"]'), null);
    await click('[aria-label="全屏查看图谱"]');
    const dialog = document.querySelector('[role="dialog"]');
    assert.ok(dialog);
    await act(() => dialog.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })));
    assert.equal(document.querySelector('[role="dialog"]'), null);
  });
});

test('graph requests use the locked version and discard an old workspace response', async () => {
  let releaseOldResponse;
  const oldResponse = new Promise((resolve) => { releaseOldResponse = resolve; });
  const requests = [];
  await withGraph(async (url, options) => {
    requests.push({ url, signal: options.signal });
    return requests.length === 1 ? oldResponse : jsonResponse({ ...graph, name: '新工作空间图谱' });
  }, async ({ render, flush }) => {
    await render();
    assert.match(requests[0].url, /\/package-demo\/graph\?version=1\.0\.0$/u);
    await render({ scopeKey: 'workspace_other:session_demo' });
    assert.equal(requests[0].signal.aborted, true);
    assert.equal(document.querySelector('.reasoning-header strong').textContent, '新工作空间图谱');
    releaseOldResponse(jsonResponse({ ...graph, name: '过期响应' }));
    await flush();
    assert.equal(document.querySelector('.reasoning-header strong').textContent, '新工作空间图谱');
  });
});

test('automatic selection waits for an ontology reference and load failures can retry', async () => {
  let requests = 0;
  await withGraph(async () => {
    requests += 1;
    return requests === 1 ? jsonResponse({ error: 'synthetic unavailable' }, 503) : jsonResponse(graph);
  }, async ({ render, click, flush }) => {
    await render({ ontologyId: '', version: '', turns: [] });
    assert.match(document.body.textContent, /等待本体上下文/u);
    assert.equal(requests, 0);
    await render();
    assert.match(document.body.textContent, /本体图谱加载失败/u);
    await click('.reasoning-placeholder button');
    await flush();
    assert.ok(document.querySelector('[aria-label="本体推理图谱"]'));
    assert.equal(requests, 2);
    await render({ turns: [] });
    assert.equal(document.querySelector('.reasoning-edge[data-state="related"]'), null);
  });
});

test('new turns keep the graph, viewport, selection, and paused replay before appending accesses', async () => {
  let requests = 0;
  const first = { ...turn(['review', 'asset'], 'finished'), key: 'turn-first', runId: 'run-first' };
  first.blocks[0].input.ontology_id = 'package-demo';
  first.blocks[0].parsedOutput = { ontology_id: 'package-demo', ontology_version: '1.0.0' };
  const next = { ...turn([], 'running'), key: 'turn-next', runId: 'run-next' };
  const automatic = { ontologyId: '', version: '' };
  await withGraph(async () => { requests += 1; return jsonResponse(graph); }, async ({ render, click }) => {
    await render({ ...automatic, turns: [first] });
    await click('[aria-label="放大图谱"]');
    await click('[data-node-id="operation:review"]');
    await render({ ...automatic, turns: [first, next] });
    assert.equal(document.querySelector('.reasoning-placeholder'), null);
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '2');
    assert.match(document.querySelector('.reasoning-header').textContent, /会话累计 · 第 2 轮/u);
    assert.match(document.querySelector('.reasoning-current').textContent, /第 1 轮/u);
    assert.equal(document.querySelector('.reasoning-status').textContent, '等待本轮本体访问');
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /125%/u);
    assert.equal(document.querySelector('[data-node-id="operation:review"]').getAttribute('aria-pressed'), 'true');
    assert.equal(requests, 1);

    await click('[aria-label="暂停联动"]');
    const accessed = { ...next, blocks: turn(['request']).blocks };
    await render({ ...automatic, turns: [first, accessed] });
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '2');
    assert.equal(document.querySelector('.reasoning-status').textContent, '回放已暂停');
    await click('.reasoning-follow');
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '3');
    assert.equal(document.querySelector('[data-node-id="object:request"]').dataset.state, 'active');
    assert.match(document.querySelector('.reasoning-current').textContent, /第 2 轮.*3\/3/u);
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /125%/u);
    const answerOnly = { ...next, key: 'turn-answer', runId: 'run-answer', status: 'finished' };
    await render({ ...automatic, turns: [first, { ...accessed, status: 'finished' }, answerOnly] });
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '3');
    assert.equal(document.querySelector('.reasoning-status').textContent, '沿用会话图谱');
    assert.equal(requests, 1);
  });
});

test('opening history restores the graph from an earlier turn without leaking it to another session', async () => {
  let requests = 0;
  const first = turn(['asset'], 'finished');
  first.blocks[0].input.ontology_id = 'package-demo';
  const answerOnly = { ...turn([], 'finished'), key: 'turn-answer' };
  await withGraph(async () => { requests += 1; return jsonResponse(graph); }, async ({ render }) => {
    await render({ ontologyId: '', version: '', turns: [first, answerOnly] });
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '1');
    assert.equal(document.querySelector('.reasoning-status').textContent, '沿用会话图谱');
    await render({ ontologyId: '', version: '', turns: [], scopeKey: 'workspace_demo:session_other' });
    assert.match(document.querySelector('.reasoning-placeholder').textContent, /等待本体上下文/u);
    assert.equal(document.querySelector('.reasoning-canvas'), null);
    assert.equal(requests, 1);
  });
});

test('trace tabs preserve the existing trace and support keyboard navigation', async () => {
  await withGraph(async () => jsonResponse(graph), async ({ render, click }) => {
    await render({
      renderGraph: () => React.createElement('p', null, 'synthetic graph'), model: { turns: [] },
    }, TracePanel);
    assert.equal(document.querySelector('[role="tabpanel"]:not([hidden])').textContent, 'synthetic graph');
    await click('[role="tab"][aria-selected="false"]');
    assert.match(document.querySelector('[role="tabpanel"]:not([hidden])').textContent, /发起对话后/u);
    const traceTab = document.querySelector('[role="tab"][aria-selected="true"]');
    await act(() => traceTab.dispatchEvent(new KeyboardEvent('keydown', { key: 'Home', bubbles: true })));
    assert.equal(document.querySelector('[role="tabpanel"]:not([hidden])').textContent, 'synthetic graph');
    assert.equal(document.activeElement.getAttribute('role'), 'tab');
  });
});

test('trace tabs retain the graph viewport, selection, and paused replay without refetching', async () => {
  let requests = 0;
  await withGraph(async () => { requests += 1; return jsonResponse(graph); }, async ({ render, click, flush }) => {
    await render({
      renderGraph: (active) => React.createElement(OntologyReasoningGraph, {
        active,
        ontologyId: 'package-demo', version: '1.0.0', scopeKey: 'workspace_demo:session_demo',
        turns: [turn(['review', 'asset'], 'finished')],
      }),
      model: { turns: [] },
    }, TracePanel);
    await click('[aria-label="放大图谱"]');
    await click('[data-node-id="object:asset"]');
    await click('[aria-label^="步骤 1："]');
    const canvas = document.querySelector('.reasoning-canvas');
    await click('[role="tab"][aria-selected="false"]');
    await click('[role="tab"][aria-selected="false"]');
    await flush();
    assert.ok(document.querySelector('.reasoning-canvas') === canvas, 'The graph remains mounted between tabs');
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /125%/u);
    assert.equal(document.querySelector('[data-node-id="object:asset"]').getAttribute('aria-pressed'), 'true');
    assert.equal(document.querySelector('.reasoning-status').textContent, '回放已暂停');
    assert.match(document.querySelector('.reasoning-current').textContent, /1\/2/u);
    assert.equal(requests, 1);
  });
});

test('chat defers graph loading until Trace opens and preserves the graph across tabs after loading', async () => {
  let resolveGraphModule;
  const graphModule = new Promise((resolve) => { resolveGraphModule = resolve; });
  let moduleLoads = 0;
  let graphRequests = 0;
  const fetchGraph = async (url) => {
    if (String(url).includes('/graph')) {
      graphRequests += 1;
      return jsonResponse(graph);
    }
    return jsonResponse({ profiles: [] });
  };
  const Workspace = (props) => React.createElement(AuthCtx.Provider, {
    value: { workspaceId: 'workspace_demo', workspaceDataReady: true },
  }, React.createElement(ChatWorkspace, props));
  await withGraph(fetchGraph, async ({ render, click, flush }) => {
    await render({
      chat: {
        currentChatId: 'session_demo', messages: [], firstSendPending: false,
        sessions: [{ id: 'session_demo', metadata: { selected_ontology_id: 'package-demo' } }],
      },
      streamManager: { getStreamState: () => ({ isLoading: false }) },
      agenticStream: {},
    }, Workspace);
    assert.equal(moduleLoads, 0, 'The collapsed Trace must not request the graph module');
    assert.equal(graphRequests, 0);
    await click('[aria-label="展开运行轨迹"]');
    assert.equal(moduleLoads, 1);
    assert.ok(document.querySelector('.tr-graph-body .ui-skeleton[aria-label="正在加载本体图谱"]'));
    assert.ok(document.querySelector('textarea'), 'Loading the graph leaves the chat input mounted');
    await click('[role="tab"][aria-selected="false"]');
    await act(async () => {
      resolveGraphModule({ default: OntologyReasoningGraph });
      await graphModule;
    });
    await flush();
    const canvas = document.querySelector('.reasoning-canvas');
    assert.ok(canvas.closest('[role="tabpanel"]').hidden, 'A late graph load must not switch the active tab');
    await click('[role="tab"][aria-selected="false"]');
    await click('[aria-label="放大图谱"]');
    await click('[data-node-id="object:asset"]');
    await click('[role="tab"][aria-selected="false"]');
    await click('[role="tab"][aria-selected="false"]');
    assert.equal(document.querySelector('.reasoning-canvas'), canvas);
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /125%/u);
    assert.equal(document.querySelector('[data-node-id="object:asset"]').getAttribute('aria-pressed'), 'true');
    assert.equal(moduleLoads, 1);
    assert.equal(graphRequests, 1);
  }, {
    loadOntologyGraphModuleForTest: () => {
      moduleLoads += 1;
      return graphModule;
    },
  });
});

test('hidden trace graph suspends replay and resumes from the same cursor', async () => {
  await withGraph(async () => jsonResponse(graph), async ({ render, click }) => {
    const timers = new Map();
    let timerId = 0;
    window.setInterval = (callback) => {
      timers.set(++timerId, callback);
      return timerId;
    };
    window.clearInterval = (id) => timers.delete(id);
    const tick = () => act(() => [...timers.values()].forEach((callback) => callback()));
    await render({
      renderGraph: (active) => React.createElement(OntologyReasoningGraph, {
        active,
        ontologyId: 'package-demo', turns: [turn(['review', 'asset', 'request'], 'finished')],
      }),
      model: { turns: [] },
    }, TracePanel);
    await click('[aria-label="从头回放"]');
    assert.equal(timers.size, 1);
    await click('[role="tab"][aria-selected="false"]');
    assert.equal(timers.size, 0, 'Hidden graph must release its replay timer');
    await tick();
    assert.match(document.querySelector('.reasoning-current').textContent, /1\/3/u);
    assert.equal(document.querySelector('.reasoning-canvas').dataset.animated, 'false');
    await click('[role="tab"][aria-selected="false"]');
    assert.equal(timers.size, 1);
    await tick();
    assert.match(document.querySelector('.reasoning-current').textContent, /2\/3/u);
    await click('[aria-label="暂停联动"]');
    await click('[role="tab"][aria-selected="false"]');
    await click('[role="tab"][aria-selected="false"]');
    assert.equal(timers.size, 0, 'Returning to the graph preserves an explicit pause');
    assert.match(document.querySelector('.reasoning-current').textContent, /2\/3/u);
  });
});

test('hydrated chat messages and parallel child calls share the same graph replay', async () => {
  const childCall = (key, startedAt, endedAt) => ({
    kind: 'tool', toolName: 'ontology_context', toolCallId: `read-${key}`, finished: true,
    input: { ontology_id: 'package-demo', resource: 'object', key },
    startTs: startedAt, endTs: endedAt,
  });
  const { turns } = buildConversationViewModel([{
    id: 'message-demo', runId: 'run-demo', role: 'assistant', status: 'finished',
    streamSegments: [
      {
        type: 'tool', finished: true, startTs: 1000, endTs: 9000,
        meta: {
          tool_name: 'ontology_context', tool_call_id: 'read-review',
          input: { ontology_id: 'package-demo', resource: 'operation', key: 'review' },
          output_projection: {
            ontology_id: 'package-demo', resource: 'operation', key: 'review',
            context_meta: { ontology_version: '1.0.0' },
          },
        },
      },
      {
        type: 'subagent_group', groupId: 'group-demo', finished: true,
        children: {
          later: { events: [childCall('request', 3000, 4000)] },
          earlier: { events: [childCall('asset', 2000, 8000)] },
        },
      },
    ],
  }]);
  const requests = [];
  await withGraph(async (url) => {
    requests.push(String(url));
    return jsonResponse(graph);
  }, async ({ render, click }) => {
    await render({ ontologyId: '', version: '', turns });
    assert.equal(requests.length, 1);
    assert.match(requests[0], /package-demo\/graph\?version=1\.0\.0/u);
    assert.equal(document.querySelector('.reasoning-visited-count b').textContent, '3');
    for (const [index, id] of ['operation:review', 'object:asset', 'object:request'].entries()) {
      await click(`[aria-label^="步骤 ${index + 1}："]`);
      assert.equal(document.querySelector(`[data-node-id="${id}"]`).dataset.state, 'active');
    }
  });
});

test('the workbench graph uses static rings and selects nodes without opening source documents', async () => {
  const opened = [];
  await withGraph(async () => jsonResponse(staticGraph), async ({ render, click }) => {
    const props = { onOpenSource: (source) => opened.push(source), traceMessages: [turn()] };
    await render(props, OntologyGraphPanel);
    const svg = document.querySelector('[aria-label="静态本体结构图，可拖动平移"]');
    assert.ok(svg);
    const radius = (element) => {
      const coordinates = element.getAttribute('transform').replace(/translate|\(|\)/gu, '').split(',').map(Number);
      return Math.hypot(coordinates[0] - 360, coordinates[1] - 360);
    };
    const operation = document.querySelector('[data-node-id="operation:review"]');
    const object = document.querySelector('[data-node-id="object:asset"]');
    assert.ok(radius(operation) < radius(object));
    assert.equal(document.querySelectorAll('.ontology-static-node').length, staticGraph.nodes.length);
    assert.equal(document.querySelectorAll('.ontology-static-edge').length, staticGraph.edges.length);
    assert.ok(document.querySelector('.ontology-static-edge[data-confidence="explicit"]'));
    assert.ok(document.querySelector('.ontology-static-edge[data-confidence="inferred"]'));
    assert.doesNotMatch(document.body.textContent, /运行中命中|最近命中|历史命中|查询数据|读取实体/u);
    assert.equal(document.querySelector('[class*="hit-"]'), null);
    assert.equal(document.querySelector('.reasoning-edge-flow'), null);
    assert.equal(document.querySelector('[aria-label="关系列表"]'), null);
    assert.equal(document.querySelector('.ontology-graph-relations'), null);
    const before = svg.innerHTML;
    await render({ ...props, traceMessages: [turn(['request'], 'finished')] }, OntologyGraphPanel);
    assert.equal(svg.innerHTML, before, 'Chat activity must not alter the static topology or appearance');

    await click('[data-node-id="object:asset"]');
    assert.equal(object.getAttribute('aria-pressed'), 'true');
    await act(() => operation.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true })));
    assert.equal(object.getAttribute('aria-pressed'), 'false');
    assert.equal(operation.getAttribute('aria-pressed'), 'true');
    await act(() => operation.dispatchEvent(new KeyboardEvent('keydown', { key: ' ', bubbles: true })));
    assert.equal(operation.getAttribute('aria-pressed'), 'false');
    assert.equal(document.querySelector('[aria-label="节点关联信息"]'), null);
    assert.deepEqual(opened, []);
    const withoutSource = document.querySelector('[data-node-id="object:request"]');
    assert.equal(withoutSource.getAttribute('role'), 'button');
    assert.equal(withoutSource.getAttribute('tabindex'), '0');
    await act(() => withoutSource.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true })));
    assert.equal(withoutSource.getAttribute('aria-pressed'), 'true');
  });
});

test('node selection highlights only direct incoming and outgoing relations and unique neighbors', async () => {
  await withGraph(async () => jsonResponse(neighborhoodGraph), async ({ render, click }) => {
    await render({}, OntologyGraphPanel);
    const visibleLabels = () => [...document.querySelectorAll('.ontology-static-edge-label[data-visible="true"]')];
    assert.equal(visibleLabels().length, 0);
    await click('[data-node-id="object:asset"] .ontology-static-node-label');
    const selectedNode = document.querySelector('[data-node-id="object:asset"]');
    const relatedEdges = () => [...document.querySelectorAll('.ontology-static-edge[data-state="related"]')];
    const summary = () => document.querySelector('[aria-label="节点关联信息"]').textContent;
    assert.equal(selectedNode.dataset.state, 'selected');
    assert.match(summary(), /示例资产2 个关联节点 · 4 条关系/u);
    assert.deepEqual(relatedEdges().map((edge) => edge.dataset.edgeIndex), ['0', '1', '3', '4']);
    assert.deepEqual(visibleLabels().map((label) => label.querySelector('text').textContent),
      ['文档链接', '正文涉及', '正文涉及', '正文涉及'],
    );
    assert.match(visibleLabels()[0].querySelector('title').textContent, /不表示运行调用/u);
    assert.match(visibleLabels()[1].querySelector('title').textContent, /正文.*尚未定义/u);
    assert.deepEqual(visibleLabels().map((label) => label.dataset.edgeLabelIndex), ['0', '1', '3', '4']);
    const offset = (index) => document.querySelector(`[data-edge-label-index="${index}"] > g`)
      .getAttribute('transform');
    assert.notEqual(offset(0), offset(4), 'Parallel relations need separate label positions');
    await click('[data-edge-label-index="0"]');
    assert.equal(selectedNode.dataset.state, 'selected', 'Inspecting a relationship label preserves the selection');
    assert.ok(relatedEdges().every((edge) => edge.getAttribute('marker-end').endsWith('-selected)')));
    assert.equal(document.querySelector('[data-edge-index="2"]').dataset.state, 'muted');
    assert.equal(document.querySelector('[data-edge-index="5"]'), null, 'Missing endpoints do not count as neighbors');
    for (const id of ['operation:review', 'object:request']) {
      assert.equal(document.querySelector(`[data-node-id="${id}"]`).dataset.state, 'related');
    }
    assert.equal(document.querySelector('[data-node-id="object:isolated"]').dataset.state, 'muted');

    await click('[data-node-id="object:isolated"]');
    assert.match(summary(), /示例独立对象0 个关联节点 · 0 条关系/u);
    assert.equal(relatedEdges().length, 0);
    assert.equal(visibleLabels().length, 0);
    assert.equal(selectedNode.dataset.state, 'muted');
    await click('[aria-label="取消节点选择"]');
    assert.equal(document.querySelector('[aria-label="节点关联信息"]'), null);
    assert.ok([...document.querySelectorAll('[data-node-id], [data-edge-index]')].every((element) =>
      element.dataset.state === 'idle',
    ));
  });
});

test('relationship annotations preserve defined names and fall back to the ontology relation type', async () => {
  const labeledGraph = {
    ...staticGraph,
    edges: [
      { ...staticGraph.edges[0], label: '审核依据' },
      { ...staticGraph.edges[1], type: 'custom_relation', origin: 'ontology_definition' },
      { source: 'object:request', target: 'object:asset' },
    ],
  };
  await withGraph(async () => jsonResponse(labeledGraph), async ({ render, click }) => {
    await render({}, OntologyGraphPanel);
    await click('[data-node-id="object:asset"]');
    const labels = () => [...document.querySelectorAll('.ontology-static-edge-label[data-visible="true"]')]
      .map((label) => label.querySelector('text').textContent);
    assert.deepEqual(labels(), ['审核依据', 'custom_relation', '关联']);
    assert.match(document.querySelector('[data-edge-index="0"] > title').textContent, /审核依据/u);
    await click('[data-node-id="operation:review"]');
    assert.deepEqual(labels(), ['审核依据']);
    await click('[data-node-id="operation:review"]');
    assert.deepEqual(labels(), []);
  });
});

test('background clicks clear selection while panning and zooming preserve it', async () => {
  await withGraph(async () => jsonResponse(staticGraph), async ({ render, click }) => {
    await render({}, OntologyGraphPanel);
    const selected = () => document.querySelector('[data-node-id="object:asset"]').dataset.state === 'selected';
    await click('[data-node-id="object:asset"]');
    await click('[aria-label="放大图谱"]');
    assert.equal(selected(), true);
    const svg = document.querySelector('.ontology-static-canvas > svg');
    svg.getBoundingClientRect = () => ({ width: 720, height: 720 });
    const pointer = async (type, clientX, clientY) => act(() => svg.dispatchEvent(
      new window.MouseEvent(type, { bubbles: true, button: 0, clientX, clientY }),
    ));
    await pointer('pointerdown', 100, 100);
    await pointer('pointermove', 140, 120);
    await pointer('pointerup', 140, 120);
    await click('.ontology-static-canvas > svg');
    assert.equal(selected(), true, 'The click following a pan must not clear selection');
    await pointer('pointerdown', 140, 120);
    await pointer('pointerup', 140, 120);
    await click('.ontology-static-canvas > svg');
    assert.equal(selected(), false);
    await click('[data-node-id="object:asset"]');
    await click('[data-node-id="object:asset"]');
    assert.equal(selected(), false);
  });
});

test('the static graph can zoom, reset, pan, and leave fullscreen without losing keyboard focus', async () => {
  await withGraph(async () => jsonResponse(staticGraph), async ({ render, click }) => {
    await render({}, OntologyGraphPanel);
    assert.equal(document.querySelector('[aria-label="重置图谱视图"]'), null);
    await click('[aria-label="放大图谱"]');
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /125%/u);
    await click('.ontology-graph-toolbar button:first-of-type');
    assert.match(document.querySelector('.ontology-graph-zoom').textContent, /100%/u);
    assert.equal(document.querySelector('[role="status"]').textContent, '本体图视图已重置');
    const svg = document.querySelector('.ontology-static-canvas > svg');
    svg.getBoundingClientRect = () => ({ width: 720, height: 720 });
    const pointer = (type, clientX, clientY) => svg.dispatchEvent(
      new window.MouseEvent(type, { bubbles: true, button: 0, clientX, clientY }),
    );
    await act(() => pointer('pointerdown', 100, 100));
    await act(() => pointer('pointermove', 140, 120));
    await act(() => pointer('pointerup', 140, 120));
    assert.equal(svg.getAttribute('viewBox'), '-40 -20 720 720');
    assert.equal(document.querySelector('[aria-label="重置图谱视图"]').title, '恢复到 100% 并将图谱居中');
    await click('[aria-label="重置图谱视图"]');
    assert.equal(svg.getAttribute('viewBox'), '0 0 720 720');
    assert.equal(document.querySelector('[aria-label="重置图谱视图"]'), null);

    const fullScreenButton = document.querySelector('.ontology-graph-toolbar button[aria-pressed]');
    fullScreenButton.focus();
    await click('.ontology-graph-toolbar button[aria-pressed]');
    assert.ok(document.querySelector('[role="dialog"][aria-label="全屏本体结构图"]'));
    await act(() => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })));
    assert.equal(document.querySelector('[role="dialog"]'), null);
    assert.equal(document.activeElement, fullScreenButton);
  });
});

test('a large static graph preserves geometry while selecting nodes and changing the viewport', async () => {
  const nodes = Array.from({ length: 120 }, (_, index) => ({
    id: `object:demo-${index}`, type: 'object', label: `示例对象 ${index}`,
  }));
  const largeGraph = {
    ...staticGraph, nodes, stats: { operation_count: 0, object_count: nodes.length },
    edges: nodes.slice(1).map((node) => ({ source: nodes[0].id, target: node.id, type: 'references' })),
  };
  await withGraph(async () => jsonResponse(largeGraph), async ({ render, click }) => {
    window.requestAnimationFrame = () => assert.fail('The static graph must not schedule animation frames');
    await render({}, OntologyGraphPanel);
    const svg = document.querySelector('.ontology-static-canvas > svg');
    const graphNodes = [...svg.querySelectorAll('.ontology-static-node')];
    const edges = [...svg.querySelectorAll('.ontology-static-edge')];
    const labels = [...svg.querySelectorAll('.ontology-static-edge-label')];
    assert.equal(graphNodes.length, nodes.length);
    assert.equal(edges.length, largeGraph.edges.length);
    assert.equal(labels.length, largeGraph.edges.length);
    assert.deepEqual([...document.querySelectorAll('[aria-label="图谱视图"] button')].map((button) =>
      button.getAttribute('aria-label'),
    ), ['放大图谱', '缩小图谱']);
    const geometry = () => [
      ...graphNodes.map((node) => node.getAttribute('transform')),
      ...edges.map((edge) => edge.getAttribute('d')),
      ...labels.map((label) => label.getAttribute('transform')),
    ];
    const initialGeometry = geometry();
    await click('[data-node-id="object:demo-0"]');
    assert.ok(edges.every((edge) => edge.dataset.state === 'related'));
    assert.ok(labels.every((label) => label.dataset.visible === 'true'));
    const initialViewport = svg.getAttribute('viewBox');
    await click('[aria-label="放大图谱"]');
    assert.notEqual(svg.getAttribute('viewBox'), initialViewport);
    await click('[aria-label="重置图谱视图"]');
    assert.equal(svg.getAttribute('viewBox'), initialViewport);
    assert.deepEqual(geometry(), initialGeometry, 'Selection and zoom preserve the relative geometry');
  });
});
