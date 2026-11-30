// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useMemo, useState } from 'react';
import { ChevronDown, ChevronRight, Copy } from 'lucide-react';

import {
  DataTable,
  FailureBadge,
  ObservabilityPanel,
  ObservabilityState,
  StatusPill,
} from './components.jsx';
import {
  breakdownSegments,
  buildCallTree,
  buildWaterfall,
  entryLabel,
  eventLabel,
  formatDuration,
  formatMetric,
  formatTimestamp,
  formatUser,
  llmRows,
  resolveDataState,
  runWorkspaceLabel,
  shortId,
  statusMeta,
  toolTotals,
  workspaceLabels,
} from './model.js';

const DETAIL_TABS = [
  { id: 'callchain', label: '调用链' },
  { id: 'iterations', label: '迭代耗时' },
  { id: 'llm', label: 'LLM 明细' },
  { id: 'tools', label: '工具明细' },
];

// Spelled out so the CSS reachability check can see every emitted class.
const WATERFALL_BARS = {
  iteration: { className: 'obs-wf-iteration' },
  context: { className: 'obs-wf-context' },
  llm: { className: 'obs-wf-llm' },
  tool: { className: 'obs-wf-tool' },
};

const KIND_TAGS = {
  run: 'RUN',
  loop: 'LOOP',
  iteration: 'ITER',
  context: 'CTX',
  llm: 'LLM',
  tool: 'TOOL',
};

// The Clipboard API exists only in secure contexts; plain-HTTP deployments
// fall back to a selected textarea, and a failure is shown, not swallowed.
async function copyText(text) {
  if (navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(text);
    return;
  }
  const focused = document.activeElement;
  const area = document.createElement('textarea');
  area.value = text;
  area.setAttribute('readonly', '');
  area.style.position = 'fixed';
  area.style.opacity = '0';
  document.body.appendChild(area);
  area.select();
  try {
    if (!document.execCommand('copy')) {
      throw new Error('copy rejected');
    }
  } finally {
    area.remove();
    // Selecting the textarea moved focus; give it back to the copy button.
    focused?.focus?.();
  }
}

function CopyRunId({ runId }) {
  const [outcome, setOutcome] = useState('');
  const copy = async () => {
    try {
      await copyText(runId);
      setOutcome('copied');
    } catch {
      setOutcome('failed');
    }
  };
  const label = { copied: '已复制', failed: '复制失败，请手动选择' }[outcome] || '复制';
  return (
    <button type="button" className="obs-button" onClick={copy} title="复制运行 ID，用于在应用日志中检索">
      <Copy size={13} aria-hidden="true" />
      <span aria-live="polite">{label}</span>
    </button>
  );
}

function DetailHeader({ run, workspaces }) {
  // Opening a run (from a row or a link) moves focus here, so keyboard and
  // screen-reader users land on the detail instead of the page start.
  const heading = useCallback((node) => node?.focus({ preventScroll: true }), []);
  return (
    <div className="obs-run-heading">
      <div className="obs-run-title">
        <h2 ref={heading} tabIndex={-1} title={run.run_id}>运行详情 · {run.run_id}</h2>
        <CopyRunId runId={run.run_id} />
        <StatusPill status={run.status} />
        {/* Only failed, cancelled or interrupted runs carry a category. */}
        {run.failure_category && <FailureBadge category={run.failure_category} />}
      </div>
      <div className="obs-run-meta">
        <span title={run.workspace_id}>
          工作空间 {runWorkspaceLabel(run, workspaceLabels(workspaces))}
        </span>
        <span>发起人 {formatUser(run.user_id)}</span>
        <span>入口 {entryLabel(run.entry)}</span>
        <span>开始 {formatTimestamp(run.start_ms)}</span>
        <span>总耗时 {formatDuration(run.duration_ms)}</span>
        <span>模型 {run.model || '—'}</span>
        <span>{run.complete ? '数据完整' : '数据不完整'}</span>
      </div>
    </div>
  );
}

