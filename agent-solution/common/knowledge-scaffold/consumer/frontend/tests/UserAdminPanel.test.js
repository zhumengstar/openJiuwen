// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { JSDOM } from 'jsdom';
import React, { act } from 'react';
import { createServer } from 'vite';

const frontendRoot = fileURLToPath(new URL('../', import.meta.url));
const vite = await createServer({
  root: frontendRoot,
  appType: 'custom',
  logLevel: 'silent',
  server: { middlewareMode: true },
});
const { default: UserAdminPanel } = await vite.ssrLoadModule(
  '/src/features/settings/admin/UserAdminPanel.jsx',
);

after(async () => vite.close());

function jsonResponse(payload) {
  return new Response(JSON.stringify(payload), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  });
}

async function withRenderedPanel(run) {
  const dom = new JSDOM('<!doctype html><html><body><div id="root"></div></body></html>', {
    url: 'http://localhost/',
  });
  const globals = {
    window: dom.window,
    document: dom.window.document,
    navigator: dom.window.navigator,
    HTMLElement: dom.window.HTMLElement,
    IS_REACT_ACT_ENVIRONMENT: true,
  };
  const original = new Map(Object.keys(globals).map((name) => [
    name, Object.getOwnPropertyDescriptor(globalThis, name),
  ]));
  for (const [name, value] of Object.entries(globals)) {
    Object.defineProperty(globalThis, name, { configurable: true, writable: true, value });
  }
  const { createRoot } = await import('react-dom/client');
  const root = createRoot(document.getElementById('root'));
  const click = async (button) => {
    await act(async () => {
      button.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true }));
    });
  };
  const change = async (select, value) => {
    await act(async () => {
      select.value = String(value);
      select.dispatchEvent(new dom.window.Event('change', { bubbles: true }));
    });
  };
  const waitFor = async (assertion) => {
    let lastError;
    for (let attempt = 0; attempt < 30; attempt += 1) {
      await act(async () => new Promise((resolve) => setTimeout(resolve, 0)));
      try {
        return assertion();
      } catch (error) {
        lastError = error;
      }
    }
    throw lastError;
  };
  try {
    await run({ root, click, change, waitFor });
  } finally {
    await act(async () => root.unmount());
    dom.window.close();
    for (const [name, descriptor] of original) {
      if (descriptor === undefined) {
        delete globalThis[name];
      } else {
        Object.defineProperty(globalThis, name, descriptor);
      }
    }
  }
}

test('user management pages, shows total, and falls back to a full legacy list', async () => {
  await withRenderedPanel(async ({ root, click, change, waitFor }) => {
    const calls = [];
    let legacy = false;
    let empty = false;
    const allUsers = Array.from({ length: 51 }, (_, index) => ({
      username: index === 0 ? 'admin' : `user-${index}`,
      role: index === 0 ? 'admin' : 'user',
    }));
    const request = async (url) => {
      calls.push(url);
      if (legacy) {
        return jsonResponse({ users: empty ? [] : [{ username: 'admin', role: 'admin' }] });
      }
      const params = new URL(url, 'http://localhost').searchParams;
      const page = Number(params.get('page'));
      const pageSize = Number(params.get('page_size'));
      return jsonResponse({
        users: allUsers.slice((page - 1) * pageSize, page * pageSize),
        total: allUsers.length, page, page_size: pageSize,
        has_next: page * pageSize < allUsers.length,
      });
    };
    await act(async () => {
      root.render(React.createElement(UserAdminPanel, {
        currentUser: { username: 'admin', role: 'admin' }, request,
      }));
    });
    await waitFor(() => assert.match(document.body.textContent, /共 51 个用户/));
    const pageSizeSelect = () => document.querySelector('select[aria-label="每页显示用户数"]');
    assert.equal(pageSizeSelect().value, '20');
    assert.ok(calls.includes('/auth/users?page=1&page_size=20'));
    const button = (label) => [...document.querySelectorAll('button')]
      .find((item) => item.textContent.trim() === label);
    assert.equal(button('上一页').disabled, true);
    await click(button('下一页'));
    await waitFor(() => assert.match(document.body.textContent, /第 2 \/ 3 页/));
    assert.match(document.body.textContent, /user-20/);
    assert.ok(calls.includes('/auth/users?page=2&page_size=20'));

    await change(pageSizeSelect(), 50);
    await waitFor(() => assert.match(document.body.textContent, /第 1 \/ 2 页/));
    assert.ok(calls.includes('/auth/users?page=1&page_size=50'));
    await click(button('下一页'));
    await waitFor(() => assert.match(document.body.textContent, /user-50/));
    assert.match(document.body.textContent, /第 2 \/ 2 页/);
    assert.equal(button('下一页').disabled, true);
    assert.ok(calls.includes('/auth/users?page=2&page_size=50'));

    await change(pageSizeSelect(), 10);
    await waitFor(() => assert.match(document.body.textContent, /第 1 \/ 6 页/));
    assert.ok(calls.includes('/auth/users?page=1&page_size=10'));

    legacy = true;
    await click(button('刷新'));
    await waitFor(() => assert.match(document.body.textContent, /共 1 个用户/));
    assert.equal(button('下一页').disabled, true);
    assert.match(document.body.textContent, /第 1 \/ 1 页/);

    empty = true;
    await click(button('刷新'));
    await waitFor(() => assert.equal(document.querySelector('nav[aria-label="用户分页"]'), null));
  });
});
