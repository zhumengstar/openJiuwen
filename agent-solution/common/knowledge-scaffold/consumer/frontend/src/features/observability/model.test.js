// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import process from 'node:process';
import test from 'node:test';

import { isObservabilitySearch, normalizeObservabilityStatus } from './entry.js';
import {
  DEFAULT_OBSERVABILITY_CONFIG,
  averageStepRows,
  breakdownSegments,
  buildCallTree,
  buildOverviewUrl,
  buildRunDetailUrl,
  buildRunsUrl,
  buildWaterfall,
  clearViewState,
  clickableRowProps,
  configDraftFromPayload,
  configPatch,
  drillConditions,
  drillDown,
  entryViewState,
  eventLabel,
  failureCategoryDescription,
  formatBytes,
  formatCompact,
  formatDuration,
  formatPercent,
  formatUser,
  isAnonymousUser,
  llmRows,
  normalizeOverview,
  normalizeRunDetail,
  normalizeRuns,
  openRun,
  parseViewState,
  percentileRows,
  removeDrillCondition,
  resolveDataState,
  runWorkspaceLabel,
  runsQueryKey,
  selectUser,
  serializeViewState,
  sharedFilters,
  statusMeta,
  switchView,
  toggleSort,
  toolRankRows,
  toolTotals,
  trendChart,
  validateConfigDraft,
  workspaceChoices,
  workspaceGroups,
  workspaceLabels,
} from './model.js';

const T0 = 1760000647580;

// Synthetic sample run: two iterations, two concurrent tools in iteration 1.
const SAMPLE_EVENTS = [
  {
    span_id: 'r', parent_span_id: null, kind: 'run', start_ms: T0, duration_ms: 6060, status: 'success'
  },
  {
    span_id: 'l', parent_span_id: 'r', kind: 'loop', start_ms: T0 + 60, duration_ms: 5740, attrs: { iterations: 2 }
  },
  {
    span_id: 'i1', parent_span_id: 'l', kind: 'iteration', iteration: 1, start_ms: T0 + 60, duration_ms: 4120
  },
  {
    span_id: 'i2', parent_span_id: 'l', kind: 'iteration', iteration: 2, start_ms: T0 + 4300, duration_ms: 1460
  },
  {
    span_id: 'c1', parent_span_id: 'i1', kind: 'context', iteration: 1, start_ms: T0 + 60, duration_ms: 180,
    attrs: { message_count: 12 },
  },
  {
    span_id: 'm1', parent_span_id: 'i1', kind: 'llm', iteration: 1, start_ms: T0 + 240, duration_ms: 2100,
    status: 'success',
    attrs: {
      model: 'model-a',
      model_provider: 'provider-a',
      tokens_input: 1420,
      tokens_output: 400,
      finish_reason: 'tool_calls',
    },
  },
  {
    span_id: 't2', parent_span_id: 'i1', kind: 'tool', iteration: 1, start_ms: T0 + 2380, duration_ms: 1200,
    attrs: { tool_name: 'business_data_search' },
  },
  {
    span_id: 't1', parent_span_id: 'i1', kind: 'tool', iteration: 1, start_ms: T0 + 2380, duration_ms: 1800,
    attrs: { tool_name: 'web_search' },
  },
  {
    span_id: 'n1', parent_span_id: 't2', kind: 'tool', iteration: 1, start_ms: T0 + 2400, duration_ms: 300,
    nested: true, attrs: { tool_name: 'hop_search' },
  },
  {
    span_id: 'm2', parent_span_id: 'i2', kind: 'llm', iteration: 2, start_ms: T0 + 4320, duration_ms: 1440,
    status: 'success', attrs: { model: 'model-a', tokens_input: 980, tokens_output: 260, finish_reason: 'stop' },
  },
];

