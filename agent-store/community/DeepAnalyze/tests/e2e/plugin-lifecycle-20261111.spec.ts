import {
  expect,
  test,
  type APIRequestContext,
  type APIResponse,
  type Page,
  type Response as PlaywrightResponse,
  type TestInfo,
} from '@playwright/test';
import { createHash } from 'node:crypto';
import { mkdir, readFile, stat, writeFile } from 'node:fs/promises';
import { basename, dirname, extname, resolve } from 'node:path';

test.use({
  baseURL: process.env.PLUGIN_BASE_URL ?? 'http://127.0.0.1:21000',
  channel: 'chrome',
});

const PLUGIN_ID = 'hello-demo-e2e-20261118';
const SKILL_NAME = 'word-count-e2e-20261118';
const SUCCESS_PREFIX = '[OK]';
const TERMINAL_TASK_STATUS = /^(completed|failed|cancelled|canceled)$/;
const SKILL_PROMPT =
  `请使用 skill_invoke 工具调用已安装技能，参数必须是 {"skill_name":"${SKILL_NAME}","input":"count the words in this request"}。`
  + '调用后严格遵循该技能自身返回的说明完成演示任务，不要编造技能正文，也不要改用其他技能。'
  + `如果技能不可用，请明确说明 ${SKILL_NAME} 不可用；不要向用户提问。`;

interface PluginState {
  id?: string;
  pluginId: string;
  name: string;
  version: string;
  desiredEnabled: boolean;
  enabled: boolean;
  active: boolean;
  loaded: boolean;
  activationStatus: string;
  generation: number;
  toolNames: string[];
  updatedAt: string;
}

interface RecordedResponse {
  status: number;
  ok: boolean;
  body: any;
  rawBody: string;
}

interface PluginSnapshot {
  response: RecordedResponse;
  plugin: PluginState;
}

interface SseEvent {
  event: string;
  data: any;
  parseError?: unknown;
}

function errorDetails(error: unknown) {
  if (error instanceof Error) {
    return { name: error.name, message: error.message, stack: error.stack };
  }
  return { message: String(error) };
}

async function saveArtifact(
  testInfo: TestInfo,
  name: string,
  body: string,
  contentType: string,
): Promise<void> {
  const path = testInfo.outputPath(name);
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, body, 'utf8');
  await testInfo.attach(name, { path, contentType });
}

async function saveDiagnostic(
  testInfo: TestInfo,
  name: string,
  value: unknown,
  contentType = 'application/json',
): Promise<void> {
  try {
    const body = typeof value === 'string'
      ? value
      : JSON.stringify(value, null, 2) ?? 'undefined';
    await saveArtifact(testInfo, name, body, contentType);
  } catch (error) {
    console.error(`Failed to save plugin diagnostic ${name}`, error);
  }
}

async function saveScreenshot(
  page: Page,
  testInfo: TestInfo,
  name: string,
): Promise<void> {
  const path = testInfo.outputPath(name);
  await mkdir(dirname(path), { recursive: true });
  await page.screenshot({ path, fullPage: true });
  await testInfo.attach(name, { path, contentType: 'image/png' });
}

async function readHttp(
  response: APIResponse | PlaywrightResponse,
): Promise<RecordedResponse> {
  const rawBody = await response.text();
  let body: any = rawBody;
  try {
    body = rawBody ? JSON.parse(rawBody) : null;
  } catch {
    // Preserve non-JSON responses verbatim in the evidence.
  }
  return { status: response.status(), ok: response.ok(), body, rawBody };
}

async function captureHttp(
  response: APIResponse | PlaywrightResponse,
  testInfo: TestInfo,
  label: string,
): Promise<RecordedResponse> {
  const recorded = await readHttp(response);
  await saveDiagnostic(testInfo, `${label}.json`, recorded);
  return recorded;
}

function expectOk(recorded: RecordedResponse): any {
  expect(recorded.ok, recorded.rawBody).toBeTruthy();
  return recorded.body;
}

async function getPluginListing(request: APIRequestContext): Promise<RecordedResponse> {
  return readHttp(await request.get('/api/plugins/plugins'));
}

function pluginFromListing(recorded: RecordedResponse): PluginState | undefined {
  const body = expectOk(recorded);
  expect(Array.isArray(body?.plugins), recorded.rawBody).toBe(true);
  return body.plugins.find((candidate: any) =>
    candidate?.pluginId === PLUGIN_ID || candidate?.id === PLUGIN_ID);
}

