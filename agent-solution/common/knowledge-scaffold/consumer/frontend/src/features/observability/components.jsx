// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useEffect, useRef } from 'react';
import { LoaderCircle, RefreshCw } from 'lucide-react';

import {
  VIEW_TABS,
  WINDOW_OPTIONS,
  failureCategoryDescription,
  formatBytes,
  formatPercent,
  shortId,
  statusMeta,
  workspaceChoices,
  workspaceGroups,
  workspaceLabels,
} from './model.js';

export function ObservabilityState({
  kind = 'empty',
  title,
  detail = '',
  action = null,
  compact = false,
}) {
  return (
    <div
      className={`obs-state ${kind === 'error' ? 'is-error' : ''} ${compact ? 'is-compact' : ''}`}
      role={kind === 'error' ? 'alert' : 'status'}
    >
      {kind === 'loading' && (
        <LoaderCircle className="obs-spin" size={20} aria-hidden="true" />
      )}
      <strong>{title}</strong>
      {detail && <span>{detail}</span>}
      {action}
    </div>
  );
}

export function ObservabilityPanel({
  title,
  description,
  actions,
  className = '',
  children,
  ...props
}) {
  return (
    <section className={`obs-panel ${className}`.trim()} {...props}>
      {(title || description || actions) && (
        <div className="obs-panel-header">
          <div>
            {title && <h3>{title}</h3>}
            {description && <p>{description}</p>}
          </div>
          {actions && <div className="obs-panel-actions">{actions}</div>}
        </div>
      )}
      {children}
    </section>
  );
}

// The keyboard and screen-reader way into a run; the row click is a shortcut.
export function RunIdButton({ runId, onOpen }) {
  return (
    <button
      type="button"
      className="obs-link obs-mono"
      title={`${runId} · 查看运行详情`}
      aria-label={`查看运行 ${runId} 的详情`}
      onClick={(event) => {
        event.stopPropagation();
        onOpen();
      }}
    >
      {shortId(runId)}
    </button>
  );
}

export function StatusPill({ status }) {
  const meta = statusMeta(status);
  return <span className={meta.className}>{meta.label}</span>;
}

export function FailureBadge({ category }) {
  if (!category) {
    return <span className="obs-muted">—</span>;
  }
  return (
    <span className="obs-badge" title={failureCategoryDescription(category) || category}>
      {category}
    </span>
  );
}

export function IncompleteBadge() {
  return (
    <span className="obs-badge obs-badge-warn" title="明细被丢弃或运行中断，部分明细可能缺失">
      数据不完整
    </span>
  );
}

