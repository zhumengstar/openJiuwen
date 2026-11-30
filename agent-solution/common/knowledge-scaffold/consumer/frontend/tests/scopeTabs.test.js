// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { Buffer } from 'node:buffer';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
import { JSDOM } from 'jsdom';
import { transformWithEsbuild } from 'vite';
import { act, createElement, useState } from 'react';
import { createRoot } from 'react-dom/client';

const require = createRequire(import.meta.url);
const source = readFileSync(new URL('../src/shared/ui/primitives.jsx', import.meta.url), 'utf8');
const { code } = await transformWithEsbuild(source, 'primitives.jsx', { jsx: 'automatic' });
const moduleSource = code.replace(/from "(?<dependency>react(?:\/jsx-runtime)?)"/g,
  (_, name) => `from "${pathToFileURL(require.resolve(name)).href}"`);
const compiledUrl = `data:text/javascript;base64,${Buffer.from(moduleSource).toString('base64')}`;
const { ScopeTabs, ScopeTabPanels } = await import(compiledUrl);

test('tabs support keyboard activation, wraparound and associated panels', async () => {
  const dom = new JSDOM('<div id="root"></div>');
  const previous = {
    window: globalThis.window, document: globalThis.document,
    act: globalThis.IS_REACT_ACT_ENVIRONMENT
  };
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  const items = ['one', 'two', 'three'].map((id) => ({ id, label: id }));
  function Example() {
    const [value, setValue] = useState('one');
    return createElement('div', null,
      createElement(ScopeTabs, { items, value, onChange: setValue, idPrefix: 'test' }),
      createElement(ScopeTabPanels, { items, value, idPrefix: 'test' }, `Body ${value}`));
  }
  const root = createRoot(dom.window.document.getElementById('root'));
  try {
    await act(() => root.render(createElement(Example)));
    const tabs = [...dom.window.document.querySelectorAll('[role="tab"]')];
    tabs[0].focus();
    for (const [key, expected] of [['ArrowRight', 1], ['End', 2], ['ArrowRight', 0],
      ['ArrowLeft', 2], ['Home', 0]]) {
      await act(() => dom.window.document.activeElement.dispatchEvent(
        new dom.window.KeyboardEvent('keydown', { key, bubbles: true })));
      assert.equal(dom.window.document.activeElement, tabs[expected]);
      assert.deepEqual(tabs.map((tab) => tab.tabIndex), tabs.map((_, index) => index === expected ? 0 : -1));
      for (const [index, tab] of tabs.entries()) {
        const panel = dom.window.document.getElementById(tab.getAttribute('aria-controls'));
        assert.equal(panel.getAttribute('aria-labelledby'), tab.id);
        assert.equal(panel.hidden, index !== expected);
      }
    }
  } finally {
    await act(() => root.unmount());
    globalThis.window = previous.window;
    globalThis.document = previous.document;
    globalThis.IS_REACT_ACT_ENVIRONMENT = previous.act;
    dom.window.close();
  }
});