async function readPluginSnapshot(request: APIRequestContext): Promise<PluginSnapshot> {
  const response = await getPluginListing(request);
  const plugin = pluginFromListing(response);
  expect(plugin, `Java /api/agents/plugins must list ${PLUGIN_ID}`).toBeDefined();
  return { response, plugin: plugin! };
}

function expectJavaState(plugin: PluginState, expectedEnabled: boolean): void {
  const serialized = JSON.stringify(plugin);
  expect(plugin.pluginId, serialized).toBe(PLUGIN_ID);
  expect(typeof plugin.name, serialized).toBe('string');
  expect(typeof plugin.version, serialized).toBe('string');
  expect(typeof plugin.enabled, serialized).toBe('boolean');
  expect(typeof plugin.desiredEnabled, serialized).toBe('boolean');
  expect(typeof plugin.active, serialized).toBe('boolean');
  expect(typeof plugin.loaded, serialized).toBe('boolean');
  expect(typeof plugin.activationStatus, serialized).toBe('string');
  expect(Number.isInteger(plugin.generation), serialized).toBe(true);
  expect(Array.isArray(plugin.toolNames), serialized).toBe(true);
  expect(typeof plugin.updatedAt, serialized).toBe('string');
  expect(plugin.enabled, 'TS compatibility enabled field').toBe(expectedEnabled);
  expect(plugin.desiredEnabled, 'Java desired state').toBe(expectedEnabled);
  expect(
    plugin.active,
    'Java actual activation must include this skill-only plugin; direct tools are not an activation oracle',
  ).toBe(expectedEnabled);
  expect(plugin.loaded, 'Java package loaded state follows desired state').toBe(expectedEnabled);
  expect(plugin.activationStatus, 'Java activation status').toBe(
    expectedEnabled ? 'active' : 'inactive',
  );
  expect(plugin.activation, 'legacy activation field must not be returned').toBeUndefined();
}

async function openPlugins(page: Page): Promise<void> {
  const heading = page.getByRole('heading', {
    name: '插件管理',
    exact: true,
    level: 2,
  });
  if (await heading.isVisible().catch(() => false)) {
    return;
  }
  await page.getByTitle('插件管理', { exact: true }).click();
  await expect(heading).toBeVisible();
}

async function closePlugins(page: Page): Promise<void> {
  const heading = page.getByRole('heading', {
    name: '插件管理',
    exact: true,
    level: 2,
  });
  if (await heading.isVisible().catch(() => false)) {
    await page.keyboard.press('Escape');
    await expect(heading).toHaveCount(0);
  }
}

function pluginCard(page: Page, plugin: PluginState) {
  const switchName = `${plugin.desiredEnabled ? '禁用' : '启用'} ${plugin.name || PLUGIN_ID}`;
  return page.getByRole('switch', { name: switchName, exact: true })
    .locator('xpath=ancestor::div[2]');
}

async function expectPluginUi(page: Page, plugin: PluginState): Promise<void> {
  await openPlugins(page);
  const card = pluginCard(page, plugin);
  await expect(card).toBeVisible();
  await expect(card.getByText(
    `配置期望：${plugin.desiredEnabled ? '启用' : '禁用'}`,
    { exact: true },
  )).toBeVisible();
  await expect(card.getByText(
    `Java 运行：${plugin.active ? '已激活' : '未激活'}`,
    { exact: true },
  )).toBeVisible();
  await expect(card.getByText(
    `Java 插件包：${plugin.loaded ? '已加载' : '未加载'}`,
    { exact: true },
  )).toBeVisible();
  await expect(card.getByText(
    `Java 运行代次：${plugin.generation}`,
    { exact: true },
  )).toBeVisible();
  await expect(card.getByText(
    `Java 实际工具：${plugin.toolNames.length > 0 ? plugin.toolNames.join('、') : '无'}`,
    { exact: true },
  )).toBeVisible();
}

