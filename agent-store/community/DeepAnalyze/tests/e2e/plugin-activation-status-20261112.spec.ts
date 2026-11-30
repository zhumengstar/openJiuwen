import {
  expect,
  test,
  type APIRequestContext,
  type APIResponse,
  type Page,
  type Response as PlaywrightResponse,
  type TestInfo,
} from '@playwright/test';
import { writeFile } from 'node:fs/promises';

test.use({ channel: 'chrome' });

const pluginId = 'synthetic-remote-e2e';
const pluginTool = 'synthetic_plugin_echo';

interface PluginState {
  id: string;
  pluginId: string;
  name: string;
  enabled: boolean;
  desiredEnabled: boolean;
  active: boolean;
  loaded: boolean;
  activationStatus: string;
  generation: number;
  toolNames: string[];
  updatedAt: string;
}

async function openPlugins(page: Page): Promise<void> {
  const heading = page.getByRole('heading', {
    name: '插件管理',
    exact: true,
    level: 3,
  });
  if (await heading.isVisible().catch(() => false)) { return; }
  await page.getByTitle('插件管理', { exact: true }).click();
  await expect(heading).toBeVisible();
}

async function readJson(response: APIResponse | PlaywrightResponse): Promise<any> {
  const text = await response.text();
  expect(response.ok(), text).toBeTruthy();
  return JSON.parse(text);
}

async function readPlugin(request: APIRequestContext): Promise<PluginState> {
  const body = await readJson(await request.get('/api/plugins/plugins'));
  const plugin = body.plugins?.find((candidate: any) => candidate.id === pluginId);
  expect(plugin, 'synthetic plugin must exist in the Java-backed listing').toBeDefined();
  expect(plugin.pluginId, JSON.stringify(plugin)).toBe(pluginId);
  expect(typeof plugin.enabled, JSON.stringify(plugin)).toBe('boolean');
  expect(typeof plugin.desiredEnabled, JSON.stringify(plugin)).toBe('boolean');
  expect(typeof plugin.active, JSON.stringify(plugin)).toBe('boolean');
  expect(typeof plugin.loaded, JSON.stringify(plugin)).toBe('boolean');
  expect(typeof plugin.activationStatus, JSON.stringify(plugin)).toBe('string');
  expect(Number.isInteger(plugin.generation), JSON.stringify(plugin)).toBe(true);
  expect(Array.isArray(plugin.toolNames), JSON.stringify(plugin)).toBe(true);
  expect(typeof plugin.updatedAt, JSON.stringify(plugin)).toBe('string');
  expect(plugin.runtimeStatus, 'legacy inferred runtime state must not drive this contract').toBeUndefined();
  return plugin as PluginState;
}

function expectJavaState(plugin: PluginState, expectedEnabled: boolean): void {
  expect(plugin.enabled, 'TS compatibility enabled field').toBe(expectedEnabled);
  expect(plugin.desiredEnabled, 'Java desired state').toBe(expectedEnabled);
  expect(plugin.active, 'Java actual activation').toBe(expectedEnabled);
  expect(plugin.loaded, 'Java package load state follows desired enablement').toBe(expectedEnabled);
  expect(plugin.activationStatus, 'Java activation status').toBe(
    expectedEnabled ? 'active' : 'inactive',
  );
  expect(plugin.toolNames.includes(pluginTool), 'Java actual plugin tools').toBe(expectedEnabled);
}

async function expectPluginUi(page: Page, plugin: PluginState): Promise<void> {
  await openPlugins(page);
  const card = page.getByText(pluginId, { exact: true }).locator('xpath=ancestor::div[3]');
  await expect(card.getByText(`配置期望：${plugin.desiredEnabled ? '启用' : '禁用'}`, {
    exact: true,
  })).toBeVisible();
  await expect(card.getByText(
    `Java 运行：${plugin.active ? '已激活' : '未激活'}`,
    { exact: true },
  )).toBeVisible();
  await expect(card.getByText(
    `Java 插件包：${plugin.loaded ? '已加载' : '未加载'}`,
    { exact: true },
  )).toBeVisible();
  await expect(card.getByText(`Java 运行代次：${plugin.generation}`, { exact: true })).toBeVisible();
  await expect(card.getByText(
    `Java 实际工具：${plugin.active ? pluginTool : '无'}`,
    { exact: true },
  )).toBeVisible();
}

