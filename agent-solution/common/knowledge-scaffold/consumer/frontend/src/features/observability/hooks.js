// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import {
  useCallback,
  useEffect,
  useEffectEvent,
  useImperativeHandle,
  useMemo,
  useState,
} from 'react';

import { requestObservabilityJson } from './api.js';
import { isObservabilitySearch, notifyObservabilityStatusChanged } from './entry.js';
import {
  buildRunDetailUrl,
  clearViewState,
  entryViewState,
  isObservabilityDisabledError,
  normalizeRunDetail,
  normalizeViewState,
  parseViewState,
  serializeViewState,
  sharedFilters,
} from './model.js';

const EMPTY_RESULT = Object.freeze({ key: '', url: '', data: null, error: null });

// What a request result means for the current request. Data is shown only when
// it answers exactly ``url``: after a failed query with new filters the previous
// rows (and their cursor) must not stand in for it, while a failed refresh of
// the same query (only the nonce differs) keeps its data as stale.
export function requestView(result, key, url) {
  return {
    data: Boolean(url) && result.url === url ? result.data : null,
    error: Boolean(key) && result.key === key ? result.error : null,
    loading: Boolean(key) && result.key !== key,
  };
}

// Fetches ``url`` while enabled. A successful result is reused until the query
// changes or ``reload`` is called, so switching views does not re-run it.
// Loading is derived from the request key, so no state is set synchronously
// inside the effect.
export function useObservabilityData(request, url, { enabled = true, onData = null } = {}) {
  const [nonce, setNonce] = useState(0);
  const [result, setResult] = useState(EMPTY_RESULT);
  const [wasEnabled, setWasEnabled] = useState(enabled);
  if (wasEnabled !== enabled) {
    setWasEnabled(enabled);
    // A re-enabled request never shows the error it ended with last time.
    if (enabled && result.error) {
      setNonce((value) => value + 1);
    }
  }
  const key = enabled && url ? `${nonce}|${url}` : '';
  const fetchKey = key && !(result.key === key && !result.error) ? key : '';
  const deliver = useEffectEvent((data) => onData?.(data));

  useEffect(() => {
    if (!fetchKey) {
      return undefined;
    }
    const controller = new AbortController();
    requestObservabilityJson(request, url, { signal: controller.signal })
      .then((data) => {
        if (!controller.signal.aborted) {
          setResult({ key: fetchKey, url, data, error: null });
          deliver(data);
        }
      })
      .catch((error) => {
        if (controller.signal.aborted || error?.name === 'AbortError') {
          return;
        }
        setResult((current) => ({
          key: fetchKey,
          url,
          data: current.url === url ? current.data : null,
          error,
        }));
        if (isObservabilityDisabledError(error)) {
          notifyObservabilityStatusChanged();
        }
      });
    return () => controller.abort();
  }, [fetchKey, request, url]);

  const reload = useCallback(() => setNonce((value) => value + 1), []);
  return { ...requestView(result, key, url), reload };
}

// Shared by every place that shows one run: returns only data that belongs to
// ``runId`` so a slow response for a previous run is never displayed.
export function runDetailFor(data, runId) {
  const detail = data ? normalizeRunDetail(data) : null;
  return detail?.run?.run_id && detail.run.run_id === runId ? detail : null;
}

export function useRunDetail(request, runId, { workspace = '', enabled = true } = {}) {
  const { data, error, loading, reload } = useObservabilityData(
    request,
    runId ? buildRunDetailUrl(runId, workspace) : '',
    { enabled },
  );
  // Normalised once per response, so views memoising on it keep their work.
  const detail = useMemo(() => runDetailFor(data, runId), [data, runId]);
  return { detail, error, loading, reload };
}

// Cursor pagination: a stack of cursors per run-list query; any query change
// starts over from the first page.
export function cursorPager(pages, queryKey) {
  const stack = pages.queryKey === queryKey ? pages.stack : [''];
  return {
    cursor: stack.at(-1),
    page: stack.length,
    hasPrevious: stack.length > 1,
    next: (cursor) => (cursor ? { queryKey, stack: [...stack, cursor] } : null),
    previous: () => ({ queryKey, stack: stack.length > 1 ? stack.slice(0, -1) : stack }),
  };
}