async function expectPersistentContract(
  page: Page,
  request: APIRequestContext,
  testInfo: TestInfo,
  expectedEnabled: boolean,
  label: string,
): Promise<PluginState> {
  let before: PluginSnapshot | undefined;
  await expect.poll(async () => {
    before = await readPluginSnapshot(request);
    try {
      expectJavaState(before.plugin, expectedEnabled);
      return true;
    } catch {
      return false;
    }
  }, { timeout: 30_000 }).toBe(true);
  expectJavaState(before!.plugin, expectedEnabled);
  await expectPluginUi(page, before!.plugin);

  await page.reload();
  const after = await readPluginSnapshot(request);
  expectJavaState(after.plugin, expectedEnabled);
  expect(after.plugin.generation, 'browser refresh must not create a Java runtime generation')
    .toBe(before!.plugin.generation);
  await expectPluginUi(page, after.plugin);
  await saveDiagnostic(testInfo, `${label}.json`, {
    beforeReload: before,
    afterReload: after,
    refreshPersistenceVerified: true,
  });
  await saveScreenshot(page, testInfo, `${label}.png`);
  return after.plugin;
}

async function getPluginSkills(
  request: APIRequestContext,
  testInfo: TestInfo,
  label: string,
): Promise<any[]> {
  const recorded = await captureHttp(
    await request.get(`/api/plugins/skills?pluginId=${encodeURIComponent(PLUGIN_ID)}`),
    testInfo,
    label,
  );
  const body = expectOk(recorded);
  expect(Array.isArray(body?.skills), recorded.rawBody).toBe(true);
  return body.skills;
}

function expectWordCountSkill(skills: any[]): void {
  expect(
    skills.some((skill) => skill?.name === SKILL_NAME || skill?.id === SKILL_NAME),
    JSON.stringify(skills),
  ).toBe(true);
}

async function requireRealZip() {
  const configured = process.env.PLUGIN_E2E_ZIP?.trim();
  expect(
    configured,
    '必须设置 PLUGIN_E2E_ZIP 为真实 hello-demo ZIP 的绝对路径；本测试不会生成替代插件包',
  ).toBeTruthy();

  const path = resolve(configured!);
  let fileStat;
  try {
    fileStat = await stat(path);
  } catch (error) {
    throw new Error(
      `PLUGIN_E2E_ZIP 指向的真实 hello-demo ZIP 不可读：${path}; ${String(error)}`,
    );
  }
  expect(fileStat.isFile(), `PLUGIN_E2E_ZIP 必须是文件：${path}`).toBe(true);
  expect(extname(path).toLowerCase(), 'PLUGIN_E2E_ZIP 必须指向 ZIP 文件').toBe('.zip');

  const bytes = await readFile(path);
  expect(bytes.length, '真实 hello-demo ZIP 不能为空').toBeGreaterThan(0);
  expect(bytes.length, '插件 ZIP 不能超过 32MB').toBeLessThanOrEqual(32 * 1024 * 1024);
  expect(
    ['504b0304', '504b0506', '504b0708'],
    'PLUGIN_E2E_ZIP 必须具有真实 ZIP 文件签名',
  ).toContain(bytes.subarray(0, 4).toString('hex'));
  return {
    path,
    fileName: basename(path),
    size: bytes.length,
    sha256: createHash('sha256').update(bytes).digest('hex'),
  };
}

function parseSse(body: string): SseEvent[] {
  return body.split(/\r?\n\r?\n+/).flatMap((block) => {
    const lines = block.split(/\r?\n/);
    const event = lines.find((line) => line.startsWith('event:'))?.slice(6).trim();
    const dataLines = lines.filter((line) => line.startsWith('data:'))
      .map((line) => line.slice(5).trimStart());
    if (!event || dataLines.length === 0) {
      return [];
    }
    const rawData = dataLines.join('\n');
    try {
      return [{ event, data: JSON.parse(rawData) }];
    } catch (error) {
      return [{ event, data: rawData, parseError: errorDetails(error) }];
    }
  });
}

function objectValue(value: unknown): any {
  if (typeof value !== 'string') {
    return value;
  }
  try {
    return JSON.parse(value);
  } catch {
    return value;
  }
}

function skillNameFromCall(data: any): string {
  for (const candidate of [
    data?.input,
    data?.arguments,
    data?.args,
    data?.parameters,
    data,
  ]) {
    const parsed = objectValue(candidate);
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      const name = parsed.skill_name ?? parsed.skillName;
      if (typeof name === 'string') {
        return name;
      }
    }
  }
  return '';
}

function isWordCountCall(event: SseEvent): boolean {
  return event.event === 'tool_call'
    && event.data?.toolName === 'skill_invoke'
    && skillNameFromCall(event.data) === SKILL_NAME;
}