test('view state round-trips through the query string and keeps foreign parameters', () => {
  const state = parseViewState('?view=runs&window=7d&user=user-a&status=error&tool=web_search&min_ms=8600&order=asc');
  assert.equal(state.view, 'runs');
  assert.equal(state.window, '7d');
  assert.equal(state.tool, 'web_search');
  assert.equal(state.order, 'asc');

  const search = serializeViewState(state, '?lang=zh');
  const params = new URLSearchParams(search);
  assert.equal(params.get('lang'), 'zh');
  assert.equal(params.get('min_ms'), '8600');
  assert.equal(params.has('sort'), false, 'defaults are omitted');
  assert.deepEqual(parseViewState(`?${search}`), state);
});

test('invalid URL values fall back to safe defaults', () => {
  const state = parseViewState('?view=detail&window=90d&status=weird&min_ms=abc&sort=name');
  assert.equal(state.view, 'overview', 'detail without a run falls back to the overview');
  assert.equal(state.window, '24h');
  assert.equal(state.status, '');
  assert.equal(state.min_ms, '');
  assert.equal(state.sort, 'start_ms');
});

test('observability links are recognised and cleared without touching other parameters', () => {
  assert.equal(isObservabilitySearch('?view=runs'), true);
  assert.equal(isObservabilitySearch('?view=chat'), false);
  assert.equal(clearViewState('?view=runs&user=u&lang=zh'), 'lang=zh');
});

test('drill-down starts a list from the shared filters and replaces previous list conditions', () => {
  const state = parseViewState('?view=overview&window=24h&user=user-a&tool=old&session=s1');
  const next = drillDown(state, { min_ms: '8600', sort: 'duration_ms' });
  assert.equal(next.view, 'runs');
  assert.equal(next.user, 'user-a');
  assert.equal(next.tool, '');
  assert.equal(next.session, '');
  assert.equal(next.min_ms, '8600');
  assert.equal(next.sort, 'duration_ms');
  assert.equal(next.order, 'desc');
});

test('drill conditions are listed as removable labels', () => {
  const state = parseViewState(`?view=runs&tool=web_search&from=${T0}&to=${T0 + 3600000}&min_ms=1500`);
  assert.deepEqual(drillConditions(state).map((item) => item.key), ['tool', 'period', 'min_ms']);
  const withoutPeriod = removeDrillCondition(state, 'period');
  assert.equal(withoutPeriod.from, '');
  assert.equal(withoutPeriod.to, '');
  assert.equal(withoutPeriod.tool, 'web_search');
});

test('sorting toggles order on the same column and resets it on a new column', () => {
  const state = parseViewState('?view=runs');
  const ascending = toggleSort(state, 'start_ms');
  assert.equal(ascending.order, 'asc');
  const byDuration = toggleSort(ascending, 'duration_ms');
  assert.deepEqual([byDuration.sort, byDuration.order], ['duration_ms', 'desc']);
});

test('detail tab requires a selected run and opening a run keeps the filters', () => {
  const state = parseViewState('?view=runs&user=user-a');
  assert.equal(switchView(state, 'detail').view, 'runs');
  const opened = openRun(state, 'run_9c2e1a');
  assert.deepEqual([opened.view, opened.run, opened.user], ['detail', 'run_9c2e1a', 'user-a']);
  assert.equal(switchView(opened, 'runs').run, 'run_9c2e1a');
});

test('request URLs carry only the documented parameters', () => {
  const state = parseViewState('?view=runs&window=30d&user=user-a&workspace=ws-alpha&session=s1&run=r1');
  const overview = new URL(buildOverviewUrl(state), 'http://localhost');
  assert.equal(overview.pathname, '/api/local-observability/overview');
  assert.deepEqual([...overview.searchParams.keys()].sort(), ['user', 'window', 'workspace']);

  const runs = new URL(buildRunsUrl(state, { cursor: 'c-2' }), 'http://localhost');
  assert.equal(runs.searchParams.get('session'), 's1');
  assert.equal(runs.searchParams.get('cursor'), 'c-2');
  assert.equal(runs.searchParams.get('limit'), '50');
  assert.equal(runs.searchParams.has('run'), false);
  assert.equal(runsQueryKey(state).includes('cursor'), false);
  assert.equal(buildRunDetailUrl('run/a'), '/agentic/performance/runs/run%2Fa');
});

