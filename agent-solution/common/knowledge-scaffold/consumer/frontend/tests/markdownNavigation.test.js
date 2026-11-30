// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { Buffer } from 'node:buffer';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
import { JSDOM } from 'jsdom';
import { transformWithEsbuild } from 'vite';
import { act, createElement } from 'react';
import { createRoot } from 'react-dom/client';

const require = createRequire(import.meta.url);
const source = readFileSync(new URL('../src/shared/ui/Markdown.jsx', import.meta.url), 'utf8');
const { code } = await transformWithEsbuild(source, 'Markdown.jsx', { jsx: 'automatic' });
const moduleSource = code.replace(/from "(?<dependency>[^"]+)"/g,
  (_, name) => `from "${pathToFileURL(require.resolve(name)).href}"`);
const compiledUrl = `data:text/javascript;base64,${Buffer.from(moduleSource).toString('base64')}`;
const { default: Markdown } = await import(compiledUrl);

test('package links use in-app actions while external and ordinary chat links remain anchors', async () => {
  const dom = new JSDOM('<div id="root"></div>');
  const previous = {
    window: globalThis.window, document: globalThis.document,
    act: globalThis.IS_REACT_ACT_ENVIRONMENT,
  };
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  const root = createRoot(dom.window.document.getElementById('root'));
  const markdown = '[Package](../operations/example.md) [External](https://example.com)';
  const visited = [];
  try {
    await act(() => root.render(createElement(Markdown, {
      onInternalLink: (href) => visited.push(href),
    }, markdown)));
    const internal = dom.window.document.querySelector('button');
    assert.equal(internal.textContent, 'Package');
    assert.equal(internal.type, 'button');
    assert.equal(internal.hasAttribute('href'), false);
    await act(() => internal.click());
    assert.deepEqual(visited, ['../operations/example.md']);
    const external = dom.window.document.querySelector('a');
    assert.equal(external.href, 'https://example.com/');
    assert.equal(external.target, '_blank');
    assert.equal(external.rel, 'noopener noreferrer');

    await act(() => root.render(createElement(Markdown, null, markdown)));
    assert.equal(dom.window.document.querySelector('button'), null);
    assert.equal(dom.window.document.querySelectorAll('a').length, 2);
  } finally {
    await act(() => root.unmount());
    globalThis.window = previous.window;
    globalThis.document = previous.document;
    globalThis.IS_REACT_ACT_ENVIRONMENT = previous.act;
    dom.window.close();
  }
});
