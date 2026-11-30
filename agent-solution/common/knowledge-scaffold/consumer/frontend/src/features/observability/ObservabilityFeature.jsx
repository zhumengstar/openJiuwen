// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useState } from 'react';

import { authFetch } from '../../shared/api/auth.js';
import {
  DisabledState,
  FilterBar,
  ObservabilityPanel,
  ObservabilityState,
  RefreshButton,
  StatusBanner,
  ViewTabs,
  WindowPicker,
} from './components.jsx';
import { notifyObservabilityStatusChanged } from './entry.js';
import {
  useCursorPager,
  useObservabilityData,
  useRunDetail,
  useUrlViewState,
} from './hooks.js';
import {
  buildOverviewUrl,
  buildRunsUrl,
  drillDown,
  isObservabilityDisabledError,
  normalizeOverview,
  normalizeRuns,
  openRun,
  removeDrillCondition,
  resolveDataState,
  runsQueryKey,
  selectUser,
  switchView,
  toggleSort,
  updateFilters,
} from './model.js';
import OverviewView from './OverviewView.jsx';
import RunDetail from './RunDetail.jsx';
import RunsView from './RunsView.jsx';
import './observability.css';

const EMPTY_OPTIONS = Object.freeze({ users: [], workspaces: [], userWorkspaces: {}, models: [] });

const MAX_REMEMBERED_RUNS = 50;

function SessionFilter({ value, onCommit }) {
  const [draft, setDraft] = useState(value);
  const [shown, setShown] = useState(value);
  if (shown !== value) {
    // The condition changed elsewhere (a drill-down, a removed chip): show it
    // without remounting, so focus stays in the field after Enter.
    setShown(value);
    setDraft(value);
  }
  const commit = () => {
    if (draft.trim() !== value) {
      onCommit(draft.trim());
    }
  };
  return (
    <label>
      <span>会话</span>
      <input
        value={draft}
        placeholder="全部"
        onChange={(event) => setDraft(event.target.value)}
        onBlur={commit}
        onKeyDown={(event) => {
          if (event.key === 'Enter') {
            commit();
          }
        }}
      />
    </label>
  );
}

function OverviewContent({ overview, onDrill, onOpenRun }) {
  const dataState = resolveDataState({
    loading: overview.loading,
    error: overview.error,
    hasData: Boolean(overview.data),
  });
  if (dataState === 'error' || dataState === 'missing') {
    return (
      <ObservabilityPanel>
        <ObservabilityState kind="error" title="总览查询失败" detail={overview.error?.message} />
      </ObservabilityPanel>
    );
  }
  if (!overview.data) {
    return <ObservabilityPanel><ObservabilityState kind="loading" title="正在汇总运行数据" /></ObservabilityPanel>;
  }
  return (
    <>
      {dataState === 'stale-error' && (
        <div className="obs-banner tone-error">刷新失败，当前保留上次数据：{overview.error.message}</div>
      )}
      <OverviewView overview={overview.data} onDrill={onDrill} onOpenRun={onOpenRun} />
    </>
  );
}

function ViewContent({ state, navigate, requests, onOpenRun, isAdmin }) {
  if (state.view === 'detail') {
    return (
      <RunDetail
        key={state.run}
        runDetail={requests.runDetail}
        workspaces={requests.options.workspaces}
        onOpenRun={onOpenRun}
      />
    );
  }
  if (state.view === 'runs') {
    return (
      <RunsView
        state={state}
        runsData={requests.runs}
        pager={requests.pager}
        selectedRunId={state.run}
        onSort={(sortKey) => navigate(toggleSort(state, sortKey))}
        onOpenRun={(row) => onOpenRun(row, { fromList: true })}
        // Filtering by a row's initiator follows the user filter: it drops a
        // workspace outside that user's workspaces.
        onFilter={(patch) => navigate(
          'user' in patch ? selectUser(state, patch.user, requests.options) : updateFilters(state, patch),
        )}
        onRemoveCondition={(key) => navigate(removeDrillCondition(state, key))}
        canFilterUser={isAdmin}
      />
    );
  }
  return (
    <OverviewContent
      overview={requests.overview}
      onDrill={(patch) => navigate(drillDown(state, patch))}
      onOpenRun={onOpenRun}
    />
  );
}

