import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { AgentEngineClient, type JavaPluginState } from '../agent-engine-client.js';

vi.mock('../../../../store/repos/index.js', () => ({
  getRepos: vi.fn().mockResolvedValue({ settings: { get: vi.fn().mockResolvedValue(null) } }),
}));

function pluginState(overrides: Partial<JavaPluginState> = {}): JavaPluginState {
  return {
    pluginId: 'demo', name: 'demo', version: '1.0.0', desiredEnabled: true,
    enabled: true, active: true, loaded: true, activationStatus: 'active',
    generation: 2, toolNames: ['demo_tool'], updatedAt: '2026-11-17T01:00:00Z',
    ...overrides,
  };
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status, headers: { 'Content-Type': 'application/json' },
  });
}

describe('AgentEngineClient plugin control plane', () => {
  const originalFetch = globalThis.fetch;
  let fetchMock: ReturnType<typeof vi.fn>;
  let client: AgentEngineClient;

  beforeEach(() => {
    fetchMock = vi.fn();
    globalThis.fetch = fetchMock as unknown as typeof fetch;
    client = new AgentEngineClient('http://localhost:8192', 30000, 'secret');
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
    vi.restoreAllMocks();
  });

  it('forwards ZIP bytes as multipart with an automatic boundary and request ID', async () => {
    fetchMock.mockResolvedValue(jsonResponse(pluginState(), 201));
    const zip = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x00, 0xff, 0x80]);

    await expect(client.installPluginPackage(zip)).resolves.toEqual(pluginState());
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('http://localhost:8192/api/agents/plugins/packages');
    expect(init.method).toBe('POST');
    expect(init.headers['Content-Type']).toBeUndefined();
    expect(init.headers['X-Request-Id']).toMatch(/^[a-f0-9]{32}$/);
    expect(init.body).toBeInstanceOf(FormData);
    const file = (init.body as FormData).get('file');
    expect(file).toBeInstanceOf(File);
    expect((file as File).name).toBe('plugin.zip');
    expect(new Uint8Array(await (file as File).arrayBuffer())).toEqual(zip);
  });

  it('uses the Java list, detail, enablement and delete endpoints', async () => {
    fetchMock
      .mockResolvedValueOnce(jsonResponse([pluginState()]))
      .mockResolvedValueOnce(jsonResponse(pluginState()))
      .mockResolvedValueOnce(jsonResponse(pluginState({ enabled: false, desiredEnabled: false })))
      .mockResolvedValueOnce(jsonResponse({
        pluginId: 'demo', deleted: true, activationStatus: 'not_installed', active: false,
      }));

    await expect(client.listPlugins()).resolves.toEqual([pluginState()]);
    await expect(client.getPlugin('demo/a')).resolves.toEqual(pluginState());
    await expect(client.setPluginEnabled('demo', false)).resolves.toMatchObject({ enabled: false });
    await expect(client.deletePlugin('demo')).resolves.toMatchObject({ deleted: true });

    expect(fetchMock.mock.calls.map(([url]) => new URL(url).pathname)).toEqual([
      '/api/agents/plugins', '/api/agents/plugins/demo%2Fa',
      '/api/agents/plugins/demo/enabled', '/api/agents/plugins/demo',
    ]);
    expect(JSON.parse(fetchMock.mock.calls[2][1].body)).toEqual({ enabled: false });
  });

  it('returns null only for a detail 404', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ error: 'missing' }, 404));
    await expect(client.getPlugin('missing')).resolves.toBeNull();

    fetchMock.mockResolvedValueOnce(jsonResponse({ error: 'missing' }, 404));
    await expect(client.setPluginEnabled('missing', true)).rejects.toMatchObject({
      responseStatus: 404, httpStatus: 404,
    });
  });

  it.each([
    { status: 409, operation: () => client.setPluginEnabled('demo', true) },
    { status: 413, operation: () => client.installPluginPackage(new Uint8Array([1])) },
  ])('preserves plugin mutation HTTP $status', async ({ status, operation }) => {
    fetchMock.mockResolvedValue(jsonResponse({ error: 'plugin mutation rejected' }, status));
    await expect(operation()).rejects.toMatchObject({ responseStatus: status, httpStatus: status });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('preserves a Java plugin domain code without widening the shared code enum', async () => {
    fetchMock.mockResolvedValue(jsonResponse({
      code: 'PLUGIN_INSTALL_FAILED', error: '插件未产生可运行工具: hello-demo',
    }, 400));

    await expect(client.installPluginPackage(new Uint8Array([1]))).rejects.toMatchObject({
      code: 'ENGINE_VALIDATION',
      engineCode: 'PLUGIN_INSTALL_FAILED',
      responseStatus: 400,
      httpStatus: 400,
    });
  });

  it.each([
    { name: 'non-array list', response: jsonResponse({ plugins: [] }), operation: () => client.listPlugins() },
    { name: 'empty install body', response: new Response(null, { status: 201 }), operation: () => client.installPluginPackage(new Uint8Array([1])) },
    { name: 'missing state fields', response: jsonResponse({ pluginId: 'demo' }), operation: () => client.getPlugin('demo') },
    { name: 'false delete result', response: jsonResponse({ pluginId: 'demo', deleted: false, activationStatus: 'active', active: true }), operation: () => client.deletePlugin('demo') },
    { name: 'non-JSON success', response: new Response('not-json', { status: 200 }), operation: () => client.setPluginEnabled('demo', true) },
  ])('rejects an invalid successful response: $name', async ({ response, operation }) => {
    fetchMock.mockResolvedValue(response);
    await expect(operation()).rejects.toMatchObject({
      name: 'AgentEngineError', code: 'ENGINE_INTERNAL',
      engineMessage: expect.stringContaining('Invalid plugin response'),
    });
  });
});
