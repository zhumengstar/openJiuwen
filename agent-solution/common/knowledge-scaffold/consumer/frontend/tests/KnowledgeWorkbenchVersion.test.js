// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import React, { act } from 'react';
import { createRoot } from 'react-dom/client';
import { JSDOM } from 'jsdom';
import { createServer } from 'vite';

function installDomGlobals(dom) {
  const globals = {
    window: dom.window,
    document: dom.window.document,
    IS_REACT_ACT_ENVIRONMENT: true,
  };
  const previous = new Map(Object.keys(globals).map((key) => [
    key, Object.getOwnPropertyDescriptor(globalThis, key),
  ]));
  Object.assign(globalThis, globals);
  return () => {
    for (const [key, descriptor] of previous) {
      if (descriptor) {
        Object.defineProperty(globalThis, key, descriptor);
      } else {
        delete globalThis[key];
      }
    }
  };
}

test('workbench pins file requests and preserves the draft on historical write rejection', async () => {
  const dom = new JSDOM('<div id="root"></div>', { url: 'http://localhost/' });
  const restoreGlobals = installDomGlobals(dom);
  const originalFetch = globalThis.fetch;
  const requests = [];
  globalThis.fetch = async (url, options = {}) => {
    requests.push({ url, options });
    if (options.method) {
      return new Response(JSON.stringify({
        error: '历史版本只读。需要修改时先设为激活版本。',
        code: 'ONTOLOGY_VERSION_READ_ONLY',
      }), { status: 409 });
    }
    return new Response(JSON.stringify({ content: '# Synthetic draft', version: '1.0.0' }));
  };
  const vite = await createServer({
    root: fileURLToPath(new URL('../', import.meta.url)),
    appType: 'custom',
    logLevel: 'silent',
    server: { middlewareMode: true, hmr: false },
    plugins: [{
      name: 'synthetic-file-request-transport',
      enforce: 'pre',
      transform(_code, id) {
        if (id.endsWith('/shared/api/auth.js')) {
          return 'export const authFetch = (...args) => globalThis.fetch(...args);';
        }
        return null;
      },
    }],
  });
  const root = createRoot(document.getElementById('root'));
  try {
    const { default: Workbench } = await vite.ssrLoadModule('/src/features/knowledge/KnowledgeWorkbench.jsx');
    const { AuthCtx } = await vite.ssrLoadModule('/src/features/auth/useAuthContext.js');
    const pkg = {
      id: 'knowledge_package_demo', name: 'Synthetic package',
      active_version: '1.0.0', versions: ['1.0.0', '2.0.0'],
    };
    const kb = {
      packages: [pkg], pkg, pkgId: pkg.id,
      tree: [{
        type: 'directory', name: 'objects', path: 'objects', children: [
          { type: 'file', name: 'asset.md', path: 'objects/asset.md', viewable: true },
        ],
      }],
      sel: { dir: 'objects', file: 'objects/asset.md' },
      canManage: true, canActivate: true, viewingActive: true,
      viewVersion: '1.0.0', versionOverride: null,
    };
    const render = async () => {
      await act(async () => root.render(React.createElement(
        AuthCtx.Provider, { value: { workspaceId: 'workspace_demo' } },
        React.createElement(Workbench, { kb, focusRequest: { tab: 'files' } }),
      )));
      await act(async () => new Promise((resolve) => setTimeout(resolve, 20)));
    };
    const click = async (label) => {
      const button = [...document.querySelectorAll('button')].find((item) => item.textContent.trim() === label);
      assert.ok(button, `Missing button: ${label}`);
      await act(async () => button.click());
    };
    await render();
    assert.match(requests[0].url, /version=1\.0\.0/);
    await click('编辑');
    await click('保存');
    const save = requests.find(({ options }) => options.method === 'PUT');
    assert.equal(JSON.parse(save.options.body).version, '1.0.0');
    assert.equal(document.querySelector('textarea').value, '# Synthetic draft');
    assert.match(document.body.textContent, /保存失败：历史版本只读/);

    const input = document.querySelector('input[type="file"]');
    Object.defineProperty(input, 'files', { value: [new File(['# Synthetic upload'], 'asset.md')] });
    await act(async () => input.dispatchEvent(new dom.window.Event('change', { bubbles: true })));
    const upload = requests.find(({ options }) => options.method === 'POST');
    assert.equal(upload.options.body.get('version'), '1.0.0');

    kb.viewingActive = false;
    kb.versionOverride = '1.0.0';
    kb.pkg = { ...pkg, active_version: '2.0.0' };
    await click('取消');
    await render();
    assert.match(document.body.textContent, /历史版本只读/);
    assert.equal([...document.querySelectorAll('button')].some((item) =>
      ['编辑', '＋ 上传 Markdown'].includes(item.textContent.trim())), false);

    kb.viewVersion = '2.0.0';
    kb.versionOverride = null;
    kb.viewingActive = true;
    await render();
    assert.match(requests.at(-1).url, /version=2\.0\.0/);
  } finally {
    await act(async () => root.unmount());
    await vite.close();
    dom.window.close();
    globalThis.fetch = originalFetch;
    restoreGlobals();
  }
});
