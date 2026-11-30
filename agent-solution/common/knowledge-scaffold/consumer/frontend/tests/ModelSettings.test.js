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
const { GlobalModelSettings } = await vite.ssrLoadModule(
  '/src/features/settings/models/ModelSettings.jsx',
);

after(async () => {
  await vite.close();
});

const profile = {
  id: 'model-demo',
  name: '演示模型',
  provider: 'openai_compatible',
  base_url: 'https://api.example.com/v1',
  model: 'model-demo',
  has_api_key: true,
  enabled: true,
  timeout: 60,
  max_tokens: 4096,
  temperature: 0.7,
};

const response = (payload) => ({
  ok: true,
  status: 200,
  headers: new Headers(),
  json: async () => payload,
});

async function withMountedSettings(testFn) {
  const dom = new JSDOM('<!doctype html><div id="root"></div>');
  const names = ['window', 'document', 'navigator', 'HTMLElement'];
  const previous = new Map(
    names.map((name) => [name, Object.getOwnPropertyDescriptor(globalThis, name)]),
  );
  for (const name of names) {
    Object.defineProperty(globalThis, name, {
      configurable: true,
      writable: true,
      value: dom.window[name],
    });
  }
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;

  const { createRoot } = await import('react-dom/client');
  const root = createRoot(document.getElementById('root'));
  const request = async (url, options = {}) => {
    if (url === '/api/system-config' && !options.method) {
      return response({ llm_profiles: { profiles: [profile] } });
    }
    if (url === '/api/system-config/test' && options.method === 'POST') {
      return response({ success: true, message: '连接正常' });
    }
    throw new Error(`unexpected request ${url}`);
  };
  const waitFor = async (predicate) => {
    for (let attempt = 0; attempt < 30; attempt += 1) {
      if (predicate()) {
        return;
      }
      await act(async () => new Promise((resolve) => setTimeout(resolve, 5)));
    }
    assert.fail('等待界面状态更新超时');
  };
  const findButton = (label, scope = document) =>
    [...scope.querySelectorAll('button')].find(
      (button) => button.textContent.trim() === label,
    );

  try {
    await act(async () => {
      root.render(
        React.createElement(GlobalModelSettings, {
          canEdit: true,
          request,
          referenceInventory: { complete: true, entries: [] },
        }),
      );
    });
    await waitFor(() => document.querySelector('.mw-model-actions'));
    await testFn({ findButton, waitFor });
  } finally {
    await act(async () => root.unmount());
    dom.window.close();
    for (const [name, descriptor] of previous) {
      if (descriptor) {
        Object.defineProperty(globalThis, name, descriptor);
      } else {
        delete globalThis[name];
      }
    }
    delete globalThis.IS_REACT_ACT_ENVIRONMENT;
  }
}

test('模型列表不展示临时测试状态，行测试仍在页面反馈结果', () =>
  withMountedSettings(async ({ findButton, waitFor }) => {
    const headers = [...document.querySelectorAll('thead th')].map((cell) =>
      cell.textContent.trim(),
    );
    assert.equal(headers.includes('连接测试'), false);
    assert.equal(document.body.textContent.includes('未测试'), false);

    await act(async () =>
      findButton('测试', document.querySelector('.mw-model-actions')).click(),
    );
    await waitFor(() =>
      document.querySelector('.mw-model-feedback')?.textContent.includes('连接正常'),
    );
  }));

test('弹窗测试只在弹窗内反馈，不写入页面级提示', () =>
  withMountedSettings(async ({ findButton, waitFor }) => {
    await act(async () => findButton('编辑').click());
    const dialog = document.querySelector('.ui-modal');
    assert.ok(dialog);

    await act(async () => findButton('测试', dialog).click());
    await waitFor(() =>
      dialog.querySelector('.mw-model-test-message')?.textContent.includes('连接正常'),
    );
    assert.equal(document.querySelector('.mw-model-feedback'), null);
  }));
