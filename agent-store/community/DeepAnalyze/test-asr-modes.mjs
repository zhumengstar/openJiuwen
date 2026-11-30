// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// ASR 3-mode (cpu/gpu/remote) integration test
import { chromium } from 'playwright';
import { existsSync, readFileSync, mkdirSync } from 'fs';

const DA = 'http://localhost:21000';
const OUT = '/leotcw/DA/screenshots/e2e';
mkdirSync(OUT, { recursive: true });
const wait = (ms) => new Promise(r => setTimeout(r, ms));

async function setModuleConfig(moduleId, patch) {
  const r = await fetch(`${DA}/api/modules/${moduleId}/config`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(patch),
  });
  return r.json();
}

async function startModule(moduleId) {
  const r = await fetch(`${DA}/api/modules/${moduleId}/start`, { method: 'POST' });
  return r.json();
}

async function stopModule(moduleId) {
  const r = await fetch(`${DA}/api/modules/${moduleId}/stop`, { method: 'POST' });
  return r.json();
}

async function getHealth() {
  const r = await fetch(`${DA}/api/health`);
  const d = await r.json();
  return d.modules.asr;
}

(async () => {
  const browser = await chromium.launch({
    headless: true,
    executablePath: '/root/.cache/ms-playwright/chromium_headless_shell-1208/chrome-headless-shell-linux64/chrome-headless-shell',
    args: ['--no-sandbox', '--disable-setuid-sandbox', '--disable-dev-shm-usage'],
  });
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  page.setDefaultTimeout(15000);

  await page.goto(`${DA}/#/chat`, { waitUntil: 'domcontentloaded' });
  await wait(3000);
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('button[title]')).find(b => b.getAttribute('title') === '设置');
    if (b) b.click();
  });
  await wait(3000);
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('button, [role="tab"]')).find(b => /ASR|语音/i.test(b.textContent || '') && b.offsetParent !== null);
    if (b) b.click();
  });
  await wait(2000);
  await page.screenshot({ path: `${OUT}/asr-mode-local.png` });
  console.log('captured: asr-mode-local.png');

  // Switch to remote mode UI
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('button')).find(b => /远端|Remote/i.test(b.textContent || '') && b.offsetParent !== null);
    if (b) b.click();
  });
  await wait(3000);
  await page.screenshot({ path: `${OUT}/asr-mode-remote.png` });
  console.log('captured: asr-mode-remote.png');

  // === CPU mode test ===
  console.log('\n=== CPU mode test ===');
  await stopModule('asr');
  await wait(2000);
  await setModuleConfig('asr', { mode: 'local', gpuRequired: false });
  const cpuStart = await startModule('asr');
  console.log(`  CPU start: ${JSON.stringify(cpuStart)}`);
  await wait(5000);
  const cpuHealth = await getHealth();
  console.log(`  CPU asr state: ${JSON.stringify(cpuHealth)}`);

  // === GPU mode test ===
  console.log('\n=== GPU mode test ===');
  await stopModule('asr');
  await wait(2000);
  await setModuleConfig('asr', { mode: 'local', gpuRequired: true });
  const gpuStart = await startModule('asr');
  console.log(`  GPU start: ${JSON.stringify(gpuStart)}`);
  await wait(5000);
  const gpuHealth = await getHealth();
  console.log(`  GPU asr state: ${JSON.stringify(gpuHealth)}`);

  // === Remote mode test (no actual remote, just verify config + state) ===
  console.log('\n=== Remote mode test ===');
  await setModuleConfig('asr', {
    mode: 'remote',
    remoteEndpoint: 'http://localhost:8602/v1',
    remoteApiKey: 'sk-placeholder',
    remoteProtocol: 'openai',
  });
  await wait(2000);
  const remoteHealth = await getHealth();
  console.log(`  Remote asr state: ${JSON.stringify(remoteHealth)}`);

  // === Transcribe test (if audio exists) ===
  if (existsSync('/tmp/test-chinese.wav')) {
    console.log('\n=== Transcribe test (CPU mode) ===');
    await setModuleConfig('asr', { mode: 'local', gpuRequired: false });
    await wait(1000);
    const audioBuf = readFileSync('/tmp/test-chinese.wav');
    const blob = new Blob([audioBuf], { type: 'audio/wav' });
    const form = new FormData();
    form.append('file', blob, 'test.wav');
    try {
      const r = await fetch(`${DA}/api/agents/transcribe`, { method: 'POST', body: form });
      const result = await r.json();
      console.log(`  transcribe status: ${r.status}`);
      console.log(`  transcribe result: ${JSON.stringify(result).substring(0, 200)}`);
    } catch (e) {
      console.log(`  transcribe error: ${e.message}`);
    }
  }

  // Restore GPU mode for production
  console.log('\n=== Restore GPU mode ===');
  await setModuleConfig('asr', { mode: 'local', gpuRequired: true });
  await startModule('asr');
  await wait(3000);
  const finalHealth = await getHealth();
  console.log(`  Final asr state: ${JSON.stringify(finalHealth)}`);

  await browser.close();
  console.log('\nDone.');
})();
