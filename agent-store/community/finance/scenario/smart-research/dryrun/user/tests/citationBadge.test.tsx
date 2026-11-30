import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, fireEvent, waitFor, cleanup } from '@testing-library/react';
import React from 'react';
import CitationBadge from '@/components/trace/CitationBadge';

/**
 * CitationBadge 组件层测试（jsdom + @testing-library/react,真 DOM 挂载）。
 *
 * 补测 2026-09-23 溯源根治遗留未验②:antd Tooltip hover「溯源数据暂不可用」浏览器端渲染
 * (SSR 不渲染 hover,代码层已锁)——本测试在真 DOM 挂载下 fireEvent 驱动 hover,断言
 * 浮层文案真实出现在 document.body;并锁占位角标「点不开」交互契约:
 *   1. 占位角标(placeholder):hover → 浮层含来源名 + 「溯源数据暂不可用」;click 不触发 onOpen;
 *   2. 真角标:click 触发 onOpen(citeId);hover 浮层含来源标签;
 *   3. 视觉契约:cursor: default(占位不可点) vs pointer(真角标可点)。
 */
test.afterEach(() => cleanup());

test('占位角标 hover → 浮层出现「溯源数据暂不可用」;click 不触发 onOpen', async () => {
  let opened: string | null = null;
  render(<CitationBadge citeId="" placeholder label="示例平台A" onOpen={(c) => { opened = c; }} />);
  const btn = screen.getByRole('button') as HTMLButtonElement;

  // 视觉契约:占位不可点
  assert.equal(btn.style.cursor, 'default');
  // 无障碍标签保留来源名(非正文可见文字)
  assert.equal(btn.getAttribute('aria-label'), '溯源:示例平台A');

  // hover → antd Tooltip 浮层(渲染在 document.body portal),含来源名 + 「溯源数据暂不可用」
  fireEvent.mouseEnter(btn);
  await waitFor(() => {
    assert.ok(screen.queryByText('示例平台A'), '浮层应含来源名');
    assert.ok(screen.queryByText('溯源数据暂不可用'), '浮层应含提示文案');
  }, { timeout: 3000 });

  // 点击占位角标:onOpen 绝不触发(「点不开的溯源」)
  fireEvent.click(btn);
  assert.equal(opened, null, '占位角标点击不得触发 onOpen');
});

test('真角标 hover 浮层含来源标签;click 触发 onOpen(citeId)', async () => {
  const citeId = 'web:abc123';
  let opened: string | null = null;
  render(<CitationBadge citeId={citeId} label="示例平台A" onOpen={(c) => { opened = c; }} />);
  const btn = screen.getByRole('button') as HTMLButtonElement;

  // 真角标可点
  assert.equal(btn.style.cursor, 'pointer');
  assert.equal(btn.getAttribute('aria-label'), '溯源:网页');

  fireEvent.mouseEnter(btn);
  await waitFor(() => {
    // 真角标浮层形态: `{label} · {meta.label}溯源`(拼接文本,用正则匹配)
    assert.ok(screen.queryByText(/示例平台A · 网页溯源/), '浮层应含来源标签');
  }, { timeout: 3000 });

  fireEvent.click(btn);
  assert.equal(opened, citeId, '真角标点击应触发 onOpen(citeId)');
});

test('无合法 citeId 且非占位 → 不渲染任何节点(宁缺毋错标)', () => {
  const { container } = render(<CitationBadge citeId="not-a-cite-id" onOpen={() => {}} />);
  assert.equal(container.querySelector('button'), null, '非法 citeId 不得渲染角标');
});

/* ─── 2026-10-08 外链角标:注记自带 URL 但池未命中时降级——点击 window.open 原文,
 * 不走 onOpen 溯源卡;视觉同 web 角标(hover 提示「网页原文 · 点击打开」)。 ─── */

test('外链角标:click → window.open(原文,新窗口),不触发 onOpen', () => {
  let opened: string | null = null;
  const opens: string[][] = [];
  const origOpen = window.open;
  window.open = ((url: string, target?: string, features?: string) => {
    opens.push([url, target || '', features || '']);
    return null;
  }) as typeof window.open;
  try {
    render(<CitationBadge citeId="" href="https://news.example.com/a" label="示例财经媒体A" onOpen={(c) => { opened = c; }} />);
    fireEvent.click(screen.getByRole('button'));
    assert.equal(opens.length, 1, '应 window.open 一次');
    assert.equal(opens[0][0], 'https://news.example.com/a');
    assert.equal(opens[0][1], '_blank');
    assert.ok(opens[0][2].includes('noopener'), '须带 noopener: ' + opens[0][2]);
    assert.equal(opened, null, '外链角标不走溯源卡 onOpen');
  } finally {
    window.open = origOpen;
    cleanup();
  }
});

test('外链角标:hover 浮层含来源名与「网页原文 · 点击打开」', async () => {
  render(<CitationBadge citeId="" href="https://news.example.com/a" label="示例财经媒体A" />);
  fireEvent.mouseEnter(screen.getByRole('button'));
  await waitFor(() => assert.ok(screen.getByText('网页原文 · 点击打开'), 'hover 第二行提示在位'));
  assert.ok(screen.getByText('示例财经媒体A'), 'hover 第一行=来源名');
  cleanup();
});
