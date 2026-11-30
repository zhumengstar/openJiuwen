import { test, expect, type Page, type TestInfo } from '@playwright/test';

type Diagnostics = {
  pageErrors: string[];
  consoleErrors: string[];
  httpErrors: Array<{ status: number; method: string; url: string }>;
};

const diagnostics = new WeakMap<Page, Diagnostics>();

async function openPanel(page: Page, title: string, ready: ReturnType<Page['getByPlaceholder']> | ReturnType<Page['getByTitle']>) {
  if (!(await ready.isVisible().catch(() => false))) {
    await page.getByTitle(title, { exact: true }).click();
  }
  await expect(ready).toBeVisible();
}

async function attachDiagnostics(page: Page, testInfo: TestInfo) {
  const current = diagnostics.get(page) ?? { pageErrors: [], consoleErrors: [], httpErrors: [] };
  await testInfo.attach('browser-diagnostics.json', {
    body: JSON.stringify(current, null, 2),
    contentType: 'application/json',
  });
  if (!page.isClosed()) {
    await testInfo.attach('final-page.png', {
      body: await page.screenshot({ fullPage: true }),
      contentType: 'image/png',
    });
  }
  expect.soft(current.pageErrors, 'uncaught browser page errors').toEqual([]);
  expect.soft(current.httpErrors, 'browser API errors').toEqual([]);
}

test.beforeEach(async ({ page }) => {
  const current: Diagnostics = { pageErrors: [], consoleErrors: [], httpErrors: [] };
  diagnostics.set(page, current);
  page.on('pageerror', (error) => current.pageErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') current.consoleErrors.push(message.text());
  });
  page.on('response', (response) => {
    if (response.status() >= 400) {
      current.httpErrors.push({
        status: response.status(),
        method: response.request().method(),
        url: response.url(),
      });
    }
  });
});

test.afterEach(async ({ page }, testInfo) => {
  await attachDiagnostics(page, testInfo);
});

test('A01 sessions history read-only open and refresh', async ({ page }) => {
  const ready = page.getByPlaceholder('搜索会话...');
  await page.goto('/');
  await openPanel(page, '会话历史', ready);
  await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
  await expect(page.locator('body')).not.toContainText('加载会话失败');
  await page.reload();
  await openPanel(page, '会话历史', ready);
  await expect(ready).toBeEditable();
  await expect(page.locator('body')).not.toContainText('加载会话失败');
});

test('A02 settings read-only open and refresh', async ({ page }) => {
  const ready = page.getByTitle('模型配置', { exact: true });
  await page.goto('/');
  await openPanel(page, '设置', ready);
  await expect(ready).toBeVisible();
  await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
  await expect.poll(() => page.locator('select').first().locator('option').count()).toBeGreaterThan(1);
  await page.reload();
  await openPanel(page, '设置', ready);
  await expect(ready).toBeVisible();
  await expect.poll(() => page.locator('select').first().locator('option').count()).toBeGreaterThan(1);
});

test('A03 worker-only marketplace read-only open and refresh when exposed', async ({ page }, testInfo) => {
  await page.goto('/');
  const trigger = page.getByTitle('资源市场', { exact: true });
  if ((await trigger.count()) === 0) {
    testInfo.annotations.push({
      type: 'coverage-limitation',
      description: '资源市场仅在 worker 模式显示；当前 remote 主界面未暴露该入口。',
    });
    test.skip(true, '资源市场为 workerOnly，当前 remote 主界面无入口');
  }
  const ready = page.getByPlaceholder('搜索技能...');
  await openPanel(page, '资源市场', ready);
  await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
  await page.reload();
  await openPanel(page, '资源市场', ready);
});
