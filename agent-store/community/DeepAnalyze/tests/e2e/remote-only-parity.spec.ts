import { test, expect, type APIRequestContext } from '@playwright/test';

const sessions: string[] = [];
async function createSession(request: APIRequestContext, suffix: string) {
  const response = await request.post('/api/sessions', { data: { title: `synthetic remote parity ${suffix}` } });
  expect(response.ok()).toBeTruthy();
  const session = await response.json();
  sessions.push(session.id);
  return session.id as string;
}
test.afterAll(async ({ request }) => {
  for (const id of sessions) await request.delete(`/api/sessions/${id}`);
});

test('browser chat streams, persists and survives refresh', async ({ page, request }) => {
  const id = await createSession(request, 'browser');
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.goto(`/#/sessions/${id}`);
  const input = page.locator('textarea').first();
  await expect(input).toBeVisible();
  await input.fill('Reply exactly parity_browser_ok and do not use tools.');
  const response = page.waitForResponse(r => r.url().endsWith('/api/agents/run-stream') && r.status() === 200);
  await input.press('Enter');
  const body = await (await response).text();
  expect(body).toContain('parity_browser_ok');
  expect(body).toContain('completed');
  await expect(page.locator('main')).toContainText('parity_browser_ok');
  await page.reload();
  await expect(page.locator('main')).toContainText('parity_browser_ok');
  expect(errors).toEqual([]);
});

test('remote tools, task status and completed replay agree', async ({ request }) => {
  const id = await createSession(request, 'replay');
  const tools = await request.get('/api/agents/tools');
  expect(tools.ok()).toBeTruthy();
  expect((await tools.json()).tools.length).toBeGreaterThan(0);
  const response = await request.post('/api/agents/run-stream', {data:{sessionId:id,input:'Reply exactly parity_replay_ok and do not use tools.'},timeout:120000});
  expect(response.ok()).toBeTruthy();
  const text = await response.text();
  const ids = [...text.matchAll(/^id: (.+)$/gm)].map(m=>m[1].trim());
  expect(ids.length).toBeGreaterThan(0);
  const data = text.split(/\r?\n\r?\n/).map(frame=>{
    const line=frame.split(/\r?\n/).find(x=>x.startsWith('data:'));
    try{return line?JSON.parse(line.slice(5)):null;}catch{return null;}
  }).filter(Boolean);
  const taskId=data.find(x=>x.taskId)?.taskId;
  expect(taskId).toBeTruthy();
  const status = await request.get(`/api/agents/task/${taskId}`);
  expect(status.ok()).toBeTruthy();
  expect((await status.json()).status).toBe('completed');
  const replay=await request.get(`/api/agents/stream/${taskId}`,{timeout:20000});
  expect(replay.ok()).toBeTruthy();
  expect(await replay.text()).toContain('parity_replay_ok');
  const incremental=await request.get(`/api/agents/stream/${taskId}`,{headers:{'Last-Event-ID':ids.at(-1)!},timeout:20000});
  expect(incremental.ok()).toBeTruthy();
  expect(await incremental.text()).not.toContain('event: start\n');
});

test('browser can answer an interactive remote task', async ({ page, request }) => {
  const id = await createSession(request, 'question');
  await page.goto(`/#/sessions/${id}`);
  const input = page.locator('textarea').first();
  await expect(input).toBeVisible();
  await input.fill('You must call ask_user now with the question "Select synthetic option A or B" and options "A" and "B". Wait for my answer. After I answer, reply exactly parity_answer_ok.');
  await input.press('Enter');
  await expect(page.getByText('Select synthetic option A or B', { exact: false }).first()).toBeVisible({ timeout: 90000 });
  const answer=page.getByRole('button',{name:'A',exact:true}).first();
  await expect(answer).toBeVisible();
  await answer.click();
  await page.getByRole('button', {name:'Send',exact:true}).click();
  await expect(page.locator('main')).toContainText('parity_answer_ok',{timeout:90000});
  await page.reload();
  await expect(page.locator('main')).toContainText('parity_answer_ok');
});

test('browser navigation and retained management APIs remain available', async ({ page, request }) => {
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  for(const path of ['/api/settings/agent','/api/settings/evolution','/api/settings/hooks','/api/mcp/status','/api/knowledge/kbs','/api/sessions','/api/health']) {
    const response=await request.get(path);
    expect(response.ok(),path).toBeTruthy();
  }
  for(const route of ['/#/chat','/#/knowledge','/#/reports','/#/tasks']) {
    await page.goto(route);
    await expect(page.locator('main')).toBeVisible();
    await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
  }
  const response=await request.get('/api/agents/stream/synthetic_nonexistent_task');
  expect(response.status()).toBe(404);
  for (const title of ['设置', 'MCP 服务', '插件管理', '技能库', '定时任务', '会话历史']) {
    await page.goto('/');
    await page.getByTitle(title, { exact: true }).click();
    await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
    await page.keyboard.press('Escape');
  }
  expect(errors).toEqual([]);
});

test('nonstream interactive task can be cancelled by its TS identity', async ({ request }) => {
  const id=await createSession(request,'cancel');
  const response=await request.post('/api/agents/run',{data:{sessionId:id,input:'Call ask_user to ask "Select cancellation option A or B" with options A and B. Wait for my answer.'},timeout:90000});
  expect(response.ok()).toBeTruthy();
  const task=await response.json();
  expect(task.status).toBe('awaiting_answer');
  const cancelled=await request.post(`/api/agents/cancel/${task.taskId}`);
  expect(cancelled.ok()).toBeTruthy();
  expect((await (await request.get(`/api/agents/task/${task.taskId}`)).json()).status).toBe('cancelled');
});
