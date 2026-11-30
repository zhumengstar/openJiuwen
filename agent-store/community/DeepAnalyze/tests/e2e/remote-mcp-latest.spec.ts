import { expect, test, type APIRequestContext, type Page } from '@playwright/test';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { dirname } from 'node:path';

test.use({ channel: 'chrome' });

const server = {
  id: process.env.MCP_E2E_SERVER_ID ?? 'synthetic_remote_e2e',
  name: process.env.MCP_E2E_SERVER_NAME ?? 'Synthetic remote E2E MCP',
  type: 'streamable-http',
  url: process.env.MCP_E2E_SERVER_URL ?? 'http://127.0.0.1:23107/mcp',
  enabled: true,
};
const syntheticAuthToken = 'synthetic-mcp-browser-token';
const testStartedAt = Date.now();

function errorDetails(error: unknown) {
  if (error instanceof Error) {
    return { name: error.name, message: error.message, stack: error.stack };
  }
  return { message: String(error) };
}

async function saveArtifact(name: string, body: string, contentType: string) {
  const path = test.info().outputPath(name);
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, body, 'utf8');
  await test.info().attach(name, { path, contentType });
}

async function saveDiagnostic(name: string, value: unknown, contentType = 'application/json') {
  try {
    await saveArtifact(name, typeof value === 'string' ? value : JSON.stringify(value, null, 2), contentType);
  } catch (error) {
    console.error(`Failed to save MCP diagnostic ${name}`, error);
  }
}

async function probeFixture() {
  const client = new Client({ name: 'remote-only-mcp-e2e-diagnostic', version: '1.0.0' });
  const diagnostic: Record<string, unknown> = {
    source: 'independent-direct-fixture-probe',
    url: server.url,
    connected: false,
  };
  try {
    const transport = new StreamableHTTPClientTransport(new URL(server.url), {
      requestInit: {
        headers: { Authorization: `Bearer ${syntheticAuthToken}` },
        signal: AbortSignal.timeout(30000),
      },
    });
    await client.connect(transport);
    diagnostic.connected = true;
    try {
      diagnostic.toolsList = await client.listTools();
    } catch (error) {
      diagnostic.toolsListError = errorDetails(error);
    }
    try {
      diagnostic.toolsCall = await client.callTool({
        name: 'synthetic_mcp_echo',
        arguments: { value: 'e2e-diagnostic-probe' },
      });
    } catch (error) {
      diagnostic.toolsCallError = errorDetails(error);
    }
  } catch (error) {
    diagnostic.initializeError = errorDetails(error);
  } finally {
    try {
      await client.close();
    } catch (error) {
      diagnostic.closeError = errorDetails(error);
    }
  }
  return diagnostic;
}

async function captureFixtureRpcLog(title: string) {
  const path = process.env.MCP_E2E_FIXTURE_LOG;
  if (!path) {
    await saveDiagnostic(`${title}-fixture-rpc.json`, {
      source: 'fixture-log',
      available: false,
      reason: 'Set MCP_E2E_FIXTURE_LOG to the fixture JSONL log to capture Java-originated initialize/tools/list/tools/call requests.',
    });
    return;
  }
  try {
    const entries = (await readFile(path, 'utf8')).split(/\r?\n/).flatMap((line) => {
      if (!line.trim()) {
        return [];
      }
      try {
        const entry = JSON.parse(line);
        const timestamp = Date.parse(String(entry.timestamp ?? ''));
        const rpcMethod = String(entry.rpcMethod ?? '');
        return timestamp >= testStartedAt
          && ['initialize', 'tools/list', 'tools/call'].includes(rpcMethod)
          ? [entry]
          : [];
      } catch {
        return [];
      }
    });
    await saveDiagnostic(`${title}-fixture-rpc.json`, {
      source: 'fixture-log',
      available: true,
      path,
      entries,
    });
  } catch (error) {
    await saveDiagnostic(`${title}-fixture-rpc.json`, {
      source: 'fixture-log',
      available: false,
      path,
      error: errorDetails(error),
    });
  }
}

function frames(body: string): Array<{ event: string; data: any; parseError?: unknown }> {
  return body.split(/\n\n+/).flatMap((block) => {
    const lines = block.split('\n');
    const event = lines.find((line) => line.startsWith('event:'))?.slice(6).trim();
    const data = lines.find((line) => line.startsWith('data:'))?.slice(5).trim();
    if (!event || !data) {
      return [];
    }
    try {
      return [{ event, data: JSON.parse(data) }];
    } catch (error) {
      return [{ event, data, parseError: errorDetails(error) }];
    }
  });
}