export function DataTable({ columns, children, emptyText = '暂无数据' }) {
  if (!children || (Array.isArray(children) && children.length === 0)) {
    return <ObservabilityState compact title={emptyText} />;
  }
  return (
    <div className="obs-table-wrap">
      <table className="obs-table">
        <thead>
          <tr>
            {columns.map((column) => (
              <th key={typeof column === 'string' ? column : column.key} aria-sort={column.ariaSort}>
                {typeof column === 'string' ? column : column.content}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>{children}</tbody>
      </table>
    </div>
  );
}

export function ViewTabs({ view, hasRun, onSelect }) {
  return (
    <nav className="obs-view-tabs" aria-label="运行观测视图">
      {VIEW_TABS.map((tab) => {
        const disabled = tab.id === 'detail' && !hasRun;
        return (
          <button
            key={tab.id}
            type="button"
            className={view === tab.id ? 'active' : ''}
            aria-current={view === tab.id ? 'page' : undefined}
            disabled={disabled}
            title={disabled ? '请从运行列表或最近运行中选择一条运行' : undefined}
            onClick={() => onSelect(tab.id)}
          >
            {tab.label}
          </button>
        );
      })}
    </nav>
  );
}

export function StatusBanner({ status, isAdmin, onOpenConfig }) {
  if (!status?.loaded || status.error) {
    return null;
  }
  const parts = [
    status.enabled ? '本地观测已启用' : '本地观测已关闭',
    status.retentionDays ? `事实保留 ${status.retentionDays} 天` : '',
  ];
  if (isAdmin && status.storage) {
    parts.push(
      `容量已用 ${formatPercent(status.storage.usageRatio)}` +
        `（${formatBytes(status.storage.usedBytes)} / ${formatBytes(status.storage.maxBytes)}）`,
    );
  }
  parts.push('纯本地、不出网');
  return (
    <div className="obs-banner tone-success obs-status-banner">
      <span>● {parts.filter(Boolean).join(' · ')}</span>
      {isAdmin && (
        <button type="button" className="obs-link" onClick={onOpenConfig}>
          前往配置中心修改 →
        </button>
      )}
    </div>
  );
}

export function DisabledState({ isAdmin, checking = false, onRecheck, onOpenConfig }) {
  return (
    <ObservabilityPanel>
      <ObservabilityState
        title="本地观测已关闭"
        detail="新运行不再采集观测数据；历史数据按保留期保存，重新开启后可查看。"
        action={(
          <div className="obs-state-actions">
            {isAdmin && (
              <button type="button" className="obs-button primary" onClick={onOpenConfig}>
                前往配置中心开启
              </button>
            )}
            <button type="button" className="obs-button" disabled={checking} onClick={onRecheck}>
              重新检查
            </button>
          </div>
        )}
      />
    </ObservabilityPanel>
  );
}

export function WindowPicker({ value, onChange }) {
  return (
    <div className="obs-window-picker" role="group" aria-label="时间窗口">
      {WINDOW_OPTIONS.map((option) => (
        <button
          key={option.id}
          type="button"
          className={value === option.id ? 'active' : ''}
          aria-pressed={value === option.id}
          onClick={() => onChange(option.id)}
        >
          {option.label}
        </button>
      ))}
    </div>
  );
}

function SelectFilter({ label, value, onChange, children }) {
  return (
    <label>
      <span>{label}</span>
      <select value={value} onChange={(event) => onChange(event.target.value)}>
        {children}
      </select>
    </label>
  );
}

function withCurrent(values, current) {
  return current && !values.includes(current) ? [...values, current] : values;
}

// Non-admin users only ever see their own runs, so they get no user filter.
export function FilterBar({ state, options, onUserChange, onChange, showUser = true, children = null }) {
  const users = withCurrent(options.users, state.user);
  const workspaces = workspaceChoices(options, state.user);
  const workspaceIds = workspaces.map((workspace) => workspace.id);
  const models = withCurrent(options.models, state.model);
  return (
    <section className="obs-filter-strip" aria-label="运行观测筛选条件">
      {showUser && (
        <SelectFilter label="用户" value={state.user} onChange={onUserChange}>
          <option value="">全部</option>
          {users.map((user) => (
            <option key={user} value={user}>{user === 'anonymous' ? '匿名' : user}</option>
          ))}
        </SelectFilter>
      )}
      <SelectFilter label="工作空间" value={state.workspace} onChange={(value) => onChange({ workspace: value })}>
        <option value="">全部</option>
        {workspaceGroups(workspaces, state.workspace).map((group) => (
          <optgroup key={group.key} label={group.label}>
            {group.workspaces.map((workspace) => (
              <option key={workspace.id} value={workspace.id}>{workspace.label}</option>
            ))}
          </optgroup>
        ))}
        {state.workspace && !workspaceIds.includes(state.workspace) && (
          <option value={state.workspace}>
            {workspaceLabels(options.workspaces).get(state.workspace) || state.workspace}
          </option>
        )}
      </SelectFilter>
      <SelectFilter label="状态" value={state.status} onChange={(value) => onChange({ status: value })}>
        <option value="">全部</option>
        <option value="success">成功</option>
        <option value="error">失败</option>
        <option value="cancelled">取消</option>
        <option value="awaiting_input">请求输入</option>
      </SelectFilter>
      <SelectFilter label="模型" value={state.model} onChange={(value) => onChange({ model: value })}>
        <option value="">全部</option>
        {models.map((model) => (
          <option key={model} value={model}>{model}</option>
        ))}
      </SelectFilter>
      {children}
    </section>
  );
}

export function RefreshButton({ loading, onClick }) {
  const button = useRef(null);
  // Disabling the focused button while loading drops keyboard focus: give it back.
  const refocus = useRef(false);
  useEffect(() => {
    if (!loading && refocus.current) {
      refocus.current = false;
      if (document.activeElement === document.body) {
        button.current?.focus();
      }
    }
  }, [loading]);
  const refresh = () => {
    refocus.current = document.activeElement === button.current;
    onClick();
  };
  return (
    <button ref={button} className="obs-button" type="button" onClick={refresh} disabled={loading}>
      <RefreshCw className={loading ? 'obs-spin' : ''} size={15} aria-hidden="true" />
      刷新
    </button>
  );
}
