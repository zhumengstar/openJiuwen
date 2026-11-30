// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// Pure view-model helpers for run observability. Every number on the pages
// comes from the run facts returned by the API; nothing here invents values.
import { OBSERVABILITY_VIEWS, isObservabilitySearch } from './entry.js';

export const VIEW_TABS = Object.freeze([
  { id: 'overview', label: '总览' },
  { id: 'runs', label: '运行列表' },
  { id: 'detail', label: '运行详情' },
]);

export const WINDOW_OPTIONS = Object.freeze([
  { id: '1h', label: '1h' },
  { id: '24h', label: '24h' },
  { id: '7d', label: '7d' },
  { id: '30d', label: '30d' },
]);

const RUN_STATUSES = Object.freeze(['success', 'error', 'cancelled', 'awaiting_input']);

export const RUNS_PAGE_SIZE = 50;

const DEFAULT_VIEW_STATE = Object.freeze({
  view: 'overview',
  window: '24h',
  user: '',
  workspace: '',
  status: '',
  model: '',
  session: '',
  tool: '',
  from: '',
  to: '',
  min_ms: '',
  sort: 'start_ms',
  order: 'desc',
  run: '',
});

const STATE_KEYS = Object.keys(DEFAULT_VIEW_STATE);
// Conditions that only narrow the run list; drilling down from the overview
// starts from the shared filters and replaces them.
const LIST_ONLY_KEYS = ['session', 'tool', 'from', 'to', 'min_ms', 'sort', 'order'];
const NUMERIC_KEYS = new Set(['from', 'to', 'min_ms']);
const SORT_KEYS = ['start_ms', 'duration_ms'];
const ORDERS = ['desc', 'asc'];

const STATUS_META = Object.freeze({
  success: { label: '成功', className: 'obs-status status-success' },
  error: { label: '失败', className: 'obs-status status-error' },
  cancelled: { label: '取消', className: 'obs-status status-cancelled' },
  // The run ended by asking the user; an answer continues as a new run.
  awaiting_input: { label: '请求输入', className: 'obs-status status-awaiting' },
});
const UNKNOWN_STATUS = Object.freeze({ label: '未知', className: 'obs-status' });

const FAILURE_CATEGORY_DESCRIPTIONS = Object.freeze({
  LLMTimeout: '模型调用超时',
  LLMError: '模型调用失败（限流、鉴权、服务错误等）',
  ToolTimeout: '工具执行超时',
  ToolError: '工具执行失败',
  RunTimeout: '运行总超时（含排队准入超时）',
  UserCancel: '调用方主动取消',
  Interrupted: '进程关停或崩溃导致未正常结束',
  Internal: '运行时内部异常',
});

const ENTRY_LABELS = Object.freeze({
  chat: '对话',
  api: '同步 API',
  mcp: 'MCP',
  a2a: 'A2A',
  acp: 'ACP',
});

const BREAKDOWN_SEGMENTS = Object.freeze([
  { key: 'llm_ms', label: '模型推理', tab: 'llm', className: 'obs-segment segment-llm' },
  { key: 'tool_ms', label: '工具执行', tab: 'tools', className: 'obs-segment segment-tool' },
  { key: 'context_ms', label: '上下文构建', tab: 'callchain', className: 'obs-segment segment-context' },
  { key: 'other_ms', label: '其他（编排·等待）', tab: '', className: 'obs-segment segment-other' },
]);

const PERCENTILE_KEYS = ['p50', 'p75', 'p90', 'p95', 'p99'];

const asObject = (value) =>
  value && typeof value === 'object' && !Array.isArray(value) ? value : {};
const asArray = (value) => (Array.isArray(value) ? value : []);
const cleanText = (value) => String(value ?? '').trim();
const toNumber = (value) => {
  const number = Number(value);
  return Number.isFinite(number) ? number : 0;
};
const optionalNumber = (value) => {
  if (value === null || value === undefined || value === '') {
    return null;
  }
  const number = Number(value);
  return Number.isFinite(number) ? number : null;
};

/* ---------------- URL state ---------------- */

function normalizeStateValue(key, raw) {
  const value = cleanText(raw);
  if (key === 'view') {
    return OBSERVABILITY_VIEWS.includes(value) ? value : DEFAULT_VIEW_STATE.view;
  }
  if (key === 'window') {
    return WINDOW_OPTIONS.some((option) => option.id === value) ? value : DEFAULT_VIEW_STATE.window;
  }
  if (key === 'status') {
    return RUN_STATUSES.includes(value) ? value : '';
  }
  if (key === 'sort') {
    return SORT_KEYS.includes(value) ? value : DEFAULT_VIEW_STATE.sort;
  }
  if (key === 'order') {
    return ORDERS.includes(value) ? value : DEFAULT_VIEW_STATE.order;
  }
  if (NUMERIC_KEYS.has(key)) {
    return /^\d+$/.test(value) ? value : '';
  }
  return value;
}

