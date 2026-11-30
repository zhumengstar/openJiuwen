import { test, expect, type APIRequestContext, type Page, type TestInfo } from '@playwright/test';

type Diagnostics = {
  pageErrors: string[];
  consoleErrors: string[];
  httpErrors: Array<{ status: number; method: string; url: string }>;
};

const diagnostics = new WeakMap<Page, Diagnostics>();
const sessions = new Set<string>();
const skills = new Set<string>();
const cronJobs = new Set<string>();
const mcpServers = new Set<string>();

async function createSession(request: APIRequestContext, label: string): Promise<string> {
  const response = await request.post('/api/sessions', {
    data: { title: `business-matrix ${label}` },
  });
  expect(response.ok()).toBeTruthy();
  const session = await response.json();
  sessions.add(session.id);
  return session.id as string;
}

async function openPanel(page: Page, title: string, ready: ReturnType<Page['getByPlaceholder']> | ReturnType<Page['getByRole']>) {
  if (!(await ready.isVisible().catch(() => false))) {
    await page.getByTitle(title, { exact: true }).click();
  }
  await expect(ready).toBeVisible();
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
});

test.afterAll(async ({ request }) => {
  for (const id of sessions) await request.delete(`/api/sessions/${id}`);
  for (const id of skills) await request.delete(`/api/agent-skills/${id}`);
  for (const id of cronJobs) await request.delete(`/api/cron/jobs/${id}`);
  for (const id of mcpServers) await request.delete(`/api/mcp/${id}`);
});