async function openMcpPanel(page: Page) {
  await page.goto('/');
  await page.getByTitle('MCP 服务', { exact: true }).click();
  await expect(page.getByRole('heading', { name: 'MCP 服务', exact: true })).toBeVisible();
}

async function closeMcpPanel(page: Page) {
  if (await page.getByRole('heading', { name: 'MCP 服务', exact: true }).count()) {
    await page.keyboard.press('Escape');
    await expect(page.getByRole('heading', { name: 'MCP 服务', exact: true })).toHaveCount(0);
  }
}

async function runTask(
  page: Page,
  request: APIRequestContext,
  title: string,
  prompt: string,
  expectedText?: string,
  onSessionCreated?: (sessionId: string) => void,
  options?: { requirePermissionResume?: boolean },
) {
  let session: any;
  let task: any;
  let permissionExchange: any;
  let waitError: unknown;
  let originalTaskId = '';
  let replayBody = '';
  let lastTaskResponse: any;
  const refreshLatestTask = async () => {
    const response = await request.get(`/api/agents/tasks/${session.id}`);
    const body = await response.text();
    lastTaskResponse = { status: response.status(), body };
    expect(response.ok(), body).toBeTruthy();
    const tasks = JSON.parse(body);
    task = [...tasks].sort((left: any, right: any) =>
      String(right.createdAt).localeCompare(String(left.createdAt)))[0];
    return task;
  };
  const captureReplay = async (taskId: string, artifactName: string) => {
    try {
      const replay = await request.get(`/api/agents/stream/${taskId}`, { timeout: 15000 });
      const body = await replay.text();
      await saveDiagnostic(artifactName, body, 'text/event-stream');
      await saveDiagnostic(`${artifactName}.fetch.json`, {
        taskId,
        status: replay.status(),
        ok: replay.ok(),
      });
      return body;
    } catch (error) {
      await saveDiagnostic(`${artifactName}.fetch.json`, { taskId, error: errorDetails(error) });
      return '';
    }
  };
  try {
    await closeMcpPanel(page);
    const created = await request.post('/api/sessions', { data: { title } });
    expect(created.ok()).toBeTruthy();
    session = await created.json();
    onSessionCreated?.(session.id);
    await page.goto(`/#/sessions/${session.id}`);
    await page.locator('textarea').first().fill(prompt);
    await page.locator('textarea').first().press('Enter');

    if (options?.requirePermissionResume) {
      await expect.poll(async () => {
        await refreshLatestTask();
        if (task?.status === 'awaiting_answer') {
          const allow = page.getByRole('button', { name: '允许', exact: true });
          return task.resumable === true && await allow.isVisible() ? 'ready' : 'waiting';
        }
        return /^(completed|failed|cancelled)$/.test(String(task?.status))
          ? `terminal:${task.status}`
          : 'waiting';
      }, { timeout: 180000, intervals: [1000, 2000, 5000] }).toMatch(/^(ready|terminal:)/);

      expect(task?.status, JSON.stringify(task, null, 2)).toBe('awaiting_answer');
      expect(task?.resumable).toBe(true);
      originalTaskId = String(task.id);
      expect(originalTaskId).not.toBe('');
      const allow = page.getByRole('button', { name: '允许', exact: true });
      await expect(allow).toHaveCount(1);
      await expect(allow).toBeVisible();

      const awaitingReplayBody = await captureReplay(originalTaskId, `${title}-awaiting-answer.sse`);
      const permissionEvents = frames(awaitingReplayBody).filter((event) =>
        event.event === 'ask_user'
        && event.data.kind === 'permission_confirm'
        && String(event.data.toolName).includes('synthetic_mcp_echo'));
      const originalToolCallIds = [...new Set(permissionEvents
        .map((event) => String(event.data.toolCallId ?? '').trim())
        .filter(Boolean))];
      await saveDiagnostic(`${title}-permission-request.json`, {
        awaitingTask: task,
        originalTaskId,
        originalToolCallIds,
        permissionEvents,
        allowButtonVisible: await allow.isVisible(),
      });
      expect(originalToolCallIds, awaitingReplayBody).toHaveLength(1);
      const originalToolCallId = originalToolCallIds[0];

      permissionExchange = {
        originalTaskId,
        originalToolCallId,
      };
      const isResumeRequest = (method: string, url: string) => method === 'POST'
        && new URL(url).pathname === `/api/agents/resume/${originalTaskId}`;
      const onResumeRequest = (resumeRequest: any) => {
        if (!isResumeRequest(resumeRequest.method(), resumeRequest.url())) {
          return;
        }
        const rawBody = resumeRequest.postData() ?? '';
        let body: unknown;
        try {
          body = rawBody ? JSON.parse(rawBody) : undefined;
        } catch {
          body = rawBody;
        }
        permissionExchange.request = {
          method: resumeRequest.method(),
          url: resumeRequest.url(),
          body,
          hasIdempotencyKey: Boolean(resumeRequest.headers()['idempotency-key']?.trim()),
        };
      };
      const onResumeResponse = (resumeResponse: any) => {
        if (isResumeRequest(resumeResponse.request().method(), resumeResponse.url())) {
          permissionExchange.response = { status: resumeResponse.status() };
        }
      };
      page.on('request', onResumeRequest);
      page.on('response', onResumeResponse);
      try {
        const resumeResponsePromise = page.waitForResponse((response) =>
          isResumeRequest(response.request().method(), response.url()), { timeout: 60000 });
        await allow.click();
        const resumeResponse = await resumeResponsePromise;
        const resumeResponseBody = await resumeResponse.text();
        permissionExchange.response.body = resumeResponseBody;
      } catch (error) {
        permissionExchange.error = errorDetails(error);
        throw error;
      } finally {
        page.off('request', onResumeRequest);
        page.off('response', onResumeResponse);
        await saveDiagnostic(`${title}-permission-resume-network.json`, permissionExchange);
      }

      expect(permissionExchange.request?.body).toMatchObject({
        answer: '允许',
        toolCallId: originalToolCallId,
      });
      expect(permissionExchange.request.body).not.toHaveProperty('runtimeConfig');
      expect(permissionExchange.request.hasIdempotencyKey).toBe(true);
      expect([200, 202], permissionExchange.response.body).toContain(permissionExchange.response.status);
      if (permissionExchange.response.status === 200) {
        expect(JSON.parse(permissionExchange.response.body).duplicate).toBe(true);
      }
    }

    await expect.poll(async () => {
      if (!options?.requirePermissionResume) {
        const allow = page.getByRole('button', { name: '允许', exact: true });
        if (await allow.isVisible()) {
          await allow.click();
        }
      }
      await refreshLatestTask();
      return task?.status;
    }, { timeout: 180000, intervals: [1000, 2000, 5000] }).toMatch(/^(completed|failed|cancelled)$/);
  } catch (error) {
    waitError = error;
  } finally {
    if (!task && session?.id) {
      try {
        await refreshLatestTask();
      } catch {
        // The original task error is more useful than a best-effort refresh failure.
      }
    }
    await saveDiagnostic(`${title}-task.json`, {
      sessionId: session?.id,
      task,
      lastTaskResponse,
      error: waitError ? errorDetails(waitError) : undefined,
    });
    const replayTaskId = String(task?.id ?? originalTaskId ?? '');
    if (replayTaskId) {
      replayBody = await captureReplay(replayTaskId, `${title}-replay.sse`);
    }
    await saveDiagnostic(`${title}-task-replay-summary.json`, {
      taskId: replayTaskId || undefined,
      permissionExchange,
      events: frames(replayBody),
      error: waitError ? errorDetails(waitError) : undefined,
    });
    await captureFixtureRpcLog(title);
  }
  if (waitError) {
    throw waitError;
  }
  expect(task?.status, JSON.stringify(task, null, 2)).toBe('completed');

  if (expectedText) {
    await expect(page.locator('main')).toContainText(expectedText, { timeout: 30000 });
  }

  return { session, task, events: frames(replayBody), permissionExchange };
}