export function normalizeViewState(state = {}) {
  const source = asObject(state);
  const normalized = Object.fromEntries(
    STATE_KEYS.map((key) => [key, normalizeStateValue(key, source[key])]),
  );
  if (normalized.view === 'detail' && !normalized.run) {
    normalized.view = 'overview';
  }
  return normalized;
}

export function parseViewState(search = '') {
  const params = new URLSearchParams(search);
  return normalizeViewState(
    Object.fromEntries(STATE_KEYS.map((key) => [key, params.get(key) ?? ''])),
  );
}

// Writes only the keys this feature owns and keeps any other query parameter.
export function serializeViewState(state, currentSearch = '') {
  const normalized = normalizeViewState(state);
  const params = new URLSearchParams(currentSearch);
  for (const key of STATE_KEYS) {
    const value = normalized[key];
    if (key === 'view' || (value && value !== DEFAULT_VIEW_STATE[key])) {
      params.set(key, value);
    } else {
      params.delete(key);
    }
  }
  return params.toString();
}

export function clearViewState(currentSearch = '') {
  const params = new URLSearchParams(currentSearch);
  STATE_KEYS.forEach((key) => params.delete(key));
  return params.toString();
}

// The window and filters shared by all three views (§6.1).
export function sharedFilters(state) {
  const current = normalizeViewState(state);
  return Object.fromEntries(SHARED_QUERY_KEYS.map((key) => [key, current[key]]));
}

// A link (refresh, back / forward, shared URL) restores its own view; the
// navigation entry opens the overview with the last used window and filters.
export function entryViewState(search = '', rememberedFilters = {}) {
  if (isObservabilitySearch(search)) {
    return parseViewState(search);
  }
  return normalizeViewState({ ...sharedFilters(rememberedFilters), view: 'overview' });
}

export function switchView(state, view) {
  if (view === 'detail' && !cleanText(state?.run)) {
    return normalizeViewState(state);
  }
  return normalizeViewState({ ...state, view });
}

export function openRun(state, runId) {
  return normalizeViewState({ ...state, view: 'detail', run: runId });
}

export function drillDown(state, patch = {}) {
  const shared = { ...normalizeViewState(state) };
  LIST_ONLY_KEYS.forEach((key) => {
    shared[key] = DEFAULT_VIEW_STATE[key];
  });
  return normalizeViewState({ ...shared, ...patch, view: 'runs' });
}

export function updateFilters(state, patch = {}) {
  return normalizeViewState({ ...state, ...patch });
}

export function removeDrillCondition(state, key) {
  const keys = key === 'period' ? ['from', 'to'] : [key];
  const next = { ...state };
  keys.forEach((name) => {
    next[name] = DEFAULT_VIEW_STATE[name];
  });
  return normalizeViewState(next);
}

export function toggleSort(state, sortKey) {
  const current = normalizeViewState(state);
  if (current.sort === sortKey) {
    return normalizeViewState({ ...current, order: current.order === 'desc' ? 'asc' : 'desc' });
  }
  return normalizeViewState({ ...current, sort: sortKey, order: 'desc' });
}

export function drillConditions(state) {
  const current = normalizeViewState(state);
  const conditions = [];
  if (current.session) {
    conditions.push({ key: 'session', label: `会话 ${current.session}` });
  }
  if (current.tool) {
    conditions.push({ key: 'tool', label: `工具 ${current.tool}` });
  }
  if (current.from || current.to) {
    conditions.push({ key: 'period', label: `时段 ${formatPeriod(current.from, current.to)}` });
  }
  if (current.min_ms) {
    conditions.push({ key: 'min_ms', label: `总耗时 ≥ ${formatDuration(current.min_ms)}` });
  }
  return conditions;
}

/* ---------------- request URLs ---------------- */

const SHARED_QUERY_KEYS = ['window', 'user', 'workspace', 'status', 'model'];
const RUNS_QUERY_KEYS = [...SHARED_QUERY_KEYS, 'session', 'tool', 'from', 'to', 'min_ms', 'sort', 'order'];

function queryFor(state, keys) {
  const current = normalizeViewState(state);
  const params = new URLSearchParams();
  keys.forEach((key) => {
    if (current[key]) {
      params.set(key, current[key]);
    }
  });
  return params;
}

export function buildOverviewUrl(state) {
  return `/api/local-observability/overview?${queryFor(state, SHARED_QUERY_KEYS)}`;
}

export function buildRunsUrl(state, { cursor = '', limit = RUNS_PAGE_SIZE } = {}) {
  const params = queryFor(state, RUNS_QUERY_KEYS);
  params.set('limit', String(limit));
  if (cleanText(cursor)) {
    params.set('cursor', cleanText(cursor));
  }
  return `/api/local-observability/runs?${params}`;
}