test('user selection narrows workspaces and clears a workspace outside the user scope', () => {
  const options = {
    workspaces: [{ id: 'ws-alpha', name: 'Alpha' }, { id: 'ws-beta', name: 'Beta' }],
    userWorkspaces: { 'user-a': ['ws-alpha'] },
  };
  assert.deepEqual(workspaceChoices(options, 'user-a').map((item) => item.id), ['ws-alpha']);
  assert.equal(workspaceChoices(options, '').length, 2);
  const state = parseViewState('?workspace=ws-beta');
  assert.equal(selectUser(state, 'user-a', options).workspace, '');
  assert.equal(selectUser(parseViewState('?workspace=ws-alpha'), 'user-a', options).workspace, 'ws-alpha');
  assert.equal(selectUser(state, '', null).workspace, 'ws-beta');
});

test('a run names its workspace as the backend does, then by the options, then by id', () => {
  const labels = new Map([['ws-b', 'Beta']]);
  assert.equal(runWorkspaceLabel({ workspace_id: 'ws-a', workspace_name: '默认工作空间', workspace_owner: 'user-a' },
    labels), '默认工作空间 · user-a');
  assert.equal(runWorkspaceLabel({ workspace_id: 'ws-a', workspace_name: 'Alpha', workspace_owner: '' }, labels),
    'Alpha');
  assert.equal(runWorkspaceLabel({ workspace_id: 'ws-b' }, labels), 'Beta');
  assert.equal(runWorkspaceLabel({ workspace_id: 'ws-c' }, labels), 'ws-c');
  assert.equal(runWorkspaceLabel({}, null), '—');
});

test('same-named workspaces are grouped by owner, unowned ones last', () => {
  const overview = normalizeOverview({
    options: {
      workspaces: [
        { id: 'ws-open', name: 'open', owner: '' },
        { id: 'home-user-b', name: '默认工作空间', owner: 'user-b' },
        { id: 'ws-team', name: 'team', owner: 'admin', is_default: true },
        { id: 'home-user-a', name: '默认工作空间', owner: 'user-a' },
        { id: 'ws-shared', name: 'shared', owner: 'user-a' },
      ],
    },
  });
  const groups = workspaceGroups(overview.options.workspaces);
  assert.deepEqual(groups.map((group) => group.label), ['admin', 'user-a', 'user-b', '未指定所有者']);
  assert.deepEqual(groups[0].workspaces, [{ id: 'ws-team', label: 'team · 全局默认' }]);
  // The group heading names the owner; tables and the detail header use the owner-qualified label.
  assert.deepEqual(groups[1].workspaces.map((workspace) => workspace.label), ['shared', '默认工作空间']);
  // Only the selected choice, the one a closed select shows, carries its owner.
  const selected = workspaceGroups(overview.options.workspaces, 'home-user-b');
  assert.deepEqual(selected[2].workspaces.map((workspace) => workspace.label), ['默认工作空间 · user-b']);
  assert.deepEqual(selected[1].workspaces.map((workspace) => workspace.label), ['shared', '默认工作空间']);
  assert.equal(workspaceGroups(overview.options.workspaces, 'ws-team')[0].workspaces[0].label, 'team · 全局默认');
  assert.equal(workspaceLabels(overview.options.workspaces).get('home-user-b'), '默认工作空间 · user-b');
  assert.equal(workspaceLabels(overview.options.workspaces).get('ws-team'), 'team');
  assert.equal(new Set(groups.map((group) => group.key)).size, groups.length);
  assert.deepEqual(workspaceGroups(null), []);
});

test('a clickable row is a pointer shortcut and keeps its table semantics', () => {
  let opened = 0;
  const row = clickableRowProps(() => { opened += 1; }, true);
  row.onClick();
  assert.equal(opened, 1);
  const previous = globalThis.getSelection;
  globalThis.getSelection = () => ({ toString: () => 'agentic-1234' });
  try {
    row.onClick();
  } finally {
    globalThis.getSelection = previous;
  }
  assert.equal(opened, 1, 'selecting text in the row does not open it');
  assert.equal(row.role, undefined);
  assert.equal(row.tabIndex, undefined);
  assert.match(row.className, /is-selected/);
});

