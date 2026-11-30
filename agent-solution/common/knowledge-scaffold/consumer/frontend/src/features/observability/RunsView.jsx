// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { ChevronLeft, ChevronRight, X } from 'lucide-react';

import {
  DataTable,
  FailureBadge,
  IncompleteBadge,
  ObservabilityPanel,
  ObservabilityState,
  RunIdButton,
  StatusPill,
} from './components.jsx';
import {
  RUNS_PAGE_SIZE,
  clickableRowProps,
  drillConditions,
  formatDuration,
  formatMetric,
  formatTimestamp,
  formatUser,
  isAnonymousUser,
  resolveDataState,
  shortId,
} from './model.js';

function SortHeader({ label, sortKey, state, onSort }) {
  const active = state.sort === sortKey;
  let arrow = '↕';
  if (active) {
    arrow = state.order === 'desc' ? '↓' : '↑';
  }
  return (
    <button
      type="button"
      className="obs-sort"
      aria-label={`按${label}排序`}
      aria-pressed={active}
      onClick={() => onSort(sortKey)}
    >
      {label} {arrow}
    </button>
  );
}

// Screen readers announce the sorted column from its header cell.
function ariaSort(state, sortKey) {
  if (state.sort !== sortKey) {
    return undefined;
  }
  return state.order === 'desc' ? 'descending' : 'ascending';
}

function CellLink({ value, title, onClick }) {
  return (
    <button
      type="button"
      className="obs-link"
      title={title}
      onClick={(event) => {
        event.stopPropagation();
        onClick();
      }}
    >
      {value}
    </button>
  );
}

function RunRow({ row, selected, onOpenRun, onFilter, canFilterUser }) {
  return (
    <tr {...clickableRowProps(() => onOpenRun(row), selected)}>
      <td>{formatTimestamp(row.start_ms)}</td>
      <td><RunIdButton runId={row.run_id} onOpen={() => onOpenRun(row)} /></td>
      {/* Non-admin users only see their own runs, so they get no initiator column. */}
      {canFilterUser && (
        <td>
          {isAnonymousUser(row.user_id) ? formatUser(row.user_id) : (
            <CellLink value={formatUser(row.user_id)} title="按该发起人筛选" onClick={() => onFilter({ user: row.user_id })} />
          )}
        </td>
      )}
      <td>
        {row.session_id ? (
          <CellLink
            value={shortId(row.session_id, 14)}
            title="按该会话筛选"
            onClick={() => onFilter({ session: row.session_id })}
          />
        ) : '—'}
      </td>
      <td><StatusPill status={row.status} /></td>
      <td>{formatDuration(row.duration_ms)}</td>
      <td>{formatMetric(row.iterations)}</td>
      <td>{formatMetric(row.llm_calls)}</td>
      <td>{formatMetric(row.tool_calls)}</td>
      <td>
        <span className="obs-cell-badges">
          <FailureBadge category={row.failure_category} />
          {!row.complete && <IncompleteBadge />}
        </span>
      </td>
    </tr>
  );
}

function RunsTable({ state, runs, selectedRunId, onSort, onOpenRun, onFilter, canFilterUser }) {
  const columns = [
    {
      key: 'start',
      ariaSort: ariaSort(state, 'start_ms'),
      content: <SortHeader label="开始时间" sortKey="start_ms" state={state} onSort={onSort} />,
    },
    '运行 ID',
    ...(canFilterUser ? ['发起人'] : []),
    '会话',
    '状态',
    {
      key: 'duration',
      ariaSort: ariaSort(state, 'duration_ms'),
      content: <SortHeader label="总耗时" sortKey="duration_ms" state={state} onSort={onSort} />,
    },
    '迭代',
    'LLM 次数',
    '工具次数',
    '错误类型',
  ];
  return (
    <DataTable columns={columns} emptyText="当前筛选条件没有运行">
      {runs.map((row) => (
        <RunRow
          key={row.run_id}
          row={row}
          selected={row.run_id === selectedRunId}
          onOpenRun={onOpenRun}
          onFilter={onFilter}
          canFilterUser={canFilterUser}
        />
      ))}
    </DataTable>
  );
}

function Pager({ page, hasPrevious, hasNext, loading, onPrevious, onNext }) {
  return (
    <nav className="obs-pagination" aria-label="运行列表分页">
      <button type="button" disabled={loading || !hasPrevious} onClick={onPrevious}>
        <ChevronLeft size={15} aria-hidden="true" />
        上一页
      </button>
      <span>第 {page} 页 · 每页 {RUNS_PAGE_SIZE} 条</span>
      <button type="button" disabled={loading || !hasNext} onClick={onNext}>
        下一页
        <ChevronRight size={15} aria-hidden="true" />
      </button>
    </nav>
  );
}

export default function RunsView({
  state,
  runsData,
  pager,
  selectedRunId,
  onSort,
  onOpenRun,
  onFilter,
  onRemoveCondition,
  canFilterUser = true,
}) {
  const conditions = drillConditions(state);
  const { data, loading, error } = runsData;
  const dataState = resolveDataState({ loading, error, hasData: Boolean(data) });
  let body;
  if (dataState === 'loading') {
    body = <ObservabilityState kind="loading" title="正在查询运行列表" />;
  } else if (dataState === 'error' || dataState === 'missing') {
    body = <ObservabilityState kind="error" title="运行列表查询失败" detail={error.message} />;
  } else {
    body = (
      <RunsTable
        state={state}
        runs={data?.runs || []}
        selectedRunId={selectedRunId}
        onSort={onSort}
        onOpenRun={onOpenRun}
        onFilter={onFilter}
        canFilterUser={canFilterUser}
      />
    );
  }
  return (
    <ObservabilityPanel
      title="运行列表"
      description={`共 ${data ? formatMetric(data.total) : '—'} 条 · 点击行进入运行详情`}
    >
      {conditions.length > 0 && (
        <div className="obs-chips" role="group" aria-label="下钻条件">
          {conditions.map((condition) => (
            <button
              key={condition.key}
              type="button"
              className="obs-chip"
              title="移除该条件"
              aria-label={`移除条件：${condition.label}`}
              onClick={() => onRemoveCondition(condition.key)}
            >
              {condition.label}
              <X size={12} aria-hidden="true" />
            </button>
          ))}
        </div>
      )}
      {dataState === 'stale-error' && (
        <div className="obs-banner tone-error">刷新失败，当前保留上次数据：{error.message}</div>
      )}
      {body}
      <Pager
        page={pager.page}
        hasPrevious={pager.hasPrevious}
        hasNext={Boolean(data?.nextCursor)}
        loading={loading}
        onPrevious={pager.previous}
        onNext={() => pager.next(data?.nextCursor)}
      />
    </ObservabilityPanel>
  );
}