export function useCursorPager(queryKey) {
  const [pages, setPages] = useState({ queryKey, stack: [''] });
  if (pages.queryKey !== queryKey) {
    // Coming back to an earlier query starts over too, instead of reviving
    // that query's old page.
    setPages({ queryKey, stack: [''] });
  }
  const pager = cursorPager(pages, queryKey);
  return {
    ...pager,
    next: (cursor) => {
      const nextPages = pager.next(cursor);
      if (nextPages) {
        setPages(nextPages);
      }
    },
    previous: () => setPages(pager.previous()),
  };
}

// The last window and filters, restored by the navigation entry (§6.1). Kept
// for the page session and per user, so a later sign-in on the same tab does
// not inherit them.
let lastFilters = { owner: '', filters: {} };

export function rememberFilters(owner, state) {
  lastFilters = { owner, filters: sharedFilters(state) };
}

export function recalledFilters(owner) {
  return lastFilters.owner === owner ? lastFilters.filters : {};
}

// Browser-history side of the URL view state. Writes only the keys this
// feature owns; ``win`` is injectable so it can be exercised without React.
export function createViewHistory(win) {
  const urlFor = (search) =>
    `${win.location.pathname}${search ? `?${search}` : ''}${win.location.hash}`;
  const write = (method, state) => {
    const search = serializeViewState(state, win.location.search);
    if (`?${search}` !== win.location.search) {
      win.history[method](win.history.state, '', urlFor(search));
    }
  };
  return {
    read: (remembered) => entryViewState(win.location.search, remembered),
    replace: (state) => write('replaceState', state),
    // ``markRun`` first records the opened run on the current entry, so going
    // back from the detail returns to the list with that row selected.
    go: (current, next, { markRun = '' } = {}) => {
      if (markRun) {
        write('replaceState', { ...current, run: markRun });
      }
      write('pushState', next);
      return normalizeViewState(next);
    },
    // Leaving the surface drops its keys so a reload does not reopen it.
    clear: () => win.history.replaceState(win.history.state, '', urlFor(clearViewState(win.location.search))),
    // An entry without our keys belongs to another surface; the app shell
    // switches away from this one instead of the view resetting in place.
    listen: (onState) => {
      const onPopState = () => {
        if (isObservabilitySearch(win.location.search)) {
          onState(parseViewState(win.location.search));
        }
      };
      win.addEventListener('popstate', onPopState);
      return () => win.removeEventListener('popstate', onPopState);
    },
  };
}

// Page state lives in the query string so refresh, back/forward and shared
// links restore the same view; no router library is involved. ``entryHandle``
// lets the navigation entry reopen the overview while already on the surface.
// ``allowUser`` is false for non-admin users, who only ever see their own runs:
// a user condition from a shared link or remembered filters is dropped, so it
// neither reaches the URL nor is passed on.
export function useUrlViewState({ owner = '', entryHandle = null, allowUser = true } = {}) {
  const viewHistory = useMemo(() => createViewHistory(window), []);
  const sanitize = useCallback(
    (next) => (allowUser || !next.user ? next : { ...next, user: '' }),
    [allowUser],
  );
  const [state, setState] = useState(() => sanitize(viewHistory.read(recalledFilters(owner))));

  useEffect(() => {
    // A no-op after navigate(); normalises the URL for the first state and
    // for entries reached through back / forward.
    viewHistory.replace(state);
    rememberFilters(owner, state);
  }, [viewHistory, owner, state]);

  useEffect(() => viewHistory.listen((next) => setState(sanitize(next))), [viewHistory, sanitize]);

  // Leaving the surface drops its keys; only an unmount does, never a change of
  // ``allowUser`` while the surface stays open.
  useEffect(() => () => viewHistory.clear(), [viewHistory]);

  const navigate = useCallback(
    (next, options) => setState(viewHistory.go(state, sanitize(next), options)),
    [viewHistory, state, sanitize],
  );

  useImperativeHandle(entryHandle, () => ({
    enterOverview: () => navigate(entryViewState('', state)),
  }), [navigate, state]);

  return [state, navigate];
}