test('payload normalization tolerates missing sections', () => {
  const overview = normalizeOverview({ summary: null, trend: 'bad', options: { users: ['user-a', ''] } });
  assert.equal(overview.summary.run_count, 0);
  assert.equal(overview.summary.success_rate, null);
  assert.deepEqual(overview.trend, []);
  assert.deepEqual(overview.options.users, ['user-a']);
  assert.equal(overview.breakdown, null);

  const runs = normalizeRuns({ runs: [{ run_id: 'r1', complete: false }], next_cursor: null, total: 3 });
  assert.equal(runs.runs[0].complete, false);
  assert.equal(runs.nextCursor, '');
  assert.equal(runs.total, 3);

  assert.equal(normalizeRunDetail({ run: {} }).run, null);
  assert.equal(normalizeRunDetail({ run: { run_id: 'r1' } }).nextRun, null);
  assert.deepEqual(normalizeRunDetail({ run: { run_id: 'r1' }, tools: [null, 'x', { tool_name: 't' }] }).tools, [
    { tool_name: 't' },
  ]);
  const asked = normalizeRunDetail({ run: { run_id: 'r1' }, next_run: { run_id: 'r2', status: 'success' } });
  assert.deepEqual([asked.nextRun.run_id, asked.nextRun.status], ['r2', 'success']);
});

test('data states separate disabled collection, failures and empty windows', () => {
  const disabled = Object.assign(new Error('off'), { status: 409, code: 'OBSERVABILITY_DISABLED' });
  assert.equal(resolveDataState({ error: disabled }), 'disabled');
  assert.equal(resolveDataState({ loading: true }), 'loading');
  assert.equal(resolveDataState({ error: new Error('x') }), 'error');
  assert.equal(resolveDataState({ error: new Error('x'), hasData: true }), 'stale-error');
  assert.equal(resolveDataState({ hasData: true }), 'ready');
});

test('status payload exposes storage only when the server returns it', () => {
  const user = normalizeObservabilityStatus({ enabled: true, retention_days: 30 });
  assert.deepEqual([user.enabled, user.retentionDays, user.storage], [true, 30, null]);
  const admin = normalizeObservabilityStatus({
    enabled: false,
    retention_days: 7,
    storage: { used_bytes: 1024, max_bytes: 2048, usage_ratio: 0.5 },
  });
  assert.deepEqual(admin.storage, { usedBytes: 1024, maxBytes: 2048, usageRatio: 0.5 });
  assert.equal(admin.enabled, false);
});

test('with few samples the high percentiles are marked as the slowest run', () => {
  const durations = {
    p50: 3880, p75: 21900, p90: 60000, p95: 60000, p99: 60000,
  };
  const slowest = (count) => percentileRows(durations, count).filter((row) => row.isSlowest).map((row) => row.key);
  assert.deepEqual(slowest(8), ['p90', 'p95', 'p99']);
  assert.deepEqual(slowest(40), ['p99']);
  assert.deepEqual(slowest(99), ['p99']);
  assert.deepEqual(slowest(200), []);
  assert.deepEqual(slowest(0), []);
});

test('percentile bars are scaled to P99 and absent without samples', () => {
  assert.deepEqual(percentileRows(null), []);
  const rows = percentileRows({
    p50: 2100, p75: 4300, p90: 6800, p95: 8600, p99: 14200
  });
  assert.deepEqual(rows.map((row) => row.label), ['P50', 'P75', 'P90', 'P95', 'P99']);
  assert.equal(rows.at(-1).widthPct, 100);
  assert.ok(Math.abs(rows[0].widthPct - (2100 / 14200) * 100) < 1e-9);
});