// ``workspace`` is only a lookup hint (the run's workspace when known); the
// server still checks visibility.
export function buildRunDetailUrl(runId, workspace = '') {
  const path = `/agentic/performance/runs/${encodeURIComponent(cleanText(runId))}`;
  const hint = cleanText(workspace);
  return hint ? `${path}?${new URLSearchParams({ workspace: hint })}` : path;
}

// The run list query without the cursor; a change resets pagination.
export function runsQueryKey(state) {
  return queryFor(state, RUNS_QUERY_KEYS).toString();
}

/* ---------------- payload normalization ---------------- */

function normalizeRunRow(row) {
  const value = asObject(row);
  return {
    ...value,
    run_id: cleanText(value.run_id),
    session_id: cleanText(value.session_id),
    workspace_id: cleanText(value.workspace_id),
    user_id: cleanText(value.user_id),
    status: cleanText(value.status),
    failure_category: cleanText(value.failure_category),
    duration_ms: toNumber(value.duration_ms),
    start_ms: optionalNumber(value.start_ms),
    iterations: toNumber(value.iterations),
    llm_calls: toNumber(value.llm_calls),
    tool_calls: toNumber(value.tool_calls),
    complete: value.complete !== false,
  };
}

export function normalizeOverview(payload) {
  const body = asObject(payload);
  const summary = asObject(body.summary);
  const options = asObject(body.options);
  return {
    window: asObject(body.window),
    options: {
      users: asArray(options.users).map(cleanText).filter(Boolean),
      workspaces: asArray(options.workspaces)
        .map((item) => ({
          id: cleanText(item?.id),
          name: cleanText(item?.name),
          owner: cleanText(item?.owner),
          isDefault: item?.is_default === true,
        }))
        .filter((item) => item.id),
      userWorkspaces: asObject(options.user_workspaces),
      models: asArray(options.models).map(cleanText).filter(Boolean),
    },
    summary: {
      ...summary,
      run_count: toNumber(summary.run_count),
      error_count: toNumber(summary.error_count),
      cancelled_count: toNumber(summary.cancelled_count),
      success_rate: optionalNumber(summary.success_rate),
      duration_ms: summary.duration_ms ? asObject(summary.duration_ms) : null,
      avg_duration_ms: optionalNumber(summary.avg_duration_ms),
      tokens: asObject(summary.tokens),
    },
    trend: asArray(body.trend),
    tools: asArray(body.tools),
    breakdown: body.breakdown ? asObject(body.breakdown) : null,
    recentRuns: asArray(body.recent_runs).map(normalizeRunRow),
  };
}

export function normalizeRuns(payload) {
  const body = asObject(payload);
  return {
    total: toNumber(body.total),
    runs: asArray(body.runs).map(normalizeRunRow),
    nextCursor: cleanText(body.next_cursor),
  };
}

export function normalizeRunDetail(payload) {
  const body = asObject(payload);
  const run = asObject(body.run);
  return {
    run: run.run_id ? { ...normalizeRunRow(run), breakdown: asObject(run.breakdown) } : null,
    nextRun: cleanText(body.next_run?.run_id) ? normalizeRunRow(body.next_run) : null,
    events: asArray(body.events).filter((event) => cleanText(event?.span_id)),
    llmTotal: asObject(body.llm_total),
    tools: asArray(body.tools).filter((tool) => tool && typeof tool === 'object'),
  };
}

/* ---------------- data states ---------------- */

export function isObservabilityDisabledError(error) {
  return Number(error?.status) === 409 && error?.code === 'OBSERVABILITY_DISABLED';
}

// Distinguishes "no data" from "collection off", "record gone" (not visible or
// past retention) and "query failed" so an empty window is never presented as
// zero failures.
export function resolveDataState({ loading = false, error = null, hasData = false } = {}) {
  if (isObservabilityDisabledError(error)) {
    return 'disabled';
  }
  if (loading && !hasData) {
    return 'loading';
  }
  if (error && !hasData) {
    return Number(error.status) === 404 ? 'missing' : 'error';
  }
  if (error) {
    return 'stale-error';
  }
  return 'ready';
}

/* ---------------- overview helpers ---------------- */

export function workspaceChoices(options, user) {
  const all = asArray(options?.workspaces);
  const allowed = asObject(options?.userWorkspaces)[cleanText(user)];
  if (!cleanText(user) || !Array.isArray(allowed)) {
    return all;
  }
  return all.filter((workspace) => allowed.includes(workspace.id));
}

const UNOWNED_GROUP = '未指定所有者';