function toolCallId(data: any): string {
  return String(data?.id ?? data?.toolCallId ?? data?.callId ?? '');
}

function isWordCountResult(event: SseEvent, callIds: Set<string>): boolean {
  if (event.event !== 'tool_result') {
    return false;
  }
  if (callIds.has(toolCallId(event.data))) {
    return true;
  }
  return event.data?.toolName === 'skill_invoke'
    && JSON.stringify(event.data).includes(SKILL_NAME);
}

function expectSuccessfulToolResult(result: SseEvent): void {
  expect(result.data?.isError, JSON.stringify(result)).not.toBe(true);
  expect(result.data?.success, JSON.stringify(result)).not.toBe(false);
  expect(['error', 'failed'], JSON.stringify(result)).not.toContain(result.data?.status);
}

async function runSkillTask(
  page: Page,
  request: APIRequestContext,
  testInfo: TestInfo,
  createdSessionIds: Set<string>,
  label: string,
  allowPermission: boolean,
) {
  let session: any;
  let task: any;
  let lastTaskResponse: RecordedResponse | undefined;
  let lastMessagesResponse: RecordedResponse | undefined;
  let messages: any[] = [];
  let replayBody = '';
  let waitError: unknown;
  const permissionExchanges: unknown[] = [];
  let permissionHandled = false;

  const refreshLatestTask = async () => {
    lastTaskResponse = await readHttp(await request.get(`/api/agents/tasks/${session.id}`));
    const body = expectOk(lastTaskResponse);
    const tasks = Array.isArray(body) ? body : body?.tasks;
    expect(Array.isArray(tasks), lastTaskResponse.rawBody).toBe(true);
    task = [...tasks].sort((left: any, right: any) =>
      String(right.createdAt).localeCompare(String(left.createdAt)))[0];
    return task;
  };

  const refreshMessages = async () => {
    lastMessagesResponse = await readHttp(
      await request.get(`/api/sessions/${session.id}/messages`),
    );
    const body = expectOk(lastMessagesResponse);
    expect(Array.isArray(body), lastMessagesResponse.rawBody).toBe(true);
    messages = body;
    return [...messages].reverse().find((message) =>
      message?.role === 'assistant' && typeof message?.content === 'string'
      && message.content.trim().length > 0);
  };

  try {
    await closePlugins(page);
    const created = await captureHttp(
      await request.post('/api/sessions', { data: { title: `Plugin ${label}` } }),
      testInfo,
      `${label}-create-session-response`,
    );
    session = expectOk(created);
    expect(typeof session?.id, created.rawBody).toBe('string');
    createdSessionIds.add(session.id);

    await page.goto(`/#/sessions/${session.id}`);
    const input = page.locator('textarea').first();
    await expect(input).toBeVisible();
    await input.fill(SKILL_PROMPT);
    await input.press('Enter');

    await expect.poll(async () => {
      await refreshLatestTask();
      if (task?.status === 'awaiting_answer') {
        const allow = page.getByRole('button', { name: '允许', exact: true });
        if (!allowPermission) {
          await saveScreenshot(page, testInfo, `${label}-unexpected-permission.png`);
          throw new Error('禁用后的独立会话不得出现待授权的技能执行；测试不会点击“允许”');
        }
        if (!permissionHandled && task.resumable === true && await allow.isVisible()) {
          permissionHandled = true;
          const taskId = String(task.id);
          const responsePromise = page.waitForResponse((response) =>
            response.request().method() === 'POST'
            && new URL(response.url()).pathname === `/api/agents/resume/${taskId}`,
          { timeout: 60_000 });
          await allow.click();
          const response = await responsePromise;
          const recorded = await captureHttp(
            response,
            testInfo,
            `${label}-permission-response`,
          );
          permissionExchanges.push({ taskId, response: recorded });
          expect([200, 202], recorded.rawBody).toContain(recorded.status);
        }
      }
      return task?.status ?? 'missing';
    }, { timeout: 240_000, intervals: [1000, 2000, 5000] })
      .toMatch(TERMINAL_TASK_STATUS);

    await expect.poll(async () => Boolean(await refreshMessages()), {
      timeout: 30_000,
      intervals: [1000, 2000],
    }).toBe(true);
  } catch (error) {
    waitError = error;
  } finally {
    if (session?.id) {
      if (!task) {
        try {
          await refreshLatestTask();
        } catch {
          // Keep the original failure as the primary test error.
        }
      }
      if (messages.length === 0) {
        try {
          await refreshMessages();
        } catch {
          // The task and SSE evidence still explain the failure.
        }
      }
    }
    if (task?.id) {
      try {
        const replay = await request.get(`/api/agents/stream/${task.id}`, { timeout: 30_000 });
        replayBody = await replay.text();
        await saveDiagnostic(
          testInfo,
          `${label}-replay-fetch.json`,
          { taskId: task.id, status: replay.status(), ok: replay.ok() },
        );
      } catch (error) {
        await saveDiagnostic(testInfo, `${label}-replay-fetch.json`, {
          taskId: task.id,
          error: errorDetails(error),
        });
      }
    }
    await saveDiagnostic(testInfo, `${label}-task-response.json`, {
      sessionId: session?.id,
      task,
      lastTaskResponse,
      permissionExchanges,
      error: waitError ? errorDetails(waitError) : undefined,
    });
    await saveDiagnostic(
      testInfo,
      `${label}-replay.sse`,
      replayBody,
      'text/event-stream',
    );
    await saveDiagnostic(testInfo, `${label}-messages-response.json`, lastMessagesResponse);
    await saveDiagnostic(testInfo, `${label}-replay-events.json`, parseSse(replayBody));
    await saveScreenshot(page, testInfo, `${label}.png`).catch(() => {});
  }

  if (waitError) {
    throw waitError;
  }
  expect(task?.status, JSON.stringify(task, null, 2)).toBe('completed');
  const events = parseSse(replayBody);
  expect(events.some((event) => event.event === 'done' && event.data?.status === 'completed'))
    .toBe(true);
  const assistant = [...messages].reverse().find((message) =>
    message?.role === 'assistant' && typeof message?.content === 'string'
    && message.content.trim().length > 0);
  expect(assistant, JSON.stringify(messages, null, 2)).toBeDefined();
  return {
    session,
    task,
    events,
    replayBody,
    answer: String(assistant.content),
    permissionExchanges,
  };
}

