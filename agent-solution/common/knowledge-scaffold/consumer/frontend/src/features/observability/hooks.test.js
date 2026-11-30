// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';
import { JSDOM } from 'jsdom';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

import {
  createViewHistory,
  cursorPager,
  recalledFilters,
  rememberFilters,
  requestView,
  runDetailFor,
  useUrlViewState,
} from './hooks.js';
import { openRun, parseViewState, updateFilters } from './model.js';

const ORIGIN = 'http://localhost';

function browser(path = '/?lang=zh') {
  return new JSDOM('', { url: `${ORIGIN}${path}` }).window;
}

const search = (win) => Object.fromEntries(new URLSearchParams(win.location.search));

function traverse(win, delta) {
  return new Promise((resolve) => {
    win.addEventListener('popstate', resolve, { once: true });
    win.history.go(delta);
  });
}

test('the history adapter normalises in place, pushes views and keeps foreign parameters', () => {
  const win = browser('/?lang=zh#top');
  const viewHistory = createViewHistory(win);
  const state = viewHistory.read({ window: '7d', user: 'user-a' });
  assert.deepEqual([state.view, state.window, state.user], ['overview', '7d', 'user-a']);

  viewHistory.replace(state);
  assert.equal(win.history.length, 1, 'the first state replaces the current entry');
  assert.deepEqual(search(win), { lang: 'zh', view: 'overview', window: '7d', user: 'user-a' });
  assert.equal(win.location.hash, '#top');

  const runs = viewHistory.go(state, updateFilters({ ...state, view: 'runs' }, { status: 'error' }));
  assert.equal(win.history.length, 2);
  assert.deepEqual([runs.view, runs.status], ['runs', 'error']);
  assert.equal(search(win).lang, 'zh');

  viewHistory.go(runs, runs);
  assert.equal(win.history.length, 2, 'an unchanged state does not add an entry');
  win.close();
});

test('going back from a run detail restores the list entry with that row selected', async () => {
  const win = browser('/?view=runs&user=user-a');
  const viewHistory = createViewHistory(win);
  const list = viewHistory.read({});
  const received = [];
  const stop = viewHistory.listen((state) => received.push(state));

  const detail = viewHistory.go(list, openRun(list, 'run-b'), { markRun: 'run-b' });
  assert.deepEqual([detail.view, detail.run], ['detail', 'run-b']);
  await traverse(win, -1);
  assert.equal(received.length, 1);
  assert.deepEqual([received[0].view, received[0].run, received[0].user], ['runs', 'run-b', 'user-a']);
  stop();
  win.close();
});

test('leaving the surface cleans its keys and a popstate onto a cleaned entry is left to the app shell', async () => {
  const win = browser('/?lang=zh');
  const viewHistory = createViewHistory(win);
  const overview = viewHistory.read({});
  viewHistory.replace(overview);
  viewHistory.go(overview, { ...overview, view: 'runs' });
  viewHistory.clear();
  assert.deepEqual(search(win), { lang: 'zh' });

  const received = [];
  const stop = viewHistory.listen((state) => received.push(state.view));
  await traverse(win, -1);
  assert.deepEqual(received, ['overview']);
  await traverse(win, 1);
  assert.deepEqual(received, ['overview'], 'an entry without view parameters belongs to another surface');
  stop();
  await traverse(win, -1);
  assert.deepEqual(received, ['overview'], 'no updates after unsubscribing');
  win.close();
});

test('the hook starts from the link, or from the last filters of the same user', () => {
  const previousWindow = globalThis.window;
  const render = (path, owner) => {
    globalThis.window = browser(path);
    function Probe() {
      const [state] = useUrlViewState({ owner });
      return React.createElement('output', null, `${state.view}|${state.window}|${state.user}`);
    }
    try {
      return renderToStaticMarkup(React.createElement(Probe));
    } finally {
      globalThis.window.close();
    }
  };
  try {
    rememberFilters('user-a', parseViewState('?view=runs&window=30d&user=user-c&tool=web_search'));
    assert.equal(render('/', 'user-a'), '<output>overview|30d|user-c</output>');
    assert.equal(render('/', 'user-b'), '<output>overview|24h|</output>');
    assert.equal(render('/?view=runs&window=1h', 'user-a'), '<output>runs|1h|</output>');
  } finally {
    globalThis.window = previousWindow;
  }
});