test('trend chart stacks the run statuses on whole-count axes and spreads its time labels', () => {
  const { bars, yTicks } = trendChart(
    [
      {
        start_ms: T0, end_ms: T0 + 3600000, run_count: 7, error_count: 2, cancelled_count: 1,
      },
      { start_ms: T0 + 3600000, end_ms: T0 + 7200000, run_count: 0, error_count: 0 },
    ],
    3600000,
  );
  assert.deepEqual(yTicks.map((tick) => tick.value), [0, 2, 4, 6, 8]);
  assert.equal(bars[0].failureRate, 2 / 7);
  assert.equal(bars[0].heightPct, (7 / 8) * 100);
  assert.deepEqual([bars[0].successCount, bars[0].cancelledCount, bars[0].errorCount], [4, 1, 2]);
  assert.deepEqual([bars[0].cancelledShare, bars[0].errorShare], [1 / 7, 2 / 7]);
  // Inconsistent counts never produce a negative segment.
  const [clamped] = trendChart([{ run_count: 2, error_count: 2, cancelled_count: 5 }], 3600000).bars;
  assert.deepEqual([clamped.successCount, clamped.cancelledCount, clamped.errorCount], [0, 0, 2]);
  assert.deepEqual([bars[1].heightPct, bars[1].failureRate], [0, null]);
  assert.match(bars[0].range, /–/);

  assert.deepEqual(trendChart([], 3600000).yTicks.map((tick) => tick.value), [0, 1]);
  assert.deepEqual(
    trendChart([{ start_ms: T0, end_ms: T0 + 1, run_count: 23 }], 1).yTicks.map((tick) => tick.value),
    [0, 10, 20, 30],
  );
  const day = trendChart(
    Array.from({ length: 24 }, (_, index) => ({ start_ms: T0 + index * 3600000, end_ms: T0 + (index + 1) * 3600000 })),
    3600000,
  );
  assert.equal(day.bars.filter((bar) => bar.showLabel).length, 8);
});

test('tool ranking keeps the top five and scales to the slowest', () => {
  const tools = Array.from({ length: 7 }, (_, index) => ({ tool_name: `tool_${index}`, avg_ms: 700 - index * 100 }));
  const rows = toolRankRows(tools);
  assert.equal(rows.length, 5);
  assert.deepEqual([rows[0].rank, rows[0].toolName, rows[0].widthPct], [1, 'tool_0', 100]);
});

test('step averages are ordered by time and shares add up', () => {
  assert.deepEqual(averageStepRows(null), []);
  const rows = averageStepRows({ llm_ms: 2100, tool_ms: 1000, context_ms: 200, other_ms: 300 });
  assert.deepEqual(rows.map((row) => row.label), ['模型推理', '工具执行', '其他（编排·等待）', '上下文构建']);
  assert.ok(Math.abs(rows.reduce((sum, row) => sum + row.sharePct, 0) - 100) < 1e-9);
});

test('run breakdown segments use the run duration and link to detail tabs', () => {
  const segments = breakdownSegments({ llm_ms: 3540, tool_ms: 1800, context_ms: 300, other_ms: 420 }, 6060);
  assert.deepEqual(segments.map((segment) => segment.tab), ['llm', 'tools', 'callchain', '']);
  assert.ok(Math.abs(segments.reduce((sum, segment) => sum + segment.sharePct, 0) - 100) < 1e-9);
});

test('call tree nests by parent span and orders siblings by start time', () => {
  const [root] = buildCallTree(SAMPLE_EVENTS);
  assert.equal(root.event.kind, 'run');
  const [loop] = root.children;
  assert.deepEqual(loop.children.map((node) => node.event.span_id), ['i1', 'i2']);
  const [iterationOne] = loop.children;
  assert.deepEqual(iterationOne.children.map((node) => node.event.span_id), ['c1', 'm1', 't2', 't1']);
  const search = iterationOne.children.find((node) => node.event.span_id === 't2');
  assert.deepEqual(search.children.map((node) => node.event.span_id), ['n1']);
});

test('units whose parent never ended hang off the run root as detached', () => {
  const events = [
    SAMPLE_EVENTS[0],
    {
      span_id: 'orphan', parent_span_id: 'missing-iteration', kind: 'llm', start_ms: T0 + 10, duration_ms: 5
    },
  ];
  const [root] = buildCallTree(events);
  assert.equal(root.children[0].event.span_id, 'orphan');
  assert.equal(root.children[0].detached, true);
});