// Display names by workspace id: every user's personal workspace has the same
// name, so a shared name carries its owner ("默认工作空间 · user-a").
export function workspaceLabels(workspaces) {
  const list = asArray(workspaces).filter((workspace) => workspace?.id);
  const nameOf = (workspace) => workspace.name || workspace.id;
  const counts = new Map();
  list.forEach((workspace) => counts.set(nameOf(workspace), (counts.get(nameOf(workspace)) || 0) + 1));
  return new Map(list.map((workspace) => {
    const shared = counts.get(nameOf(workspace)) > 1 && cleanText(workspace.owner);
    return [workspace.id, shared ? `${nameOf(workspace)} · ${cleanText(workspace.owner)}` : nameOf(workspace)];
  }));
}

// A run's workspace as the backend names it ("默认工作空间 · user-a" when the
// name is shared), falling back to the filter options, then to its id.
export function runWorkspaceLabel(row, labels) {
  const name = cleanText(row?.workspace_name);
  if (name) {
    const owner = cleanText(row?.workspace_owner);
    return owner ? `${name} · ${owner}` : name;
  }
  return labels?.get(cleanText(row?.workspace_id)) || cleanText(row?.workspace_id) || '—';
}

// The choices grouped by owner, workspaces without an owner last; the group
// heading names the owner, so a label is just the workspace name. A closed
// select shows only the selected label, so that one alone carries its owner
// when another choice has the same name.
export function workspaceGroups(workspaces, selectedId = '') {
  const qualified = workspaceLabels(workspaces);
  const groups = new Map();
  for (const workspace of asArray(workspaces)) {
    if (!workspace?.id) {
      continue;
    }
    const owner = cleanText(workspace.owner);
    if (!groups.has(owner)) {
      groups.set(owner, []);
    }
    const name = workspace.id === selectedId ? qualified.get(workspace.id) : workspace.name || workspace.id;
    groups.get(owner).push({ id: workspace.id, label: `${name}${workspace.isDefault ? ' · 全局默认' : ''}` });
  }
  const byLabel = (left, right) => left.label.localeCompare(right.label) || left.id.localeCompare(right.id);
  const owners = [...groups.keys()].filter(Boolean).sort((left, right) => left.localeCompare(right));
  if (groups.has('')) {
    owners.push('');
  }
  return owners.map((owner) => ({
    key: `owner:${owner}`,
    label: owner || UNOWNED_GROUP,
    workspaces: groups.get(owner).sort(byLabel),
  }));
}

export function selectUser(state, user, options) {
  const next = { ...state, user: cleanText(user) };
  const choices = workspaceChoices(options, next.user);
  // Until the workspace list has loaded there is nothing to check against.
  const known = asArray(options?.workspaces).length > 0;
  if (next.workspace && known && !choices.some((workspace) => workspace.id === next.workspace)) {
    next.workspace = '';
  }
  return normalizeViewState(next);
}

// With nearest rank, Pk is the slowest run whenever ceil(k·n) reaches n: P99
// until 100 samples, P90 until 10. Such rows are marked rather than hidden.

export function percentileRows(durations, sampleCount = 0) {
  const values = asObject(durations);
  const p99 = optionalNumber(values.p99);
  if (p99 === null) {
    return [];
  }
  const samples = toNumber(sampleCount);
  return PERCENTILE_KEYS.map((key) => {
    const value = toNumber(values[key]);
    const percent = Number(key.slice(1));
    return {
      key,
      label: key.toUpperCase(),
      value,
      widthPct: p99 > 0 ? Math.min(100, (value / p99) * 100) : 0,
      isSlowest: samples > 0 && Math.ceil((percent / 100) * samples) >= samples,
      // Fewest samples for which this percentile falls below the slowest run.
      minSamples: Math.ceil(100 / (100 - percent) - 1e-9),
    };
  });
}

const TREND_MAX_X_LABELS = 8;
const TREND_Y_TICKS = 4;

// Smallest 1 / 2 / 5 x 10^n step whose ticks cover the maximum: whole run
// counts on at most five gridlines.
function countAxis(maximum) {
  let step = null;
  for (let magnitude = 1; step === null; magnitude *= 10) {
    step = [1, 2, 5].map((factor) => factor * magnitude).find((value) => value * TREND_Y_TICKS >= maximum) ?? null;
  }
  const top = Math.max(step, Math.ceil(maximum / step) * step);
  const ticks = [];
  for (let value = 0; value <= top; value += step) {
    ticks.push({ value, pct: (value / top) * 100 });
  }
  return { top, ticks };
}