function BreakdownBar({ run, onSelectTab }) {
  const segments = breakdownSegments(run.breakdown, run.duration_ms);
  return (
    <section className="obs-breakdown" aria-label="耗时拆分">
      <div className="obs-breakdown-bar">
        {segments.map((segment) => (
          <button
            key={segment.key}
            type="button"
            className={segment.className}
            style={{ width: `${segment.sharePct}%` }}
            title={`${segment.label} ${formatDuration(segment.value)} · ${segment.sharePct.toFixed(1)}%`}
            disabled={!segment.tab}
            onClick={() => onSelectTab(segment.tab, segment.key === 'context_ms' ? 'context' : '')}
          />
        ))}
      </div>
      <div className="obs-breakdown-legend">
        {segments.map((segment) => (
          <div key={segment.key}>
            <i className={segment.className} />
            <span>{segment.label}</span>
            <strong>{formatDuration(segment.value)}</strong>
          </div>
        ))}
      </div>
    </section>
  );
}

function NodeAttributes({ event }) {
  const attrs = event.attrs || {};
  const entries = [
    ['状态', <StatusPill key="status" status={event.status} />],
    ['错误类型', event.failure_category || '—'],
  ];
  if (event.kind === 'llm') {
    entries.push(
      ['模型', attrs.model || '—'],
      ['调用方', attrs.caller || '—'],
      ['Token input / output', `${formatMetric(attrs.tokens_input)} / ${formatMetric(attrs.tokens_output)}`],
      ['缓存命中', formatMetric(attrs.tokens_cache_hit)],
      ['结束原因', attrs.finish_reason || '—'],
    );
  }
  if (event.kind === 'tool') {
    entries.push(
      ['工具', attrs.tool_name || '—'],
      ['操作', attrs.operation || '—'],
      ['错误码', attrs.error_code || '—'],
      ['输入 / 输出规模', `${formatMetric(attrs.input_chars)} / ${formatMetric(attrs.output_chars)} 字符`],
    );
  }
  return (
    <dl className="obs-node-attrs">
      {entries.map(([label, value]) => (
        <div key={label}>
          <dt>{label}</dt>
          <dd>{value}</dd>
        </div>
      ))}
    </dl>
  );
}

function TreeNode({ node, depth, runId, highlightKind, collapsed, expanded, onToggle, onExpand }) {
  const { event } = node;
  const hasChildren = node.children.length > 0;
  const isCollapsed = collapsed.has(event.span_id);
  const canExpand = event.kind === 'llm' || event.kind === 'tool';
  const label = event.kind === 'run' ? `run ${runId}` : eventLabel(event);
  return (
    <li>
      <div
        className={`obs-tree-row ${highlightKind && highlightKind === event.kind ? 'is-highlighted' : ''}`}
        style={{ paddingLeft: `${depth * 18}px` }}
      >
        {hasChildren ? (
          <button
            type="button"
            className="obs-tree-toggle"
            aria-label={isCollapsed ? '展开' : '折叠'}
            onClick={() => onToggle(event.span_id)}
          >
            {isCollapsed ? <ChevronRight size={13} /> : <ChevronDown size={13} />}
          </button>
        ) : <span className="obs-tree-dot">●</span>}
        <span className="obs-tree-kind">{KIND_TAGS[event.kind] || event.kind}</span>
        <button
          type="button"
          className="obs-tree-label"
          disabled={!canExpand}
          aria-expanded={canExpand ? expanded.has(event.span_id) : undefined}
          onClick={() => onExpand(event.span_id)}
        >
          {label}
          {event.nested && <em> · 嵌套</em>}
          {node.detached && <em className="obs-warn-text"> · 未结束</em>}
        </button>
        {event.status && event.status !== 'success' && <StatusPill status={event.status} />}
        <span className="obs-tree-duration">{formatDuration(event.duration_ms)}</span>
      </div>
      {expanded.has(event.span_id) && <NodeAttributes event={event} />}
      {hasChildren && !isCollapsed && (
        <ul>
          {node.children.map((child) => (
            <TreeNode
              key={child.event.span_id}
              node={child}
              depth={depth + 1}
              runId={runId}
              highlightKind={highlightKind}
              collapsed={collapsed}
              expanded={expanded}
              onToggle={onToggle}
              onExpand={onExpand}
            />
          ))}
        </ul>
      )}
    </li>
  );
}

function toggleIn(set, key) {
  const next = new Set(set);
  if (next.has(key)) {
    next.delete(key);
  } else {
    next.add(key);
  }
  return next;
}

