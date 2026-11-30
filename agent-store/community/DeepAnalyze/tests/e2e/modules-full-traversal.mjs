// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Full module Playwright traversal v2 — click tabs by text, wait for re-render.
import { chromium } from 'playwright';
import { mkdirSync } from 'fs';

const DA = 'http://localhost:21000';
const OUT = '/leotcw/DA/screenshots/e2e';
mkdirSync(OUT, { recursive: true });
const wait = (ms) => new Promise(r => setTimeout(r, ms));

const TABS = [
  { id: 'main', label: '主模型' },
  { id: 'sub', label: '辅助模型' },
  { id: 'embedding', label: '嵌入模型' },
  { id: 'vlm', label: '图像理解' },
  { id: 'video_understand', label: '视频理解' },
  { id: 'audio_transcribe', label: 'ASR' },
  { id: 'enhanced', label: '生成模型' },
  { id: 'mineru', label: 'MinerU' },
];

(async () => {
  const browser = await chromium.launch({
    headless: true,
    executablePath: '/root/.cache/ms-playwright/chromium_headless_shell-1208/chrome-headless-shell-linux64/chrome-headless-shell',
    args: ['--no-sandbox', '--disable-setuid-sandbox', '--disable-dev-shm-usage'],
  });
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  page.setDefaultTimeout(15000);

  const errors = [];
  page.on('console', (m) => { if (m.type() === 'error') errors.push(m.text()); });
  page.on('pageerror', (e) => errors.push(`PAGEERROR: ${e.message}`));

  console.log('--- goto chat ---');
  await page.goto(`${DA}/#/chat`, { waitUntil: 'domcontentloaded' });
  await wait(3000);

  console.log('--- open settings ---');
  await page.click('button[title="设置"]');
  await wait(3000);
  await page.screenshot({ path: `${OUT}/modules-v2-01-settings-default.png` });

  // Click each module tab by text and capture
  for (const tab of TABS) {
    console.log(`click tab: ${tab.label}`);
    try {
      await page.click(`button:has-text("${tab.label}")`, { timeout: 5000 });
    } catch (e) {
      console.log(`  click failed: ${e.message.substring(0, 100)}`);
      // Try via evaluate as fallback
      await page.evaluate((label) => {
        const btns = Array.from(document.querySelectorAll('button'));
        const b = btns.find(b => b.textContent?.trim() === label && b.offsetParent !== null);
        if (b) b.click();
      }, tab.label);
    }
    await wait(2500);
    await page.screenshot({ path: `${OUT}/modules-v2-02-tab-${tab.id}.png` });
  }

  // API ground truth
  console.log('\n--- API ground truth ---');
  const health = await fetch(`${DA}/api/health`).then(r => r.json());
  for (const [k, v] of Object.entries(health.modules)) {
    console.log(`  ${k}: status=${v.status} mode=${v.mode}`);
  }

  console.log('\n--- console errors ---');
  errors.slice(0, 10).forEach(e => console.log('  ', e));

  await browser.close();
  console.log('\nDone.');
})();