test('waterfall rows are positioned as fractions of the run duration', () => {
  const run = { start_ms: T0, duration_ms: 6060 };
  const rows = buildWaterfall(SAMPLE_EVENTS, run);
  assert.deepEqual(rows.map((row) => row.key), ['i1', 'c1', 'm1', 't2', 't1', 'i2', 'm2']);
  const llm = rows.find((row) => row.key === 'm1');
  assert.ok(Math.abs(llm.offsetPct - (240 / 6060) * 100) < 1e-9);
  assert.ok(Math.abs(llm.widthPct - (2100 / 6060) * 100) < 1e-9);
  assert.equal(llm.depth, 1);
  assert.equal(rows.some((row) => row.key === 'n1'), false, 'nested tools stay in the call chain only');
});

test('the iteration waterfall shows the main agent\'s rounds, not a sub-agent\'s', () => {
  const events = [
    { span_id: 'r', kind: 'run', start_ms: T0, duration_ms: 6000 },
    {
      span_id: 'l', parent_span_id: 'r', kind: 'loop', start_ms: T0, duration_ms: 6000
    },
    {
      span_id: 'i1', parent_span_id: 'l', kind: 'iteration', iteration: 1, start_ms: T0, duration_ms: 5000
    },
    {
      span_id: 'spawn', parent_span_id: 'i1', kind: 'tool', iteration: 1, start_ms: T0 + 1000, duration_ms: 3500,
    },
    // As recorded: a sub-agent's loop hangs off the run, told apart only by its caller.
    {
      span_id: 'sl',
      parent_span_id: 'r',
      kind: 'loop',
      start_ms: T0 + 1100,
      duration_ms: 3300,
      attrs: { caller: 'subagent', iterations: 2 },
    },
    {
      span_id: 's1',
      parent_span_id: 'sl',
      kind: 'iteration',
      iteration: 1,
      start_ms: T0 + 1100,
      duration_ms: 900,
      attrs: { caller: 'subagent' },
    },
    {
      span_id: 'sm',
      parent_span_id: 's1',
      kind: 'llm',
      iteration: 1,
      start_ms: T0 + 1150,
      duration_ms: 800,
      attrs: { caller: 'subagent' },
    },
    // A sub-agent call whose round event was dropped is not a main round either.
    {
      span_id: 'sm2', parent_span_id: 's2', kind: 'llm', iteration: 2, start_ms: T0 + 2000, duration_ms: 300,
      attrs: { caller: 'subagent' },
    },
    // Round 2 was cut short: its own event is missing.
    {
      span_id: 'm2', parent_span_id: 'i2', kind: 'llm', iteration: 2, start_ms: T0 + 5100, duration_ms: 400
    },
  ];
  const rows = buildWaterfall(events, { start_ms: T0, duration_ms: 6000 });
  assert.deepEqual(rows.map((row) => row.key), ['i1', 'spawn', 'iteration-unfinished-2', 'm2']);
  assert.deepEqual([rows[0].offsetMs, rows[0].durationMs], [0, 5000]);
  assert.equal(rows[2].label, 'iteration #2 · 未结束');
  assert.equal(eventLabel(events.find((event) => event.span_id === 'sl')), 'loop · subagent · 2 iterations');
});

test('LLM rows and tool totals reconcile with the summary', () => {
  const rows = llmRows(SAMPLE_EVENTS);
  assert.deepEqual(rows.map((row) => row.index), [1, 2]);
  assert.equal(rows.reduce((sum, row) => sum + row.tokensInput, 0), 2400);
  const totals = toolTotals([
    { tool_name: 'web_search', calls: 1, failures: 0, sum_ms: 1800 },
    { tool_name: 'business_data_search', calls: 1, failures: 0, sum_ms: 1200 },
  ]);
  assert.deepEqual(totals, { calls: 2, failures: 0, sumMs: 3000 });
});