function CallChain({ events, runId, highlightKind }) {
  const tree = useMemo(() => buildCallTree(events), [events]);
  const [collapsed, setCollapsed] = useState(() => new Set());
  const [expanded, setExpanded] = useState(() => new Set());
  if (!tree.length) {
    return <ObservabilityState compact title="本次运行没有明细记录" />;
  }
  return (
    <ul className="obs-tree">
      {tree.map((node) => (
        <TreeNode
          key={node.event.span_id}
          node={node}
          depth={0}
          runId={runId}
          highlightKind={highlightKind}
          collapsed={collapsed}
          expanded={expanded}
          onToggle={(key) => setCollapsed((current) => toggleIn(current, key))}
          onExpand={(key) => setExpanded((current) => toggleIn(current, key))}
        />
      ))}
    </ul>
  );
}

function Waterfall({ events, run }) {
  const rows = buildWaterfall(events, run);
  if (!rows.length) {
    return <ObservabilityState compact title="本次运行没有迭代记录" />;
  }
  return (
    <div className="obs-waterfall">
      <p className="obs-muted">横轴 = 运行总耗时 {formatDuration(run.duration_ms)}</p>
      {rows.map((row) => (
        <div
          key={row.key}
          className="obs-waterfall-row"
          title={`相对开始 +${formatDuration(row.offsetMs)} · 耗时 ${formatDuration(row.durationMs)}`}
        >
          <span style={{ paddingLeft: `${row.depth * 14}px` }}>{row.label}</span>
          <span className="obs-waterfall-track">
            <i
              className={WATERFALL_BARS[row.kind]?.className}
              style={{ left: `${row.offsetPct}%`, width: `${row.widthPct}%` }}
            />
          </span>
          <span>{formatDuration(row.durationMs)}</span>
        </div>
      ))}
    </div>
  );
}

function LlmTable({ events, total }) {
  const rows = llmRows(events);
  return (
    <DataTable columns={['#', '模型', 'Provider', '调用方', 'Tokens input / output', '耗时', '状态']} emptyText="没有模型调用">
      {rows.length > 0 && [
        ...rows.map((row) => (
          <tr key={row.key}>
            <td>{row.index}</td>
            <td>{row.model}</td>
            <td>{row.provider}</td>
            <td>{row.caller || '—'}</td>
            <td>{formatMetric(row.tokensInput)} / {formatMetric(row.tokensOutput)}</td>
            <td>{formatDuration(row.durationMs)}</td>
            <td><StatusPill status={row.status} /></td>
          </tr>
        )),
        <tr key="total" className="obs-total-row">
          <td colSpan={4}>合计 {formatMetric(total.calls ?? rows.length)} 次</td>
          <td>{formatMetric(total.tokens_input)} / {formatMetric(total.tokens_output)}</td>
          <td>{formatDuration(total.duration_ms)}</td>
          <td>—</td>
        </tr>,
      ]}
    </DataTable>
  );
}

function ToolTable({ tools }) {
  const total = toolTotals(tools);
  return (
    <>
      <DataTable columns={['工具', '调用', '累计耗时', '失败']} emptyText="没有直接工具调用">
        {tools.length > 0 && [
          ...tools.map((row) => (
            <tr key={row.tool_name}>
              <td>{row.tool_name}</td>
              <td>{formatMetric(row.calls)}</td>
              <td>{formatDuration(row.sum_ms)}</td>
              <td>{formatMetric(row.failures)}</td>
            </tr>
          )),
          <tr key="total" className="obs-total-row">
            <td>合计</td>
            <td>{formatMetric(total.calls)}</td>
            <td>{formatDuration(total.sumMs)}</td>
            <td>{formatMetric(total.failures)}</td>
          </tr>,
        ]}
      </DataTable>
      {tools.length > 0 && (
        <p className="obs-muted">累计耗时为各次调用之和；并发调用在耗时拆分中按时间并集计入"工具执行"。</p>
      )}
    </>
  );
}

function DetailBody({ detail, activeTab, highlightKind }) {
  if (activeTab === 'iterations') {
    return <Waterfall events={detail.events} run={detail.run} />;
  }
  if (activeTab === 'llm') {
    return <LlmTable events={detail.events} total={detail.llmTotal} />;
  }
  if (activeTab === 'tools') {
    return <ToolTable tools={detail.tools} />;
  }
  return <CallChain events={detail.events} runId={detail.run.run_id} highlightKind={highlightKind} />;
}