async function expectToolAbsent(
  page: Page,
  request: APIRequestContext,
  title: string,
  onSessionCreated: (sessionId: string) => void,
) {
  const result = await runTask(
    page,
    request,
    title,
    'If synthetic_mcp_echo is available, call it once with {"value":"test"}. '
      + 'If it is unavailable, reply synthetic_mcp_unavailable. Do not use any other tool.',
    undefined,
    onSessionCreated,
  );
  expect(result.events.some((event) =>
    event.event === 'tool_call' && String(event.data.toolName).includes('synthetic_mcp_echo'))).toBe(false);
  expect(result.events.some((event) =>
    event.event === 'tool_result' && String(event.data.output).includes('synthetic_mcp_execution_ok'))).toBe(false);
  await page.reload();
  await expect(page.locator('main')).toContainText('synthetic_mcp_unavailable', { timeout: 30000 });
  await request.delete(`/api/sessions/${result.session.id}`);
}

test('streamable HTTP MCP executes, replays, persists, and honors disable/delete boundaries', async ({ page, request }) => {
  test.setTimeout(900000);
  let execution: Awaited<ReturnType<typeof runTask>> | undefined;
  let testError: unknown;
  await request.delete(`/api/mcp/${server.id}`);
  const createdSessionIds = new Set<string>();
  const trackSession = (sessionId: string) => createdSessionIds.add(sessionId);
  const pluginResponse = await request.get('/api/plugins/plugins');
  expect(pluginResponse.ok()).toBeTruthy();
  const pluginBody = await pluginResponse.json();
  const restoreSyntheticPlugin = pluginBody.plugins?.some((plugin: any) =>
    plugin.id === 'synthetic-remote-e2e' && plugin.enabled) ?? false;
  if (restoreSyntheticPlugin) {
    const disabled = await request.post('/api/plugins/plugins/synthetic-remote-e2e/disable');
    expect(disabled.ok()).toBeTruthy();
  }

  try {
    await openMcpPanel(page);
    await page.getByRole('button', { name: '添加', exact: true }).click();
    await page.getByPlaceholder('unique-server-id').fill(server.id);
    await page.getByPlaceholder('My MCP Server').fill(server.name);
    await page.getByRole('button', { name: server.type, exact: true }).click();
    await page.getByPlaceholder('http://localhost:3001/sse').fill(server.url);
    await page.getByPlaceholder('默认', { exact: true }).fill('12.5');
    await page.getByPlaceholder('Authorization=Bearer ...', { exact: true })
      .fill(`Authorization=Bearer ${syntheticAuthToken}`);
    await page.getByPlaceholder('{"key":"value"}', { exact: true })
      .fill('{"region":"cn-test","nested":{"retries":2}}');
    await page.getByRole('button', { name: '添加', exact: true }).last().click();

    const card = page.locator('div').filter({ hasText: server.name }).filter({ has: page.getByTitle('确认配置（下次任务生效）') }).last();
    await expect(card).toBeVisible();
    await card.getByTitle('确认配置（下次任务生效）').click();
    await expect(page.getByText('配置已保存，下次任务生效；连接未验证', { exact: true })).toBeVisible();
    await expect(card).toContainText('已保存（未验证连接，下次任务生效）');
    await openMcpPanel(page);
    await expect(card).toBeVisible();
    await expect(card).toContainText('已保存（未验证连接，下次任务生效）');

    const savedResponse = await request.get('/api/mcp');
    expect(savedResponse.ok()).toBeTruthy();
    const savedBody = await savedResponse.json();
    const saved = savedBody.find((item: any) => item.id === server.id);
    expect(saved).toMatchObject({
      callTimeoutSeconds: 12.5,
      params: { region: 'cn-test', nested: { retries: 2 } },
      authHeaders: { Authorization: '' },
    });
    expect(JSON.stringify(savedBody)).not.toContain(syntheticAuthToken);

    await card.getByTitle('编辑', { exact: true }).click();
    await expect(page.getByPlaceholder('Authorization=Bearer ...', { exact: true }))
      .toHaveValue('Authorization=');
    await page.getByPlaceholder('默认', { exact: true }).fill('15.5');
    await page.getByPlaceholder('{"key":"value"}', { exact: true })
      .fill('{"region":"cn-test","nested":{"retries":3}}');
    await page.getByRole('button', { name: '保存', exact: true }).click();
    await expect(page.getByRole('heading', { name: '编辑 MCP 服务器', exact: true })).toHaveCount(0);

    const edited = (await (await request.get('/api/mcp')).json())
      .find((item: any) => item.id === server.id);
    expect(edited).toMatchObject({
      callTimeoutSeconds: 15.5,
      params: { region: 'cn-test', nested: { retries: 3 } },
      authHeaders: { Authorization: '' },
    });
    expect(JSON.stringify(edited)).not.toContain(syntheticAuthToken);
    await saveArtifact('mcp-public-config.json', JSON.stringify(edited, null, 2), 'application/json');
    await closeMcpPanel(page);

    execution = await runTask(
      page,
      request,
      'synthetic latest Java MCP execution',
      'Use only the tool whose name starts with "mcp_" and ends with "synthetic_mcp_echo". '
        + 'Call that MCP tool exactly once with the JSON arguments {"value":"test"}, then report its exact returned text. '
        + 'Never call synthetic_plugin_echo or any other tool. If that MCP tool is unavailable, '
        + 'reply synthetic_mcp_unavailable. Do not ask questions.',
      'synthetic_mcp_execution_ok',
      trackSession,
      { requirePermissionResume: true },
    );
    expect(execution.permissionExchange?.originalTaskId).toBe(execution.task.id);
    expect(String(execution.task.output ?? '')).not.toContain('synthetic_mcp_unavailable');
    expect(JSON.stringify(execution.events)).not.toContain('synthetic_mcp_unavailable');
    const calls = execution.events.filter((event) =>
      event.event === 'tool_call' && String(event.data.toolName).includes('synthetic_mcp_echo'));
    expect(calls).toHaveLength(1);
    const results = execution.events.filter((event) =>
      event.event === 'tool_result'
      && event.data.id === calls[0].data.id
      && String(event.data.output).includes('synthetic_mcp_execution_ok'));
    expect(results).toHaveLength(1);
    const completed = execution.events.filter((event) => event.event === 'done' && event.data.status === 'completed');
    expect(completed).toHaveLength(1);
    expect(String(completed[0].data.output ?? execution.task.output ?? '')).not.toContain('synthetic_mcp_unavailable');
    await page.reload();
    await expect(page.locator('main')).toContainText('synthetic_mcp_execution_ok');

    await openMcpPanel(page);
    const enabledCard = page.locator('div').filter({ hasText: server.name }).filter({ has: page.getByTitle('禁用', { exact: true }) }).last();
    const disableResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'POST'
      && new URL(response.url()).pathname === '/api/mcp'
      && response.request().postDataJSON()?.enabled === false);
    await enabledCard.getByTitle('禁用', { exact: true }).click();
    const disabled = await disableResponsePromise;
    expect(disabled.ok()).toBeTruthy();
    await expect(page.getByText('已禁用', { exact: true })).toBeVisible();
    await closeMcpPanel(page);
    await expectToolAbsent(page, request, 'synthetic disabled MCP boundary', trackSession);

    await openMcpPanel(page);
    const disabledCard = page.locator('div').filter({ hasText: server.name }).filter({ has: page.getByTitle('删除', { exact: true }) }).last();
    await disabledCard.getByTitle('删除', { exact: true }).click();
    await expect(page.getByText('暂无 MCP 服务器', { exact: true })).toBeVisible();
    expect((await (await request.get('/api/mcp')).json()).some((item: any) => item.id === server.id)).toBe(false);
    await expectToolAbsent(page, request, 'synthetic deleted MCP boundary', trackSession);
  } catch (error) {
    testError = error;
    throw error;
  } finally {
    try {
      const replayEvents = execution?.events ?? [];
      await saveDiagnostic('mcp-execution-contract.json', {
        outcome: testError ? 'failed' : 'passed',
        error: testError ? errorDetails(testError) : undefined,
        taskId: execution?.task.id,
        taskStatus: execution?.task.status,
        originalToolCallId: execution?.permissionExchange?.originalToolCallId,
        resumeStatus: execution?.permissionExchange?.response?.status,
        syntheticToolCalls: replayEvents.filter((event) =>
          event.event === 'tool_call' && String(event.data.toolName).includes('synthetic_mcp_echo')),
        syntheticToolResults: replayEvents.filter((event) =>
          event.event === 'tool_result' && String(event.data.output).includes('synthetic_mcp_execution_ok')),
        completed: replayEvents.filter((event) => event.event === 'done' && event.data.status === 'completed'),
      });
      await saveDiagnostic('fixture-direct-tools-list-call.json', await probeFixture());
    } finally {
      await request.delete(`/api/mcp/${server.id}`);
      if (restoreSyntheticPlugin) {
        await request.post('/api/plugins/plugins/synthetic-remote-e2e/enable');
      }
      for (const sessionId of createdSessionIds) {
        await request.delete(`/api/sessions/${sessionId}`);
      }
    }
  }
});