// Stacked columns on a whole-count axis: failures sit on the baseline so they
// compare across time; time labels are spread over at most eight columns.
export function trendChart(trend, bucketMs) {
  const buckets = asArray(trend);
  const maximum = Math.max(0, ...buckets.map((bucket) => toNumber(bucket?.run_count)));
  const { top, ticks } = countAxis(maximum);
  const labelEvery = Math.max(1, Math.ceil(buckets.length / TREND_MAX_X_LABELS));
  const bars = buckets.map((bucket, index) => {
    const runCount = toNumber(bucket?.run_count);
    const errorCount = Math.min(runCount, toNumber(bucket?.error_count));
    const cancelledCount = Math.min(runCount - errorCount, toNumber(bucket?.cancelled_count));
    return {
      key: `${bucket?.start_ms ?? index}`,
      startMs: toNumber(bucket?.start_ms),
      endMs: toNumber(bucket?.end_ms),
      runCount,
      // Awaiting input counts as success, as in the success rate.
      successCount: runCount - errorCount - cancelledCount,
      cancelledCount,
      errorCount,
      failureRate: runCount ? errorCount / runCount : null,
      heightPct: (runCount / top) * 100,
      cancelledShare: runCount ? cancelledCount / runCount : 0,
      errorShare: runCount ? errorCount / runCount : 0,
      label: formatBucketLabel(bucket?.start_ms, bucketMs),
      range: formatBucketRange(bucket?.start_ms, bucket?.end_ms, bucketMs),
      showLabel: index % labelEvery === 0,
    };
  });
  return { bars, yTicks: ticks };
}

export function toolRankRows(tools) {
  const rows = asArray(tools).slice(0, 5);
  const maximum = Math.max(1, ...rows.map((row) => toNumber(row?.avg_ms)));
  return rows.map((row, index) => ({
    rank: index + 1,
    toolName: cleanText(row?.tool_name) || '—',
    calls: toNumber(row?.calls),
    failures: toNumber(row?.failures),
    avgMs: toNumber(row?.avg_ms),
    widthPct: (toNumber(row?.avg_ms) / maximum) * 100,
  }));
}

export function averageStepRows(breakdown) {
  if (!breakdown) {
    return [];
  }
  const total = BREAKDOWN_SEGMENTS.reduce((sum, segment) => sum + toNumber(breakdown[segment.key]), 0);
  return BREAKDOWN_SEGMENTS
    .map((segment) => ({
      ...segment,
      value: toNumber(breakdown[segment.key]),
      sharePct: total ? (toNumber(breakdown[segment.key]) / total) * 100 : 0,
    }))
    .sort((left, right) => right.value - left.value);
}

/* ---------------- run detail helpers ---------------- */

export function breakdownSegments(breakdown, durationMs) {
  const total = Math.max(toNumber(durationMs), 0);
  return BREAKDOWN_SEGMENTS.map((segment) => {
    const value = toNumber(asObject(breakdown)[segment.key]);
    return { ...segment, value, sharePct: total ? (value / total) * 100 : 0 };
  });
}

const KIND_ORDER = {
  run: 0,
  loop: 1,
  iteration: 2,
  context: 3,
  llm: 4,
  tool: 5,
};

function compareEvents(left, right) {
  const byStart = toNumber(left.event.start_ms) - toNumber(right.event.start_ms);
  if (byStart) {
    return byStart;
  }
  return (KIND_ORDER[left.event.kind] ?? 9) - (KIND_ORDER[right.event.kind] ?? 9);
}

function sortTree(nodes) {
  nodes.sort(compareEvents);
  nodes.forEach((node) => sortTree(node.children));
  return nodes;
}

// Builds the call chain from span ids. A unit whose parent never ended (the
// run was interrupted) hangs off the run root and is flagged as detached.
export function buildCallTree(events) {
  const list = asArray(events).filter((event) => cleanText(event?.span_id));
  const nodes = new Map(
    list.map((event) => [event.span_id, { event, children: [], detached: event.detached === true }]),
  );
  const rootEvent = list.find((event) => event.kind === 'run');
  const rootNode = rootEvent ? nodes.get(rootEvent.span_id) : null;
  const roots = [];
  for (const node of nodes.values()) {
    const parent = nodes.get(node.event.parent_span_id);
    if (node === rootNode) {
      roots.push(node);
    } else if (parent && parent !== node) {
      parent.children.push(node);
    } else if (rootNode) {
      node.detached = true;
      rootNode.children.push(node);
    } else {
      roots.push(node);
    }
  }
  return sortTree(roots);
}

const WATERFALL_KINDS = new Set(['context', 'llm', 'tool']);

function waterfallRow(event, run, depth, label = eventLabel(event)) {
  const origin = toNumber(run?.start_ms);
  const total = Math.max(toNumber(run?.duration_ms), 1);
  const offsetMs = Math.max(0, toNumber(event.start_ms) - origin);
  const durationMs = Math.max(0, toNumber(event.duration_ms));
  const offsetPct = Math.min(100, (offsetMs / total) * 100);
  return {
    key: event.span_id,
    kind: event.kind,
    depth,
    label,
    offsetMs,
    durationMs,
    offsetPct,
    widthPct: Math.max(0.5, Math.min(100 - offsetPct, (durationMs / total) * 100)),
  };
}

const byStart = (left, right) => toNumber(left.start_ms) - toNumber(right.start_ms);