function ContinuationNote({ nextRun, workspaceId, onOpenRun }) {
  return (
    <div className="obs-banner">
      <span>
        该运行在向用户请求输入时结束；用户答复后，对话作为同一会话的新运行继续。
        {!nextRun && '暂未找到该会话的后续运行。'}
      </span>
      {nextRun && (
        <button
          type="button"
          className="obs-link"
          title={nextRun.run_id}
          onClick={() => onOpenRun({ ...nextRun, workspace_id: workspaceId })}
        >
          查看后续运行 {shortId(nextRun.run_id)} · {statusMeta(nextRun.status).label}
        </button>
      )}
    </div>
  );
}

export default function RunDetail({ runDetail, workspaces, onOpenRun }) {
  const [activeTab, setActiveTab] = useState('callchain');
  // Arrow, Home and End keys move between tabs and select them (WAI-ARIA tabs pattern).
  const moveTabFocus = (event) => {
    const index = DETAIL_TABS.findIndex((tab) => tab.id === activeTab);
    const last = DETAIL_TABS.length - 1;
    const target = {
      ArrowRight: index === last ? 0 : index + 1,
      ArrowLeft: index === 0 ? last : index - 1,
      Home: 0,
      End: last,
    }[event.key];
    if (target === undefined) {
      return;
    }
    event.preventDefault();
    const next = DETAIL_TABS[target];
    selectTab(next.id);
    event.currentTarget.querySelector(`#obs-tab-${next.id}`)?.focus();
  };
  const [highlightKind, setHighlightKind] = useState('');
  const { detail, loading, error } = runDetail;
  const selectTab = (tab, kind = '') => {
    setActiveTab(tab);
    setHighlightKind(kind);
  };
  const dataState = resolveDataState({ loading, error, hasData: Boolean(detail) });
  if (dataState === 'missing') {
    return (
      <ObservabilityPanel>
        <ObservabilityState
          title="无法查看该运行"
          detail="运行不存在、不在你可查看的范围内，或已按保留期清理。"
        />
      </ObservabilityPanel>
    );
  }
  if (dataState === 'error') {
    return (
      <ObservabilityPanel>
        <ObservabilityState kind="error" title="运行详情加载失败" detail={error.message} />
      </ObservabilityPanel>
    );
  }
  if (!detail) {
    return <ObservabilityPanel><ObservabilityState kind="loading" title="正在加载运行详情" /></ObservabilityPanel>;
  }
  const { run } = detail;
  return (
    <ObservabilityPanel className="obs-run-detail" aria-label={`运行 ${run.run_id} 详情`}>
      {dataState === 'stale-error' && (
        <div className="obs-banner tone-error">刷新失败，当前保留上次数据：{error.message}</div>
      )}
      <DetailHeader run={run} workspaces={workspaces} />
      {run.status === 'awaiting_input' && (
        <ContinuationNote nextRun={detail.nextRun} workspaceId={run.workspace_id} onOpenRun={onOpenRun} />
      )}
      {!run.complete && (
        <div className="obs-banner tone-warning">
          数据不完整：部分明细被丢弃或运行被中断，调用链、迭代耗时、LLM 明细与工具明细可能缺项；汇总数字（耗时拆分、调用数、Token）仍准确。
        </div>
      )}
      <BreakdownBar run={run} onSelectTab={selectTab} />
      <div className="obs-detail-tabs" role="tablist" aria-label="运行详情标签页" onKeyDown={moveTabFocus}>
        {DETAIL_TABS.map((tab) => (
          <button
            key={tab.id}
            id={`obs-tab-${tab.id}`}
            type="button"
            role="tab"
            aria-selected={activeTab === tab.id}
            aria-controls="obs-detail-panel"
            tabIndex={activeTab === tab.id ? 0 : -1}
            className={activeTab === tab.id ? 'active' : ''}
            onClick={() => selectTab(tab.id)}
          >
            {tab.label}
          </button>
        ))}
      </div>
      <div
        id="obs-detail-panel"
        className="obs-detail-content"
        role="tabpanel"
        aria-labelledby={`obs-tab-${activeTab}`}
      >
        <DetailBody detail={detail} activeTab={activeTab} highlightKind={highlightKind} />
      </div>
    </ObservabilityPanel>
  );
}