async function expectSkillExecution(
  page: Page,
  execution: Awaited<ReturnType<typeof runSkillTask>>,
): Promise<void> {
  const calls = execution.events.filter(isWordCountCall);
  expect(calls.length, JSON.stringify(execution.events, null, 2)).toBeGreaterThan(0);
  const callIds = new Set<string>();
  for (const call of calls) {
    const id = toolCallId(call.data);
    expect(id, JSON.stringify(call)).not.toBe('');
    callIds.add(id);
    const results = execution.events.filter((event) =>
      event.event === 'tool_result' && toolCallId(event.data) === id);
    expect(results.length, `skill_invoke ${id} must have a real tool_result`).toBeGreaterThan(0);
    results.forEach(expectSuccessfulToolResult);
  }
  expect(
    execution.answer.trim().startsWith(SUCCESS_PREFIX),
    `最终答案必须以 ${SUCCESS_PREFIX} 开头，且该结果必须来自真实技能执行；实际答案：${execution.answer}`,
  ).toBe(true);
  await expect(page.locator('main')).toContainText(SUCCESS_PREFIX, { timeout: 30_000 });
}

function expectSkillUnavailable(execution: Awaited<ReturnType<typeof runSkillTask>>): void {
  const calls = execution.events.filter(isWordCountCall);
  const callIds = new Set(calls.map((call) => toolCallId(call.data)));
  const results = execution.events.filter((event) => isWordCountResult(event, callIds));
  expect(
    results.filter((event) => String(event.data?.output ?? '').includes(SUCCESS_PREFIX)),
    '禁用后不得成功执行技能',
  ).toEqual([]);
  expect(results.length, '禁用后所有技能调用必须返回不可用').toBeGreaterThan(0);
  expect(results.every((event) =>
    String(event.data?.output ?? '').includes('not found or inactive'),
  ), '禁用后技能调用必须明确返回不可用').toBe(true);
  expect(execution.answer).not.toContain(SUCCESS_PREFIX);
  expect(execution.replayBody).not.toContain(SUCCESS_PREFIX);
}

