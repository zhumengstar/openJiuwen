import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { zipSync } from 'fflate';
import { Hono } from 'hono';
import {
  createPluginRoutes,
  MAX_PLUGIN_UPLOAD_REQUEST_BYTES,
} from '../src/server/routes/plugins.js';
import {
  AGENT_ENGINE_ERROR_CODES,
  AgentEngineError,
} from '../src/services/agent/engine/agent-engine-errors.js';
import { RemoteAgentEngine } from '../src/services/agent/engine/remote-agent-engine.js';

const javaPlugin = {
  pluginId: 'http-uploaded-plugin', name: 'http-uploaded-plugin', version: '1.0.0',
  desiredEnabled: true, enabled: true, active: true, loaded: true,
  activationStatus: 'active', generation: 4, toolNames: ['uploaded_tool'],
  updatedAt: '2026-11-17T01:00:00Z',
};
const repo = { list: vi.fn(), get: vi.fn(), upsert: vi.fn() };
const skillRepo = {
  create: vi.fn(async () => undefined),
  update: vi.fn(async () => undefined),
  delete: vi.fn(async () => true),
  getByNameAndSource: vi.fn(async () => undefined),
  listBySource: vi.fn(async () => []),
};

vi.mock('../src/services/agent/engine/agent-engine-factory.js', () => ({
  getAgentEngine: vi.fn(),
}));
vi.mock('../src/store/repos/index.js', () => ({
  getRepos: vi.fn(async () => ({
    plugin: repo,
    forTenant: vi.fn(() => ({ agentSkill: skillRepo })),
  })),
}));

const zip = zipSync({
  'plugin.json': new TextEncoder().encode(JSON.stringify({
    name: 'http-uploaded-plugin', version: '1.0.0',
  })),
  'skills/demo/SKILL.md': new TextEncoder().encode('# Uploaded skill'),
});

let root = '';

beforeEach(async () => {
  vi.clearAllMocks();
  repo.list.mockResolvedValue([]);
  repo.get.mockResolvedValue(undefined);
  root = await mkdtemp(join(tmpdir(), 'da-plugin-route-test-'));
  process.env.DEEPANALYZE_PLUGIN_ROOT = root;
});

afterEach(async () => {
  delete process.env.DEEPANALYZE_PLUGIN_ROOT;
  await rm(root, { recursive: true, force: true });
});

describe('real multipart plugin upload', () => {
  it('forwards ZIP bytes to Java and lists the acknowledged runtime state', async () => {
    const engine = Object.create(RemoteAgentEngine.prototype) as any;
    engine.client = {
      installPluginPackage: vi.fn().mockResolvedValue(javaPlugin),
      listPlugins: vi.fn().mockResolvedValue([javaPlugin]),
      reconcileSkills: vi.fn().mockResolvedValue({ rebuilt: 1, removed: 0 }),
    };
    const { getAgentEngine } = await import('../src/services/agent/engine/agent-engine-factory.js');
    vi.mocked(getAgentEngine).mockResolvedValue(engine);
    const app = new Hono();
    app.route('/api/plugins', createPluginRoutes());
    const form = new FormData();
    form.append('file', new File([zip as unknown as BlobPart], 'plugin.zip', { type: 'application/zip' }));

    const uploaded = await app.request('/api/plugins/plugins/upload', { method: 'POST', body: form });
    expect(uploaded.status, await uploaded.clone().text()).toBe(201);
    expect(await uploaded.json()).toEqual({ ...javaPlugin, installed: true });
    expect(engine.client.installPluginPackage).toHaveBeenCalledWith(zip);
    expect(repo.upsert).not.toHaveBeenCalled();

    const listed = await app.request('/api/plugins/plugins');
    expect(listed.status).toBe(200);
    expect(await listed.json()).toEqual({
      plugins: [expect.objectContaining({
        id: 'http-uploaded-plugin', pluginId: 'http-uploaded-plugin',
        active: true, loaded: true, activationStatus: 'active', generation: 4,
      })],
    });
  });

  it('rejects an oversized Content-Length before parsing multipart', async () => {
    const engine = Object.create(RemoteAgentEngine.prototype) as any;
    engine.client = { installPluginPackage: vi.fn() };
    const { getAgentEngine } = await import('../src/services/agent/engine/agent-engine-factory.js');
    vi.mocked(getAgentEngine).mockResolvedValue(engine);
    const app = new Hono();
    app.route('/api/plugins', createPluginRoutes());

    const response = await app.request('/api/plugins/plugins/upload', {
      method: 'POST',
      headers: {
        'Content-Type': 'multipart/form-data; boundary=plugin-test',
        'Content-Length': String(MAX_PLUGIN_UPLOAD_REQUEST_BYTES + 1),
      },
      body: 'not-read',
    });

    expect(response.status).toBe(413);
    expect(await response.json()).toEqual({
      error: '插件上传请求不能超过 33MB', code: 'ENGINE_VALIDATION',
    });
    expect(engine.client.installPluginPackage).not.toHaveBeenCalled();
  });

  it('enforces the same limit for a streamed request without Content-Length', async () => {
    const engine = Object.create(RemoteAgentEngine.prototype) as any;
    engine.client = { installPluginPackage: vi.fn() };
    const { getAgentEngine } = await import('../src/services/agent/engine/agent-engine-factory.js');
    vi.mocked(getAgentEngine).mockResolvedValue(engine);
    const app = new Hono();
    app.route('/api/plugins', createPluginRoutes());
    const chunk = new Uint8Array(1024 * 1024);
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        for (let sent = 0; sent <= MAX_PLUGIN_UPLOAD_REQUEST_BYTES; sent += chunk.length) {
          controller.enqueue(chunk);
        }
        controller.close();
      },
    });

    const response = await app.request('/api/plugins/plugins/upload', {
      method: 'POST',
      headers: { 'Content-Type': 'multipart/form-data; boundary=plugin-test' },
      body,
      duplex: 'half',
    } as RequestInit);

    expect(response.status).toBe(413);
    expect(await response.json()).toMatchObject({ code: 'ENGINE_VALIDATION' });
    expect(engine.client.installPluginPackage).not.toHaveBeenCalled();
  });

  it('returns the Java plugin domain code alongside the shared error code', async () => {
    const engine = Object.create(RemoteAgentEngine.prototype) as any;
    engine.client = {
      installPluginPackage: vi.fn().mockRejectedValue(new AgentEngineError(
        AGENT_ENGINE_ERROR_CODES.validation,
        '插件未产生可运行工具: hello-demo',
        { engineCode: 'PLUGIN_INSTALL_FAILED', httpStatusOverride: 400 },
      )),
    };
    const { getAgentEngine } = await import('../src/services/agent/engine/agent-engine-factory.js');
    vi.mocked(getAgentEngine).mockResolvedValue(engine);
    const app = new Hono();
    app.route('/api/plugins', createPluginRoutes());
    const form = new FormData();
    form.append('file', new File([zip as unknown as BlobPart], 'plugin.zip', { type: 'application/zip' }));

    const response = await app.request('/api/plugins/plugins/upload', { method: 'POST', body: form });

    expect(response.status).toBe(400);
    expect(await response.json()).toEqual({
      error: '插件未产生可运行工具: hello-demo',
      code: 'ENGINE_VALIDATION',
      engineCode: 'PLUGIN_INSTALL_FAILED',
    });
  });
});