test('event labels use the recorded names without hard-coded translations', () => {
  assert.equal(eventLabel(SAMPLE_EVENTS[1]), 'loop · 2 iterations');
  assert.equal(eventLabel(SAMPLE_EVENTS[4]), '上下文构建 · 12 条消息');
  assert.equal(eventLabel(SAMPLE_EVENTS[5]), 'model-a · 1,820 tok · tool_calls');
  assert.equal(eventLabel({ kind: 'tool', attrs: { tool_name: 'solve', operation: '排产优化' } }), 'solve · 排产优化');
});

test('labels cover statuses, failure categories and anonymous users', () => {
  assert.deepEqual(
    ['success', 'error', 'cancelled', 'awaiting_input'].map((status) => statusMeta(status).label),
    ['成功', '失败', '取消', '请求输入'],
  );
  assert.equal(statusMeta('weird').label, '未知');
  assert.equal(failureCategoryDescription('ToolTimeout'), '工具执行超时');
  assert.equal(failureCategoryDescription('Unknown'), '');
  assert.equal(formatUser(''), '匿名');
  assert.equal(formatUser('anonymous'), '匿名');
  assert.equal(formatUser('user-a'), 'user-a');
});

test('formatting keeps measured zeros and hides missing ratios', () => {
  assert.equal(formatDuration(6060), '6.06s');
  assert.equal(formatDuration(14200), '14.2s');
  assert.equal(formatDuration(0), '0s');
  assert.equal(formatPercent(null), '—');
  assert.equal(formatPercent(0.964), '96.4%');
  assert.equal(formatBytes(2 * 1024 ** 3), '2 GB');
  assert.equal(formatBytes(312 * 1024 ** 2), '312 MB');
  assert.equal(formatBytes(483.8 * 1024), '483.8 KB');
  assert.equal(formatBytes(1024 ** 3 - 1), '1 GB');
  assert.equal(formatBytes(1023.96 * 1024), '1 MB');
  assert.equal(formatBytes(0.96 * 1024 ** 3), '983 MB');
  assert.equal(formatBytes(973), '973 B');
  assert.equal(formatCompact(999_960), '1.00M');
  assert.equal(formatCompact(1_234_567_890), '1.23B');
  assert.equal(formatCompact(3000), '3.0K');
  assert.equal(formatCompact(999), '999');
});

test('configuration drafts are validated and only changed fields are patched', () => {
  const saved = configDraftFromPayload({ enabled: true, retention_days: 30, max_storage_bytes: 2 * 1024 ** 3 });
  assert.deepEqual(saved, { ...DEFAULT_OBSERVABILITY_CONFIG });
  assert.deepEqual(configPatch(saved, saved), {});
  assert.deepEqual(
    configPatch(saved, { enabled: false, retention_days: '7', max_storage_gib: '0.5' }),
    { enabled: false, retention_days: 7, max_storage_bytes: 512 * 1024 ** 2 },
  );
  assert.deepEqual(validateConfigDraft(saved), {});
  const errors = validateConfigDraft({ retention_days: '0', max_storage_gib: '0' });
  assert.deepEqual(Object.keys(errors).sort(), ['max_storage_gib', 'retention_days']);
  assert.ok(validateConfigDraft({ retention_days: '1.5', max_storage_gib: 1 }).retention_days);
});

test('a link restores its own view; the navigation entry opens the overview with the last filters', () => {
  const remembered = parseViewState('?view=runs&window=7d&user=user-a&status=error&tool=web_search&run=r1');
  assert.deepEqual(sharedFilters(remembered), {
    window: '7d', user: 'user-a', workspace: '', status: 'error', model: '',
  });
  const entered = entryViewState('?lang=zh', remembered);
  assert.deepEqual(
    [entered.view, entered.window, entered.user, entered.status, entered.tool, entered.run],
    ['overview', '7d', 'user-a', 'error', '', ''],
  );
  assert.equal(entryViewState('', {}).window, '24h');
  const linked = entryViewState('?view=runs&window=1h', remembered);
  assert.deepEqual([linked.view, linked.window, linked.user], ['runs', '1h', '']);
});

