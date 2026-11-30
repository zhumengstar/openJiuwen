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
const { default: PersonalModelSettings } = await vite.ssrLoadModule(
  '/src/features/settings/models/PersonalModelSettings.jsx',
);

after(async () => {
  await vite.close();
});

const profile = {
  id: 'user:model/a',
  name: '我的模型',
  provider: 'deepseek',
  base_url: 'https://api.deepseek.com',
  model: 'deepseek-chat',
  has_api_key: true,
  enabled: true,
  timeout: 60,
  max_tokens: 4096,
  temperature: 0.7,
};

const jsonResponse = (payload, status = 200) =>
  new Response(JSON.stringify(payload), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });

async function withMountedSettings(request, run) {
  const dom = new JSDOM('<!doctype html><div id="root"></div>', {
    url: 'http://localhost/',
  });
  const globals = {
    window: dom.window,
    document: dom.window.document,
    navigator: dom.window.navigator,
    HTMLElement: dom.window.HTMLElement,
    HTMLInputElement: dom.window.HTMLInputElement,
    HTMLSelectElement: dom.window.HTMLSelectElement,
    Event: dom.window.Event,
    MouseEvent: dom.window.MouseEvent,
    IS_REACT_ACT_ENVIRONMENT: true,
  };
  const previous = new Map(
    Object.keys(globals).map((name) => [
      name,
      Object.getOwnPropertyDescriptor(globalThis, name),
    ]),
  );
  for (const [name, value] of Object.entries(globals)) {
    Object.defineProperty(globalThis, name, {
      configurable: true,
      writable: true,
      value,
    });
  }

  const { createRoot } = await import('react-dom/client');
  const root = createRoot(document.getElementById('root'));
  const flush = async () => {
    await act(async () => new Promise((resolve) => setTimeout(resolve, 0)));
  };
  const waitFor = async (assertion) => {
    let lastError;
    for (let attempt = 0; attempt < 40; attempt += 1) {
      try {
        await flush();
        return assertion();
      } catch (error) {
        lastError = error;
      }
    }
    throw lastError || new Error('等待个人模型界面状态更新超时');
  };
  const findButton = (label, scope = document) => {
    const button = [...scope.querySelectorAll('button')].find(
      (candidate) => candidate.textContent.trim() === label,
    );
    assert.ok(button, `未找到按钮：${label}`);
    return button;
  };
  const click = async (element) => {
    await act(async () => {
      element.dispatchEvent(
        new dom.window.MouseEvent('click', { bubbles: true, cancelable: true }),
      );
    });
  };
  const setValue = async (control, value) => {
    const prototype =
      control.tagName === 'SELECT' ?
        dom.window.HTMLSelectElement.prototype :
        dom.window.HTMLInputElement.prototype;
    Object.getOwnPropertyDescriptor(prototype, 'value').set.call(control, value);
    await act(async () => {
      control.dispatchEvent(new dom.window.Event('change', { bubbles: true }));
      control.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
    });
  };

  try {
    await act(async () => {
      root.render(React.createElement(PersonalModelSettings, { request }));
    });
    await waitFor(() =>
      assert.equal(document.body.textContent.includes('加载中'), false),
    );
    await run({ click, findButton, setValue, waitFor });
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
  }
}

test('新增弹窗的取消、关闭、厂商联动、测试和保存事件均可用', () => {
  const calls = [];
  const request = async (url, options = {}) => {
    calls.push({ url, options });
    if (url === '/agentic/model-configs' && !options.method) {
      return jsonResponse({ model_configs: [] });
    }
    if (url === '/agentic/model-configs/test') {
      return jsonResponse({ success: true, message: '连接正常' });
    }
    if (url === '/agentic/model-configs' && options.method === 'POST') {
      return jsonResponse({ ...profile, id: 'user:new-model' }, 201);
    }
    throw new Error(`unexpected request ${url}`);
  };

  return withMountedSettings(request, async ({ click, findButton, setValue, waitFor }) => {
    await click(findButton('＋ 新增个人模型'));
    await click(findButton('取消', document.querySelector('.ui-modal')));
    assert.equal(document.querySelector('.ui-modal'), null);

    await click(findButton('＋ 新增个人模型'));
    await click(document.querySelector('.ui-modal [aria-label="关闭"]'));
    assert.equal(document.querySelector('.ui-modal'), null);

    await click(findButton('＋ 新增个人模型'));
    const dialog = document.querySelector('.ui-modal');
    await setValue(dialog.querySelector('[aria-label="个人模型显示名称"]'), '新模型');
    await setValue(dialog.querySelector('[aria-label="个人模型厂商"]'), 'deepseek');
    assert.equal(
      dialog.querySelector('[aria-label="个人模型接口地址"]').value,
      'https://api.deepseek.com',
    );
    await setValue(dialog.querySelector('[aria-label="个人模型调用名称"]'), 'deepseek-chat');
    await setValue(dialog.querySelector('[aria-label="个人模型 API 密钥"]'), 'secret-value');

    await click(findButton('测试', dialog));
    await waitFor(() => assert.match(dialog.textContent, /连接正常/));
    await click(findButton('保存', dialog));
    await waitFor(() => assert.equal(document.querySelector('.ui-modal'), null));
    assert.match(document.querySelector('.mw-model-feedback').textContent, /已创建/);

    const writes = calls.filter(({ options }) => options.method === 'POST');
    assert.deepEqual(writes.map(({ url }) => url), [
      '/agentic/model-configs/test',
      '/agentic/model-configs',
    ]);
    const tested = JSON.parse(writes[0].options.body);
    const saved = JSON.parse(writes[1].options.body);
    assert.equal(tested.base_url, 'https://api.deepseek.com');
    assert.equal(tested.api_key, 'secret-value');
    assert.equal(saved.name, '新模型');
    assert.equal(saved.provider, 'deepseek');
  });
});