// A round cut short by a failure or cancellation has no iteration event; its
// header spans the calls that did end.
function unfinishedIteration(number, children) {
  const start = Math.min(...children.map((event) => toNumber(event.start_ms)));
  const end = Math.max(...children.map((event) => toNumber(event.start_ms) + toNumber(event.duration_ms)));
  return {
    span_id: `iteration-unfinished-${number}`,
    kind: 'iteration',
    iteration: number,
    start_ms: start,
    duration_ms: end - start,
  };
}

// Parents of an event, nearest first; the bound only guards against bad data.
function ancestors(event, bySpan) {
  const chain = [];
  let current = bySpan.get(event?.parent_span_id);
  while (current && chain.length < 64) {
    chain.push(current);
    current = bySpan.get(current.parent_span_id);
  }
  return chain;
}

// Loops and rounds record which agent ran them; a sub-agent's or a tool's own
// loop hangs off the run like the main one, so only this tells them apart.
// Records without a caller predate it and are the main agent's.
function isOtherAgent(event) {
  const caller = cleanText(asObject(event?.attrs).caller);
  return (event?.kind === 'loop' || event?.kind === 'iteration') && Boolean(caller) && caller !== 'main';
}

// Iteration waterfall (§10.2): the main agent's rounds, each with the calls
// made directly in it; offsets and widths are fractions of the run duration.
// A sub-agent's rounds (numbered from 1 again) and work inside a tool are not
// rounds of the run, as for the run's iteration count; the call chain shows them.
export function buildWaterfall(events, run) {
  const list = asArray(events).filter(Boolean);
  const bySpan = new Map(list.filter((event) => event.span_id).map((event) => [event.span_id, event]));
  const groups = new Map();
  const groupOf = (key, number) => {
    if (!groups.has(key)) {
      groups.set(key, { number, header: null, children: [] });
    }
    return groups.get(key);
  };
  for (const event of list) {
    const isUnit = event.kind === 'iteration' || (WATERFALL_KINDS.has(event.kind) && !event.nested);
    const chain = isUnit ? ancestors(event, bySpan) : [];
    if (!isUnit || isOtherAgent(event) || chain.some((parent) => parent.kind === 'tool' || isOtherAgent(parent))) {
      continue;
    }
    if (event.kind === 'iteration') {
      if (event.iteration != null) {
        groupOf(event.span_id, event.iteration).header = event;
      }
      continue;
    }
    const round = chain.find((parent) => parent.kind === 'iteration');
    if (round?.iteration != null) {
      groupOf(round.span_id, round.iteration).children.push(event);
    } else if (!round && event.iteration != null && ['', 'main'].includes(cleanText(asObject(event.attrs).caller))) {
      // The round's own event is missing (cut short or dropped): group by number.
      groupOf(`round-${event.iteration}`, event.iteration).children.push(event);
    }
  }
  const ordered = [...groups.values()]
    .filter((group) => group.header || group.children.length)
    .map((group) => ({
      ...group,
      unfinished: !group.header,
      header: group.header || unfinishedIteration(group.number, group.children),
    }));
  ordered.sort((left, right) => byStart(left.header, right.header) || toNumber(left.number) - toNumber(right.number));
  return ordered.flatMap((group) => [
    waterfallRow(group.header, run, 0, group.unfinished ? `iteration #${group.number} · 未结束` : undefined),
    ...group.children.sort(byStart).map((event) => waterfallRow(event, run, 1)),
  ]);
}

export function llmRows(events) {
  return asArray(events)
    .filter((event) => event.kind === 'llm')
    .sort((left, right) => toNumber(left.start_ms) - toNumber(right.start_ms))
    .map((event, index) => {
      const attrs = asObject(event.attrs);
      return {
        key: event.span_id,
        index: index + 1,
        model: cleanText(attrs.model) || '—',
        provider: cleanText(attrs.model_provider) || '—',
        caller: cleanText(attrs.caller),
        tokensInput: toNumber(attrs.tokens_input),
        tokensOutput: toNumber(attrs.tokens_output),
        durationMs: toNumber(event.duration_ms),
        status: cleanText(event.status),
      };
    });
}

export function toolTotals(tools) {
  return asArray(tools).reduce(
    (total, row) => ({
      calls: total.calls + toNumber(row?.calls),
      failures: total.failures + toNumber(row?.failures),
      sumMs: total.sumMs + toNumber(row?.sum_ms),
    }),
    { calls: 0, failures: 0, sumMs: 0 },
  );
}