test('F01 skill UI create/search/disable/refresh/enable/delete persists', async ({ page, request }) => {
  const sessionId = await createSession(request, 'skill-ui');
  const name = `bm_skill_${Date.now()}`;
  let skillId: string | undefined;
  await page.goto(`/#/sessions/${sessionId}`);
  await openPanel(page, '技能库', page.getByPlaceholder('搜索技能...'));

  await page.getByRole('button', { name: '创建技能', exact: true }).click();
  await page.getByLabel('技能名称 *').fill(name);
  await page.getByLabel('描述', { exact: true }).fill('Business matrix isolated lifecycle');
  await page.getByPlaceholder('定义技能的行为和指令...').fill('Reply exactly business_matrix_skill_ok without tools.');
  const createdResponse = page.waitForResponse((response) =>
    response.url().endsWith('/api/agent-skills') && response.request().method() === 'POST');
  await page.getByRole('button', { name: '创建', exact: true }).click();
  const created = await createdResponse;
  expect(created.status()).toBe(201);
  skillId = (await created.json()).id;
  skills.add(skillId);

  const heading = page.getByRole('heading', { name, exact: true });
  const card = heading.locator('xpath=../..');
  await expect(heading).toBeVisible();
  await page.getByPlaceholder('搜索技能...').fill(`${name}_no_match`);
  await expect(heading).toHaveCount(0);
  await page.getByPlaceholder('搜索技能...').fill(name);
  await expect(heading).toBeVisible();
  await expect(card.getByRole('button', { name: '执行', exact: true })).toBeEnabled();

  const disabledResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/agent-skills/${skillId}`) && response.request().method() === 'PUT');
  await card.getByRole('button', { name: '禁用', exact: true }).click();
  expect((await disabledResponse).ok()).toBeTruthy();
  await expect(card.getByText('已禁用', { exact: true })).toBeVisible();
  await expect(card.getByRole('button', { name: '执行', exact: true })).toBeDisabled();

  await page.reload();
  await openPanel(page, '技能库', page.getByPlaceholder('搜索技能...'));
  await page.getByPlaceholder('搜索技能...').fill(name);
  await expect(heading).toBeVisible();
  await expect(card.getByText('已禁用', { exact: true })).toBeVisible();
  await expect(card.getByRole('button', { name: '执行', exact: true })).toBeDisabled();

  const enabledResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/agent-skills/${skillId}`) && response.request().method() === 'PUT');
  await card.getByRole('button', { name: '启用', exact: true }).click();
  expect((await enabledResponse).ok()).toBeTruthy();
  await expect(card.getByRole('button', { name: '执行', exact: true })).toBeEnabled();

  const deletedResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/agent-skills/${skillId}`) && response.request().method() === 'DELETE');
  await card.getByRole('button', { name: '删除', exact: true }).click();
  await page.getByRole('button', { name: '确定', exact: true }).click();
  expect((await deletedResponse).ok()).toBeTruthy();
  await expect(heading).toHaveCount(0);
  expect((await request.get(`/api/agent-skills/${skillId}`)).status()).toBe(404);
  skills.delete(skillId);
  skillId = undefined;
});

test('F01 disabled skill direct run-skill API is rejected', async ({ request }, testInfo) => {
  test.setTimeout(150000);
  const sessionId = await createSession(request, 'disabled-skill-api');
  const created = await request.post('/api/agent-skills', {
    data: {
      name: `bm_disabled_${Date.now()}`,
      prompt: 'Reply exactly disabled_skill_should_not_run without tools.',
      isActive: false,
    },
  });
  expect(created.status()).toBe(201);
  const skill = await created.json();
  let taskId: string | undefined;
  try {
    const response = await request.post('/api/agents/run-skill', {
      data: { sessionId, skillId: skill.id, useAgentSkills: true, input: 'Execute the skill.' },
      timeout: 120000,
    });
    const body = await response.text();
    await testInfo.attach('disabled-skill-response.json', {
      body: JSON.stringify({ status: response.status(), body }, null, 2),
      contentType: 'application/json',
    });
    if (response.ok()) {
      try { taskId = JSON.parse(body).taskId; } catch { /* Response is retained as evidence. */ }
    }
    expect([400, 403, 409, 422], 'disabled skills must not reach remote execution').toContain(response.status());
  } finally {
    if (taskId) await request.post(`/api/agents/cancel/${taskId}`);
    await request.delete(`/api/agent-skills/${skill.id}`);
  }
});

test('F04 cron UI disabled create/toggle/edit/details/refresh/delete persists', async ({ page, request }) => {
  const name = `bm_cron_${Date.now()}`;
  const updatedName = `${name}_updated`;
  const message = 'business matrix initial disabled message';
  const updatedMessage = 'business matrix updated disabled message';
  let jobId: string | undefined;
  await page.goto('/');
  await openPanel(page, '定时任务', page.getByRole('button', { name: '新建', exact: true }));
  await page.getByRole('button', { name: '新建', exact: true }).click();
  await page.getByPlaceholder('例: 每日数据摘要').fill(name);
  await page.getByPlaceholder('Agent 将接收并执行的消息内容...').fill(message);
  await page.getByLabel('立即启用').uncheck();
  const createdResponse = page.waitForResponse((response) =>
    response.url().endsWith('/api/cron/jobs') && response.request().method() === 'POST');
  await page.getByRole('button', { name: '创建', exact: true }).click();
  const created = await createdResponse;
  expect(created.status()).toBe(201);
  jobId = (await created.json()).id;
  cronJobs.add(jobId);
  let card = page.getByText(name, { exact: true }).locator('xpath=../../..');
  await expect(card).toBeVisible();
  expect((await (await request.get(`/api/cron/jobs/${jobId}`)).json()).enabled).toBe(false);

  let toggleResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/cron/jobs/${jobId}`) && response.request().method() === 'PUT');
  await card.getByTitle('点击启用', { exact: true }).click();
  expect((await toggleResponse).ok()).toBeTruthy();
  await expect(card.getByTitle('点击禁用', { exact: true })).toBeVisible();
  toggleResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/cron/jobs/${jobId}`) && response.request().method() === 'PUT');
  await card.getByTitle('点击禁用', { exact: true }).click();
  expect((await toggleResponse).ok()).toBeTruthy();
  await expect(card.getByTitle('点击启用', { exact: true })).toBeVisible();

  await card.getByTitle('编辑', { exact: true }).click();
  await page.getByPlaceholder('例: 每日数据摘要').fill(updatedName);
  await page.getByPlaceholder('Agent 将接收并执行的消息内容...').fill(updatedMessage);
  const updatedResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/cron/jobs/${jobId}`) && response.request().method() === 'PUT');
  await page.getByRole('button', { name: '更新', exact: true }).click();
  expect((await updatedResponse).ok()).toBeTruthy();
  card = page.getByText(updatedName, { exact: true }).locator('xpath=../../..');
  await card.getByTitle('详情', { exact: true }).click();
  await expect(card.getByText(updatedMessage, { exact: true })).toBeVisible();

  await page.reload();
  await openPanel(page, '定时任务', page.getByRole('button', { name: '新建', exact: true }));
  card = page.getByText(updatedName, { exact: true }).locator('xpath=../../..');
  await expect(card).toBeVisible();
  await card.getByTitle('详情', { exact: true }).click();
  await expect(card.getByText(updatedMessage, { exact: true })).toBeVisible();

  const deletedResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/cron/jobs/${jobId}`) && response.request().method() === 'DELETE');
  await card.getByTitle('删除', { exact: true }).click();
  await page.getByRole('button', { name: '确定', exact: true }).click();
  expect((await deletedResponse).ok()).toBeTruthy();
  await expect(page.getByText(updatedName, { exact: true })).toHaveCount(0);
  expect((await request.get(`/api/cron/jobs/${jobId}`)).status()).toBe(404);
  cronJobs.delete(jobId);
  jobId = undefined;
});

test('F03 MCP UI SSE save/confirm/refresh/delete only proves configuration management', async ({ page, request }) => {
  const id = `bm_mcp_${Date.now()}`;
  const name = `Business Matrix MCP ${Date.now()}`;
  const url = 'http://127.0.0.1:9/business-matrix';
  await page.goto('/');
  await openPanel(page, 'MCP 服务', page.getByRole('button', { name: '添加', exact: true }));
  await page.getByRole('button', { name: '添加', exact: true }).click();
  await page.getByPlaceholder('unique-server-id').fill(id);
  await page.getByPlaceholder('My MCP Server').fill(name);
  await page.getByRole('button', { name: 'sse', exact: true }).click();
  await page.getByPlaceholder('http://localhost:3001/sse').fill(url);
  const createdResponse = page.waitForResponse((response) =>
    response.url().endsWith('/api/mcp') && response.request().method() === 'POST');
  await page.getByRole('button', { name: '添加', exact: true }).last().click();
  expect((await createdResponse).ok()).toBeTruthy();
  mcpServers.add(id);
  const card = page.getByText(name, { exact: true }).locator('xpath=../..');
  await expect(card).toBeVisible();
  const confirmResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/mcp/connect/${id}`) && response.request().method() === 'POST');
  await card.getByTitle('确认配置（下次任务生效）', { exact: true }).click();
  expect((await confirmResponse).ok()).toBeTruthy();
  await expect(card.getByText('已保存（未验证连接，下次任务生效）', { exact: true })).toBeVisible();

  await page.reload();
  await openPanel(page, 'MCP 服务', page.getByRole('button', { name: '添加', exact: true }));
  await expect(page.getByText(name, { exact: true })).toBeVisible();
  await expect(page.getByText(url, { exact: true })).toBeVisible();
  const deletedResponse = page.waitForResponse((response) =>
    response.url().includes(`/api/mcp/${id}`) && response.request().method() === 'DELETE');
  await card.getByTitle('删除', { exact: true }).click();
  expect((await deletedResponse).ok()).toBeTruthy();
  await expect(page.getByText(name, { exact: true })).toHaveCount(0);
  const servers = await (await request.get('/api/mcp')).json();
  expect(servers.some((server: { id: string }) => server.id === id)).toBe(false);
  mcpServers.delete(id);
});

test('F05 plugin management page opens read-only without application errors', async ({ page }) => {
  await page.goto('/');
  const heading = page.getByRole('heading', { name: '插件管理', exact: true });
  await openPanel(page, '插件管理', heading);
  await expect(page.getByRole('button', { name: '扫描插件', exact: true })).toBeVisible();
  await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
  await page.reload();
  await openPanel(page, '插件管理', heading);
  await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
});