async function expectPersistentContract(
  page: Page,
  request: APIRequestContext,
  expectedEnabled: boolean,
  label: string,
  testInfo: TestInfo,
): Promise<PluginState> {
  let beforeReload: PluginState | undefined;
  await expect.poll(async () => {
    beforeReload = await readPlugin(request);
    try {
      expectJavaState(beforeReload, expectedEnabled);
      return true;
    } catch {
      return false;
    }
  }, { timeout: 30_000 }).toBe(true);
  expectJavaState(beforeReload!, expectedEnabled);
  await expectPluginUi(page, beforeReload!);

  await page.reload();
  const afterReload = await readPlugin(request);
  expectJavaState(afterReload, expectedEnabled);
  expect(afterReload.generation).toBe(beforeReload!.generation);
  await expectPluginUi(page, afterReload);
  await page.screenshot({
    path: testInfo.outputPath(`${label}.png`),
    fullPage: true,
  });
  await writeFile(
    testInfo.outputPath(`${label}.json`),
    `${JSON.stringify({ beforeReload, afterReload }, null, 2)}\n`,
    'utf8',
  );
  return afterReload;
}

test('remote plugin toggles reflect real Java activation and survive browser refresh', async ({
  page,
  request,
}, testInfo) => {
  test.setTimeout(5 * 60 * 1000);
  const consoleErrors: string[] = [];
  const pageErrors: string[] = [];
  const actions: unknown[] = [];
  let initialEnabled: boolean | undefined;
  let cleanupError: string | undefined;

  page.on('console', (message) => {
    if (message.type() === 'error') { consoleErrors.push(message.text()); }
  });
  page.on('pageerror', (error) => pageErrors.push(error.stack ?? error.message));

  async function toggle(expectedEnabled: boolean, label: string): Promise<void> {
    const action = expectedEnabled ? 'enable' : 'disable';
    const before = await readPlugin(request);
    await openPlugins(page);
    const switchName = `${expectedEnabled ? '启用' : '禁用'} ${pluginId}`;
    const [response] = await Promise.all([
      page.waitForResponse((candidate) =>
        candidate.url().endsWith(`/api/plugins/plugins/${pluginId}/${action}`)
        && candidate.request().method() === 'POST'),
      page.getByRole('switch', { name: switchName, exact: true }).click(),
    ]);
    const body = await readJson(response);
    expect(body.pluginId).toBe(pluginId);
    expect(body.enabled).toBe(expectedEnabled);
    expect(body.desiredEnabled).toBe(expectedEnabled);
    expect(body.active).toBe(expectedEnabled);
    expect(body.activationStatus).toBe(expectedEnabled ? 'active' : 'inactive');
    expect(body.activation, 'legacy pending activation must not be returned').toBeUndefined();
    const persisted = await expectPersistentContract(
      page,
      request,
      expectedEnabled,
      label,
      testInfo,
    );
    actions.push({
      label,
      action,
      status: response.status(),
      body,
      beforeGeneration: before.generation,
      afterGeneration: persisted.generation,
      refreshPersistenceVerified: true,
      javaActivationVerified: true,
    });
  }

  try {
    const initial = await readPlugin(request);
    initialEnabled = initial.desiredEnabled;
    expectJavaState(initial, initialEnabled);
    await page.goto('/');
    await toggle(!initialEnabled, `01-${initialEnabled ? 'disable' : 'enable'}`);
    await toggle(initialEnabled, `02-${initialEnabled ? 'enable' : 'disable'}-restore`);
    expect(consoleErrors).toEqual([]);
    expect(pageErrors).toEqual([]);
  } finally {
    try {
      if (initialEnabled !== undefined) {
        const current = await readPlugin(request);
        if (current.desiredEnabled !== initialEnabled) {
          const action = initialEnabled ? 'enable' : 'disable';
          await readJson(await request.post(`/api/plugins/plugins/${pluginId}/${action}`));
        }
        expectJavaState(await readPlugin(request), initialEnabled);
      }
    } catch (error) {
      cleanupError = error instanceof Error ? error.stack ?? error.message : String(error);
    }
    await writeFile(
      testInfo.outputPath('summary.json'),
      `${JSON.stringify({
        pluginId,
        initialEnabled,
        actions,
        consoleErrors,
        pageErrors,
        cleanupError,
        scope: 'Java desired state, actual activation, loaded package, actual tools, generation and browser persistence',
      }, null, 2)}\n`,
      'utf8',
    );
  }
});