test('the detail request carries the run workspace only as an optional hint', () => {
  assert.equal(buildRunDetailUrl('run-a', 'ws-alpha'), '/agentic/performance/runs/run-a?workspace=ws-alpha');
  assert.equal(buildRunDetailUrl('run-a', ' '), '/agentic/performance/runs/run-a');
});

test('a missing record is told apart from a failed query', () => {
  const missing = Object.assign(new Error('gone'), { status: 404 });
  assert.equal(resolveDataState({ error: missing }), 'missing');
  assert.equal(resolveDataState({ error: missing, hasData: true }), 'stale-error');
});

test('waterfall keeps calls of an iteration that never ended and drops units without one', () => {
  const run = { start_ms: T0, duration_ms: 6000 };
  const events = [
    SAMPLE_EVENTS[0],
    SAMPLE_EVENTS[2],
    SAMPLE_EVENTS[5],
    {
      span_id: 'm3', parent_span_id: 'r', kind: 'llm', iteration: 2, start_ms: T0 + 4300, duration_ms: 700,
      status: 'success', attrs: { model: 'model-a' },
    },
    {
      span_id: 't3', parent_span_id: 'r', kind: 'tool', iteration: 2, start_ms: T0 + 5000, duration_ms: 900,
      status: 'cancelled', attrs: { tool_name: 'web_search' },
    },
    {
      span_id: 'c0', parent_span_id: 'r', kind: 'context', start_ms: T0 + 10, duration_ms: 20,
    },
  ];
  const rows = buildWaterfall(events, run);
  assert.deepEqual(rows.map((row) => row.key), ['i1', 'm1', 'iteration-unfinished-2', 'm3', 't3']);
  const header = rows.find((row) => row.key === 'iteration-unfinished-2');
  assert.deepEqual([header.kind, header.depth, header.label], ['iteration', 0, 'iteration #2 · 未结束']);
  assert.equal(header.offsetMs, 4300);
  assert.equal(header.durationMs, 1600, 'spans the first start to the last end of its calls');
  assert.deepEqual(rows.filter((row) => row.depth === 1).map((row) => row.key), ['m1', 'm3', 't3']);
});

test('minutes are split after rounding to whole seconds', () => {
  assert.equal(formatDuration(119700), '2m 0s');
  assert.equal(formatDuration(61_500), '1m 2s');
  assert.equal(formatDuration(90_000), '1m 30s');
});

test('day buckets are labelled by their UTC day whatever the browser time zone', () => {
  const previous = process.env.TZ;
  process.env.TZ = 'America/New_York';
  try {
    const day = 24 * 60 * 60 * 1000;
    const midnight = Date.UTC(2026, 9, 9);
    const [bar] = trendChart([{ start_ms: midnight, end_ms: midnight + day, run_count: 1 }], day).bars;
    assert.equal(bar.label, '10/09');
  } finally {
    if (previous === undefined) {
      delete process.env.TZ;
    } else {
      process.env.TZ = previous;
    }
  }
});

test('empty and anonymous initiators are both anonymous', () => {
  assert.equal(isAnonymousUser(''), true);
  assert.equal(isAnonymousUser(' anonymous '), true);
  assert.equal(isAnonymousUser('user-a'), false);
});

test('a small storage cap stays visible and savable; a cap below one byte is rejected', () => {
  const saved = configDraftFromPayload({ enabled: true, retention_days: 30, max_storage_bytes: 4 * 1024 ** 2 });
  assert.ok(saved.max_storage_gib > 0);
  assert.deepEqual(validateConfigDraft(saved), {});
  assert.deepEqual(configPatch(saved, { ...saved, retention_days: 7 }), { retention_days: 7 });
  assert.deepEqual(validateConfigDraft({ retention_days: 30, max_storage_gib: 1 / 1024 ** 3 }), {});
  assert.ok(validateConfigDraft({ retention_days: 30, max_storage_gib: '0.0000000001' }).max_storage_gib);
  assert.ok(validateConfigDraft({ retention_days: 30, max_storage_gib: '' }).max_storage_gib);
});