const EVENT_LABELS = {
  run: () => 'run',
  loop: (event, attrs) => {
    const caller = cleanText(attrs.caller);
    return [
      'loop',
      caller && caller !== 'main' ? caller : '',
      attrs.iterations != null ? `${toNumber(attrs.iterations)} iterations` : '',
    ].filter(Boolean).join(' · ');
  },
  iteration: (event) => `iteration #${event.iteration ?? '—'}`,
  context: (event, attrs) =>
    (attrs.message_count != null ? `上下文构建 · ${toNumber(attrs.message_count)} 条消息` : '上下文构建'),
  llm: (event, attrs) => {
    const tokens = toNumber(attrs.tokens_input) + toNumber(attrs.tokens_output);
    return [cleanText(attrs.model) || 'llm', `${formatMetric(tokens)} tok`, cleanText(attrs.finish_reason)]
      .filter(Boolean)
      .join(' · ');
  },
  tool: (event, attrs) => {
    const toolName = cleanText(attrs.tool_name) || 'tool';
    const operation = cleanText(attrs.operation);
    return operation ? `${toolName} · ${operation}` : toolName;
  },
};

export function eventLabel(event) {
  const label = EVENT_LABELS[event?.kind];
  return label ? label(event, asObject(event?.attrs)) : cleanText(event?.kind) || '—';
}

/* ---------------- labels and formatting ---------------- */

// A whole row opens its run on click as a pointer shortcut; the row keeps its
// table semantics and the run ID cell is the keyboard / screen-reader control.
export function clickableRowProps(onActivate, selected = false) {
  return {
    className: `obs-clickable-row${selected ? ' is-selected' : ''}`,
    // Selecting text in a row (to copy an ID) is not a request to open it.
    onClick: () => {
      if (!globalThis.getSelection?.()?.toString()) {
        onActivate();
      }
    },
  };
}

export function statusMeta(status) {
  return STATUS_META[cleanText(status)] || UNKNOWN_STATUS;
}

export function failureCategoryDescription(category) {
  return FAILURE_CATEGORY_DESCRIPTIONS[cleanText(category)] || '';
}

export function entryLabel(entry) {
  return ENTRY_LABELS[cleanText(entry)] || cleanText(entry) || '—';
}

export function isAnonymousUser(userId) {
  const value = cleanText(userId);
  return !value || value === 'anonymous';
}

export function formatUser(userId) {
  return isAnonymousUser(userId) ? '匿名' : cleanText(userId);
}

export function formatDuration(value) {
  const ms = Number(value);
  if (!Number.isFinite(ms) || ms <= 0) {
    return '0s';
  }
  if (ms < 10_000) {
    return `${(ms / 1000).toFixed(2)}s`;
  }
  if (ms < 60_000) {
    return `${(ms / 1000).toFixed(1)}s`;
  }
  const seconds = Math.round(ms / 1000);
  return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
}

// Formatters are built once: they are used for every cell and bar.
const METRIC_FORMAT = new Intl.NumberFormat('zh-CN');
const TIMESTAMP_FORMAT = new Intl.DateTimeFormat('zh-CN', {
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});
const MONTH_DAY_FORMAT = new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit' });
const UTC_DAY_FORMAT = new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit', timeZone: 'UTC' });
const HOUR_MINUTE_FORMAT = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false });

export function formatMetric(value) {
  const number = Number(value || 0);
  return Number.isFinite(number) ? METRIC_FORMAT.format(number) : '—';
}

const COMPACT_UNITS = [['B', 1e9, 2], ['M', 1e6, 2], ['K', 1e3, 1]];

// One notation from a thousand up (3.0K, 12.0K, 1.00M); a value that rounds up
// to the next unit is shown in it (999,960 -> 1.00M, never 1000.0K).
export function formatCompact(value) {
  const number = Number(value || 0);
  if (!Number.isFinite(number)) {
    return '—';
  }
  if (Math.abs(number) < 1000) {
    return formatMetric(number);
  }
  for (const [unit, size, digits] of COMPACT_UNITS) {
    const amount = (Math.abs(number) / size).toFixed(digits);
    if (Number(amount) >= 1) {
      return `${number < 0 ? '-' : ''}${amount}${unit}`;
    }
  }
  return formatMetric(number);
}

export function formatPercent(value) {
  const number = optionalNumber(value);
  return number === null ? '—' : `${Math.round(number * 1000) / 10}%`;
}

// Binary multiples with the familiar GB / MB / KB labels; a value that rounds
// up to the next unit is shown in it (1 GB − 1 byte -> 1 GB, never 1024.0 MB).
export function formatBytes(value) {
  const bytes = Math.max(0, toNumber(value));
  const units = [['B', 1], ['KB', 1024], ['MB', 1024 ** 2], ['GB', 1024 ** 3]];
  let index = units.length - 1;
  while (index > 0 && bytes < units[index][1]) {
    index -= 1;
  }
  let amount = Number((bytes / units[index][1]).toFixed(1));
  if (amount >= 1024 && index < units.length - 1) {
    index += 1;
    amount = Number((bytes / units[index][1]).toFixed(1));
  }
  return `${index === 0 ? bytes : amount} ${units[index][0]}`;
}