test('列表测试、编辑取消、启停并保存均调用正确接口', () => {
  const calls = [];
  const request = async (url, options = {}) => {
    calls.push({ url, options });
    if (url === '/agentic/model-configs' && !options.method) {
      return jsonResponse({ model_configs: [profile] });
    }
    if (url === '/agentic/model-configs/test') {
      return jsonResponse({ success: true, message: '已连通' });
    }
    if (url === '/agentic/model-configs/user%3Amodel%2Fa' && options.method === 'PATCH') {
      return jsonResponse({ ...profile, enabled: false });
    }
    throw new Error(`unexpected request ${url}`);
  };

  return withMountedSettings(request, async ({ click, findButton, waitFor }) => {
    const actions = document.querySelector('.mw-model-actions');
    await click(findButton('测试', actions));
    await waitFor(() => assert.match(document.body.textContent, /已连通/));

    await click(findButton('编辑', actions));
    const firstEditor = document.querySelector('.ui-modal');
    await click(findButton('测试', firstEditor));
    await waitFor(() => assert.match(firstEditor.textContent, /已连通/));
    await click(findButton('取消', document.querySelector('.ui-modal')));
    assert.equal(document.querySelector('.ui-modal'), null);

    await click(findButton('编辑', document.querySelector('.mw-model-actions')));
    const dialog = document.querySelector('.ui-modal');
    const enabled = dialog.querySelector('[aria-label="启用个人模型"]');
    assert.equal(enabled.checked, true);
    await click(enabled);
    assert.equal(enabled.checked, false);
    await click(findButton('保存', dialog));
    await waitFor(() => assert.equal(document.querySelector('.ui-modal'), null));

    const testCalls = calls.filter(({ url }) => url.endsWith('/test'));
    assert.equal(testCalls.length, 2);
    for (const testCall of testCalls) {
      assert.equal(JSON.parse(testCall.options.body).model_config_id, profile.id);
    }
    const patchCall = calls.find(({ options }) => options.method === 'PATCH');
    assert.equal(patchCall.url, '/agentic/model-configs/user%3Amodel%2Fa');
    const payload = JSON.parse(patchCall.options.body);
    assert.equal(payload.enabled, false);
    assert.equal(Object.hasOwn(payload, 'api_key'), false);
  });
});

test('删除取消不请求，确认删除接受真实 204 空响应并刷新列表', () => {
  const calls = [];
  let deleted = false;
  const request = async (url, options = {}) => {
    calls.push({ url, options });
    if (url === '/agentic/model-configs' && !options.method) {
      return jsonResponse({ model_configs: deleted ? [] : [profile] });
    }
    if (url === '/agentic/model-configs/user%3Amodel%2Fa' && options.method === 'DELETE') {
      deleted = true;
      return new Response(null, { status: 204 });
    }
    throw new Error(`unexpected request ${url}`);
  };

  return withMountedSettings(request, async ({ click, findButton, waitFor }) => {
    await click(findButton('删除', document.querySelector('.mw-model-actions')));
    const deleteDialog = document.querySelector('.ui-modal');
    assert.equal(deleteDialog.querySelector('h3').textContent, '删除个人模型');
    assert.match(deleteDialog.textContent, /请确认要删除以下个人模型/);
    assert.match(deleteDialog.querySelector('.mw-model-delete-target').textContent, /我的模型/);
    assert.match(deleteDialog.textContent, /删除后无法恢复/);
    await click(findButton('取消', document.querySelector('.ui-modal')));
    assert.equal(calls.some(({ options }) => options.method === 'DELETE'), false);

    await click(findButton('删除', document.querySelector('.mw-model-actions')));
    await click(findButton('确认删除', document.querySelector('.ui-modal')));
    await waitFor(() => assert.equal(document.querySelector('.ui-modal'), null));
    assert.equal(calls.filter(({ options }) => options.method === 'DELETE').length, 1);
    assert.match(document.querySelector('.mw-model-feedback').textContent, /已删除/);
    assert.match(document.body.textContent, /尚未配置个人模型/);
  });
});

test('删除失败显示后端错误且保留确认弹窗', () => {
  const request = async (url, options = {}) => {
    if (url === '/agentic/model-configs' && !options.method) {
      return jsonResponse({ model_configs: [profile] });
    }
    if (options.method === 'DELETE') {
      return jsonResponse(
        { error: { error_code: 'MODEL_IN_USE', detail: '模型正在使用中' } },
        409,
      );
    }
    throw new Error(`unexpected request ${url}`);
  };

  return withMountedSettings(request, async ({ click, findButton, waitFor }) => {
    await click(findButton('删除', document.querySelector('.mw-model-actions')));
    await click(findButton('确认删除', document.querySelector('.ui-modal')));
    await waitFor(() =>
      assert.match(
        document.querySelector('.ui-modal [role="alert"]').textContent,
        /模型正在使用中/,
      ),
    );
    assert.ok(document.querySelector('.ui-modal'));
  });
});