test('a user condition from a link does not apply to users without the user filter', () => {
  const previousWindow = globalThis.window;
  const render = (path, allowUser) => {
    globalThis.window = browser(path);
    function Probe() {
      const [state] = useUrlViewState({ owner: 'viewer', allowUser });
      return React.createElement('output', null, `${state.view}|${state.user}`);
    }
    try {
      return renderToStaticMarkup(React.createElement(Probe));
    } finally {
      globalThis.window.close();
    }
  };
  try {
    assert.equal(render('/?view=runs&user=admin', true), '<output>runs|admin</output>');
    assert.equal(render('/?view=runs&user=admin', false), '<output>runs|</output>');
  } finally {
    globalThis.window = previousWindow;
  }
});

test('remembered filters are scoped to their owner and keep only the shared conditions', () => {
  rememberFilters('user-a', parseViewState('?view=detail&run=r1&window=7d&model=model-a&session=s1'));
  assert.deepEqual(recalledFilters('user-a'), {
    window: '7d', user: '', workspace: '', status: '', model: 'model-a',
  });
  assert.deepEqual(recalledFilters('user-b'), {});
});

test('the cursor pager pages forward and back and restarts when the query changes', () => {
  let pages = { queryKey: 'window=24h', stack: [''] };
  let pager = cursorPager(pages, 'window=24h');
  assert.deepEqual([pager.cursor, pager.page, pager.hasPrevious], ['', 1, false]);
  assert.equal(pager.next(''), null, 'no next page without a cursor');

  pages = pager.next('cursor-2');
  pager = cursorPager(pages, 'window=24h');
  assert.deepEqual([pager.cursor, pager.page, pager.hasPrevious], ['cursor-2', 2, true]);

  pager = cursorPager(pages, 'window=24h&status=error');
  assert.deepEqual([pager.cursor, pager.page, pager.hasPrevious], ['', 1, false], 'a filter change starts over');

  pager = cursorPager(cursorPager(pages, 'window=24h').previous(), 'window=24h');
  assert.deepEqual([pager.cursor, pager.page], ['', 1]);
});

test('request results are shown only for the query they answer', () => {
  const failure = new Error('query failed');
  const loaded = { key: '0|/runs?window=24h', url: '/runs?window=24h', data: { runs: ['old'] }, error: null };

  assert.deepEqual(requestView(loaded, '0|/runs?window=24h', '/runs?window=24h'), {
    data: loaded.data, error: null, loading: false,
  });
  assert.deepEqual(
    requestView(loaded, '0|/runs?window=7d', '/runs?window=7d'),
    { data: null, error: null, loading: true },
    'a new query does not show the previous rows while it loads',
  );
  const failedNewQuery = { key: '0|/runs?window=7d', url: '/runs?window=7d', data: null, error: failure };
  assert.deepEqual(requestView(failedNewQuery, '0|/runs?window=7d', '/runs?window=7d'), {
    data: null, error: failure, loading: false,
  });
  const failedRefresh = { ...loaded, key: '1|/runs?window=24h', error: failure };
  assert.deepEqual(
    requestView(failedRefresh, '1|/runs?window=24h', '/runs?window=24h'),
    { data: loaded.data, error: failure, loading: false },
    'a failed refresh of the same query keeps its data as stale',
  );
  assert.deepEqual(requestView(loaded, '', ''), { data: null, error: null, loading: false });
});

test('a slow detail response for another run is never shown', () => {
  const payload = { run: { run_id: 'run-a' }, events: [] };
  assert.equal(runDetailFor(payload, 'run-a').run.run_id, 'run-a');
  assert.equal(runDetailFor(payload, 'run-b'), null);
  assert.equal(runDetailFor(null, 'run-a'), null);
});