export function formatTimestamp(value) {
  const number = optionalNumber(value);
  if (number === null || number <= 0) {
    return '—';
  }
  return TIMESTAMP_FORMAT.format(new Date(number));
}

const DAY_MS = 24 * 60 * 60 * 1000;

// Day buckets are UTC days on the server (§10.2), so they are labelled in UTC;
// a local date would shift every bar by one day west of UTC.
// A drill-down period that covers whole UTC days (a day bar) reads as those
// days, like the bar it came from; other periods read in local time.
function formatPeriod(from, to) {
  const start = optionalNumber(from);
  const end = optionalNumber(to);
  if (start !== null && end !== null && start % DAY_MS === 0 && end % DAY_MS === 0 && end > start) {
    const last = UTC_DAY_FORMAT.format(new Date(end - 1));
    const first = UTC_DAY_FORMAT.format(new Date(start));
    return first === last ? `${first}（UTC）` : `${first}–${last}（UTC）`;
  }
  return `${formatTimestamp(from)}–${formatTimestamp(to)}`;
}

function formatBucketRange(startMs, endMs, bucketMs) {
  const start = optionalNumber(startMs);
  const end = optionalNumber(endMs);
  if (start === null || end === null) {
    return '';
  }
  if (toNumber(bucketMs) >= DAY_MS) {
    return `${formatBucketLabel(start, bucketMs)}（UTC）`;
  }
  const day = MONTH_DAY_FORMAT.format(new Date(start));
  return `${day} ${formatBucketLabel(start, bucketMs)}–${formatBucketLabel(end, bucketMs)}`;
}

function formatBucketLabel(startMs, bucketMs) {
  const number = optionalNumber(startMs);
  if (number === null) {
    return '';
  }
  return (toNumber(bucketMs) >= DAY_MS ? UTC_DAY_FORMAT : HOUR_MINUTE_FORMAT).format(new Date(number));
}

export function shortId(value, maximum = 18) {
  const text = cleanText(value) || '—';
  return text.length <= maximum ? text : `${text.slice(0, 8)}…${text.slice(-6)}`;
}

/* ---------------- global configuration (configuration center) ---------------- */

const GIB = 1024 ** 3;

export const DEFAULT_OBSERVABILITY_CONFIG = Object.freeze({
  enabled: true,
  retention_days: 30,
  max_storage_gib: 2,
});

const gibToBytes = (gib) => Math.round(Number(gib) * GIB);

// Significant digits rather than fixed decimals, so a small cap (a few MB)
// never shows as 0 GB; the exact byte count is only replaced when edited.
export function configDraftFromPayload(payload) {
  const body = asObject(payload);
  const bytes = toNumber(body.max_storage_bytes);
  return {
    enabled: body.enabled === true,
    retention_days: toNumber(body.retention_days) || DEFAULT_OBSERVABILITY_CONFIG.retention_days,
    max_storage_gib: bytes > 0 ? Number((bytes / GIB).toPrecision(6)) : DEFAULT_OBSERVABILITY_CONFIG.max_storage_gib,
  };
}

export function validateConfigDraft(draft) {
  const errors = {};
  const retention = Number(draft?.retention_days);
  if (!Number.isInteger(retention) || retention < 1 || retention > 3650) {
    errors.retention_days = '保留天数须为 1–3650 的整数';
  }
  // Checked on the bytes actually sent: the server requires at least 1 byte.
  const gib = Number(draft?.max_storage_gib);
  if (!Number.isFinite(gib) || gibToBytes(gib) < 1) {
    errors.max_storage_gib = '容量上限须大于 0（至少 1 字节）';
  }
  return errors;
}

// A cap at which the data already stored reaches the 90% eviction mark: saving
// it deletes the oldest whole days at the next maintenance pass.
export function capTriggersEviction(draft, storage) {
  const gib = Number(draft?.max_storage_gib);
  const used = toNumber(storage?.used_bytes);
  return Number.isFinite(gib) && gib > 0 && used > 0 && used >= gibToBytes(gib) * 0.9;
}

export function capBytesLabel(draft) {
  const gib = Number(draft?.max_storage_gib);
  return Number.isFinite(gib) && gib > 0 ? formatBytes(gibToBytes(gib)) : '';
}

// Only changed fields are sent; the storage cap is edited in GB (1024³ bytes), stored in bytes.
export function configPatch(saved, draft) {
  const patch = {};
  if (Boolean(draft.enabled) !== Boolean(saved.enabled)) {
    patch.enabled = Boolean(draft.enabled);
  }
  if (Number(draft.retention_days) !== Number(saved.retention_days)) {
    patch.retention_days = Number(draft.retention_days);
  }
  if (Number(draft.max_storage_gib) !== Number(saved.max_storage_gib)) {
    patch.max_storage_bytes = gibToBytes(draft.max_storage_gib);
  }
  return patch;
}