// Each view only queries what it shows. Filter options depend only on the
// window (§6.1), so they are kept per window from any overview response; the
// list asks for the unfiltered overview only when it has none yet, through the
// same request the overview uses, so going back to an unfiltered overview
// reuses that response.
function useObservabilityRequests(request, state, { enabled, runWorkspace }) {
  const [optionsByWindow, setOptionsByWindow] = useState({});
  // Windows whose options a refresh asked to renew; the old ones stay shown.
  const [staleWindows, setStaleWindows] = useState([]);
  // Until a new window's options arrive, the last ones received stand in:
  // workspaces do not depend on the window, and an emptied filter bar flickers.
  const [latestOptions, setLatestOptions] = useState(null);
  const cachedOptions = optionsByWindow[state.window] || null;
  const rememberOptions = (payload) => {
    const { options } = normalizeOverview(payload);
    setOptionsByWindow((cache) => ({ ...cache, [state.window]: options }));
    setLatestOptions(options);
    setStaleWindows((windows) => windows.filter((window) => window !== state.window));
  };
  const onOverview = state.view === 'overview';
  const listNeedsOptions = state.view === 'runs' && (!cachedOptions || staleWindows.includes(state.window));
  const overviewRequest = useObservabilityData(
    request,
    buildOverviewUrl(onOverview ? state : { window: state.window }),
    { enabled: enabled && (onOverview || listNeedsOptions), onData: rememberOptions },
  );
  const pager = useCursorPager(runsQueryKey(state));
  const runsRequest = useObservabilityData(request, buildRunsUrl(state, { cursor: pager.cursor }), {
    enabled: enabled && state.view === 'runs',
  });
  const runDetail = useRunDetail(request, state.view === 'detail' ? state.run : '', {
    workspace: runWorkspace,
    enabled,
  });
  const overview = {
    ...overviewRequest,
    data: overviewRequest.data ? normalizeOverview(overviewRequest.data) : null,
  };
  const runs = { ...runsRequest, data: runsRequest.data ? normalizeRuns(runsRequest.data) : null };
  const all = [overview, runs, runDetail];
  return {
    overview,
    runs,
    runDetail,
    pager,
    options: cachedOptions || latestOptions || EMPTY_OPTIONS,
    loading: all.some((item) => item.loading),
    disabled: all.some((item) => isObservabilityDisabledError(item.error)),
    refresh: () => {
      // Refreshing also renews the filter options, keeping the current ones
      // until the new response arrives (or if it fails).
      setStaleWindows(Object.keys(optionsByWindow));
      all.forEach((item) => item.reload());
    },
  };
}

function PageHeader({ state, navigate, showActions, loading, onRefresh }) {
  return (
    <header className="obs-page-header">
      <div className="obs-page-heading">
        <div className="obs-eyebrow">运行观测</div>
        <ViewTabs
          view={state.view}
          hasRun={Boolean(state.run)}
          onSelect={(view) => navigate(switchView(state, view))}
        />
      </div>
      {showActions && (
        <div className="obs-page-actions">
          {state.view !== 'detail' && (
            <WindowPicker
              value={state.window}
              onChange={(value) => navigate(updateFilters(state, { window: value }))}
            />
          )}
          <RefreshButton loading={loading} onClick={onRefresh} />
        </div>
      )}
    </header>
  );
}

function Filters({ state, navigate, options, showUser }) {
  return (
    <FilterBar
      state={state}
      options={options}
      showUser={showUser}
      onUserChange={(user) => navigate(selectUser(state, user, options))}
      onChange={(patch) => navigate(updateFilters(state, patch))}
    >
      {state.view === 'runs' && (
        <SessionFilter
          value={state.session}
          onCommit={(session) => navigate(updateFilters(state, { session }))}
        />
      )}
    </FilterBar>
  );
}

export default function ObservabilityFeature({
  isAdmin = false,
  status = null,
  owner = '',
  entryHandle = null,
  onOpenConfig,
  request = authFetch,
}) {
  // Non-admin users only read their own runs: no user condition applies to them.
  const [state, navigate] = useUrlViewState({ owner, entryHandle, allowUser: isAdmin });
  // The workspace of the run last opened from a row, used as a lookup hint.
  // Workspaces of the runs opened from rows, kept per run so back / forward to
  // an earlier detail still sends its lookup hint.
  const [runWorkspaces, setRunWorkspaces] = useState({});
  const statusPending = Boolean(status && !status.loaded);
  const switchedOff = Boolean(status?.loaded && !status.error && !status.enabled);
  const requests = useObservabilityRequests(request, state, {
    enabled: !statusPending && !switchedOff,
    runWorkspace: runWorkspaces[state.run] || state.workspace,
  });
  const disabled = switchedOff || requests.disabled;
  const openRunRow = (row, { fromList = false } = {}) => {
    if (row.workspace_id) {
      setRunWorkspaces((known) => Object.fromEntries(
        [...Object.entries(known), [row.run_id, row.workspace_id]].slice(-MAX_REMEMBERED_RUNS),
      ));
    }
    navigate(openRun(state, row.run_id), { markRun: fromList ? row.run_id : '' });
  };
  const recheck = () => {
    notifyObservabilityStatusChanged();
    requests.refresh();
  };
  let body;
  if (statusPending) {
    body = <ObservabilityPanel><ObservabilityState kind="loading" title="正在读取观测状态" /></ObservabilityPanel>;
  } else if (disabled) {
    body = (
      <DisabledState isAdmin={isAdmin} checking={requests.loading} onRecheck={recheck} onOpenConfig={onOpenConfig} />
    );
  } else {
    body = (
      <>
        <StatusBanner status={status} isAdmin={isAdmin} onOpenConfig={onOpenConfig} />
        {state.view !== 'detail' && (
          <Filters state={state} navigate={navigate} options={requests.options} showUser={isAdmin} />
        )}
        <ViewContent state={state} navigate={navigate} requests={requests} onOpenRun={openRunRow} isAdmin={isAdmin} />
      </>
    );
  }
  return (
    <div className="obs-feature">
      <PageHeader
        state={state}
        navigate={navigate}
        showActions={!statusPending && !disabled}
        loading={requests.loading}
        onRefresh={requests.refresh}
      />
      {body}
    </div>
  );
}