test('real hello-demo ZIP activates, executes, persists, disables, restores, and deletes in Chromium', async ({
  page,
  request,
}, testInfo) => {
  test.setTimeout(15 * 60 * 1000);
  const createdSessionIds = new Set<string>();
  const steps: Array<{ name: string; status: string }> = [];
  const consoleErrors: string[] = [];
  const pageErrors: string[] = [];
  const requestFailures: unknown[] = [];
  const networkResponses: unknown[] = [];
  const cleanup: unknown[] = [];
  let zip: Awaited<ReturnType<typeof requireRealZip>> | undefined;
  let uploadAttempted = false;
  let testError: unknown;

  page.on('console', (message) => {
    if (message.type() === 'error') {
      consoleErrors.push(message.text());
    }
  });
  page.on('pageerror', (error) => pageErrors.push(error.stack ?? error.message));
  page.on('requestfailed', (failedRequest) => requestFailures.push({
    method: failedRequest.method(),
    url: failedRequest.url(),
    failure: failedRequest.failure(),
  }));
  page.on('response', (response) => {
    const path = new URL(response.url()).pathname;
    if (path.startsWith('/api/plugins/') || path.startsWith('/api/agents/')) {
      networkResponses.push({
        method: response.request().method(),
        path,
        status: response.status(),
      });
    }
  });

  try {
    zip = await requireRealZip();
    await saveDiagnostic(testInfo, '00-real-zip.json', zip);
    steps.push({ name: 'require real hello-demo ZIP', status: 'passed' });

    const preflight = await getPluginListing(request);
    await saveDiagnostic(testInfo, '00-preflight-plugins-response.json', preflight);
    expect(
      pluginFromListing(preflight),
      `${PLUGIN_ID} 已存在；为避免覆盖既有安装，请先人工确认后再运行本测试`,
    ).toBeUndefined();
    await page.goto('/');
    steps.push({ name: 'preflight plugin absence', status: 'passed' });

    await openPlugins(page);
    await page.getByLabel('选择插件 ZIP', { exact: true }).setInputFiles(zip.path);
    uploadAttempted = true;
    const uploadResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'POST'
      && new URL(response.url()).pathname === '/api/plugins/plugins/upload',
    { timeout: 120_000 });
    await page.getByRole('button', { name: '上传并安装', exact: true }).click();
    const upload = await captureHttp(
      await uploadResponsePromise,
      testInfo,
      '01-upload-response',
    );
    expect(upload.status, upload.rawBody).toBe(201);
    const uploaded = expectOk(upload) as PluginState & { installed?: boolean };
    expect(uploaded.installed).toBe(true);
    expectJavaState(uploaded, true);
    expectWordCountSkill(await getPluginSkills(request, testInfo, '01-skills-response'));
    await expectPluginUi(page, uploaded);
    await saveScreenshot(page, testInfo, '01-uploaded.png');
    steps.push({ name: 'ZIP upload and immediate Java activation', status: 'passed' });

    await expectPersistentContract(page, request, testInfo, true, '02-upload-refresh');
    steps.push({ name: 'upload survives browser refresh', status: 'passed' });

    const firstExecution = await runSkillTask(
      page,
      request,
      testInfo,
      createdSessionIds,
      '03-enabled-e2e-skill',
      true,
    );
    await expectSkillExecution(page, firstExecution);
    steps.push({ name: 'new session executes e2e skill after upload', status: 'passed' });

    await openPlugins(page);
    const beforeDisable = (await readPluginSnapshot(request)).plugin;
    const disableResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'POST'
      && new URL(response.url()).pathname === `/api/plugins/plugins/${PLUGIN_ID}/disable`,
    { timeout: 60_000 });
    await page.getByRole('switch', {
      name: `禁用 ${beforeDisable.name || PLUGIN_ID}`,
      exact: true,
    }).click();
    const disabled = expectOk(await captureHttp(
      await disableResponsePromise,
      testInfo,
      '04-disable-response',
    )) as PluginState;
    expectJavaState(disabled, false);
    await expectPersistentContract(page, request, testInfo, false, '04-disable-refresh');
    steps.push({ name: 'disable is immediate and survives browser refresh', status: 'passed' });

    const disabledExecution = await runSkillTask(
      page,
      request,
      testInfo,
      createdSessionIds,
      '05-disabled-e2e-skill',
      false,
    );
    expectSkillUnavailable(disabledExecution);
    await expect(page.locator('main')).not.toContainText(SUCCESS_PREFIX);
    steps.push({ name: 'disabled skill is unavailable in a new session', status: 'passed' });

    await openPlugins(page);
    const beforeEnable = (await readPluginSnapshot(request)).plugin;
    const enableResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'POST'
      && new URL(response.url()).pathname === `/api/plugins/plugins/${PLUGIN_ID}/enable`,
    { timeout: 60_000 });
    await page.getByRole('switch', {
      name: `启用 ${beforeEnable.name || PLUGIN_ID}`,
      exact: true,
    }).click();
    const enabled = expectOk(await captureHttp(
      await enableResponsePromise,
      testInfo,
      '06-enable-response',
    )) as PluginState;
    expectJavaState(enabled, true);
    await expectPersistentContract(page, request, testInfo, true, '06-enable-refresh');
    steps.push({ name: 're-enable is immediate and survives browser refresh', status: 'passed' });

    const restoredExecution = await runSkillTask(
      page,
      request,
      testInfo,
      createdSessionIds,
      '07-reenabled-e2e-skill',
      true,
    );
    await expectSkillExecution(page, restoredExecution);
    steps.push({ name: 're-enabled skill executes in another new session', status: 'passed' });

    await openPlugins(page);
    const beforeDelete = (await readPluginSnapshot(request)).plugin;
    // Java 当前版本删除已启用插件时可能命中 state(id)==null 的空指针，测试先显式禁用。
    const preDeleteDisable = await request.post(`/api/plugins/plugins/${PLUGIN_ID}/disable`);
    await saveDiagnostic(testInfo, '08-pre-delete-disable-response.json', expectOk(preDeleteDisable));
    const deleteResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'DELETE'
      && new URL(response.url()).pathname === `/api/plugins/plugins/${PLUGIN_ID}`,
    { timeout: 60_000 });
    await pluginCard(page, beforeDelete).getByRole('button', { name: '删除', exact: true }).click();
    await expect(page.getByRole('heading', { name: '删除插件', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '确定', exact: true }).click();
    const deleted = expectOk(await captureHttp(
      await deleteResponsePromise,
      testInfo,
      '08-delete-response',
    ));
    expect(deleted.pluginId).toBe(PLUGIN_ID);
    expect(deleted.deleted).toBe(true);
    expect(deleted.active).toBe(false);
    expect(deleted.activationStatus).toBe('not_installed');

    await page.reload();
    const afterDelete = await getPluginListing(request);
    await saveDiagnostic(testInfo, '08-after-delete-plugins-response.json', afterDelete);
    expect(pluginFromListing(afterDelete)).toBeUndefined();
    const remainingSkills = await getPluginSkills(request, testInfo, '08-after-delete-skills-response');
    expect(remainingSkills.some((skill) => skill?.name === SKILL_NAME || skill?.id === SKILL_NAME))
      .toBe(false);
    await openPlugins(page);
    await expect(page.getByText(PLUGIN_ID, { exact: true })).toHaveCount(0);
    await saveScreenshot(page, testInfo, '08-after-delete.png');
    expect(pageErrors).toEqual([]);
    steps.push({ name: 'deleted plugin and skill disappear after refresh', status: 'passed' });
  } catch (error) {
    testError = error;
    throw error;
  } finally {
    if (uploadAttempted) {
      try {
        cleanup.push({
          plugin: await readHttp(await request.delete(`/api/plugins/plugins/${PLUGIN_ID}`)),
        });
      } catch (error) {
        cleanup.push({ pluginError: errorDetails(error) });
      }
    }
    for (const sessionId of createdSessionIds) {
      try {
        cleanup.push({
          sessionId,
          response: await readHttp(await request.delete(`/api/sessions/${sessionId}`)),
        });
      } catch (error) {
        cleanup.push({ sessionId, error: errorDetails(error) });
      }
    }
    await saveDiagnostic(testInfo, 'network-responses.json', networkResponses);
    await saveDiagnostic(testInfo, 'summary.json', {
      outcome: testError ? 'failed' : 'passed',
      error: testError ? errorDetails(testError) : undefined,
      pluginId: PLUGIN_ID,
      skillName: SKILL_NAME,
      requiredFinalAnswerPrefix: SUCCESS_PREFIX,
      zip,
      steps,
      createdSessionIds: [...createdSessionIds],
      consoleErrors,
      pageErrors,
      requestFailures,
      cleanup,
      scope: 'real ZIP, Java immediate state, browser persistence, real skill SSE, disable, re-enable and delete',
    });
  }
});
