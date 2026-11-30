import { randomUUID } from 'node:crypto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { AgentEngineClient, normalizeRemoteSsePayload } from '../agent-engine-client.js';

const setting = vi.hoisted(() => vi.fn());
vi.mock('../../../../store/repos/index.js', () => ({ getRepos: async () => ({ settings: { get: setting } }) }));

describe('migrated remote runtime contract', () => {
  const fetchMock = vi.fn();
  beforeEach(() => {
    setting.mockReset().mockResolvedValue(null);
    fetchMock.mockReset().mockImplementation(async () => new Response(JSON.stringify({ taskId: 'java-task', status: 'completed', output: 'ok' })));
    vi.stubGlobal('fetch', fetchMock);
  });
  afterEach(() => vi.unstubAllGlobals());

  it('builds snapshots on the server and excludes caller supplied snapshots and local execution fields', async () => {
    const credential = randomUUID();
    setting.mockImplementation(async key => {
      if (key === 'agent_settings') {
        return JSON.stringify({ contextWindow: 96000, compactionBuffer: 4000, reservedOutputTokens: 12000 });
      }
      return key === 'mcp_servers' ? JSON.stringify([{
        id: 'synthetic-mcp',
        token: credential,
        authHeaders: { Authorization: `Bearer ${credential}` },
        callTimeoutSeconds: 12.5,
        params: { region: 'cn-test', nested: { retries: 2 } },
      }]) : JSON.stringify([{ id: 'hook-1' }]);
    });
    const client = new AgentEngineClient('http://synthetic-java', 1000, 'synthetic-engine-secret');
    await client.runSingle({ input: 'test', sessionId: 'session', tenantId: 'trusted-tenant', teamId: 'team', settingsRef: 'settings-ref', sessionMemoryRef: 'memory-ref', ...({ runtimeConfig: { tenantId: 'spoofed', mcpServers: ['spoofed'], agentSettings: { contextWindow: 1 } }, contextMessages: ['private-history'], settings: { apiKey: 'private-config' }, taskId: 'ts-private' } as any) });
    const body = JSON.parse(fetchMock.mock.calls[0][1].body);
    expect(body).toMatchObject({ teamId: 'team', settingsRef: 'settings-ref', sessionMemoryRef: 'memory-ref', runtimeConfig: { version: 1, tenantId: 'trusted-tenant', sessionId: 'session', agentSettings: { contextWindow: 96000, compactionBuffer: 4000, reservedOutputTokens: 12000 }, mcpServers: [{
      id: 'synthetic-mcp',
      token: credential,
      authHeaders: { Authorization: `Bearer ${credential}` },
      callTimeoutSeconds: 12.5,
      params: { region: 'cn-test', nested: { retries: 2 } },
    }], hooks: [{ id: 'hook-1' }] } });
    expect(body.runtimeConfig.configFingerprint).toMatch(/^[a-f0-9]{64}$/);
    for (const key of ['taskId', 'settings', 'contextMessages', 'onEvent']) expect(body).not.toHaveProperty(key);
    expect(JSON.stringify(await client.runSingle({ input: 'test' }))).not.toContain(credential);
  });

  it('resumes from the Java checkpoint without sending a new runtime snapshot', async () => {
    const client = new AgentEngineClient('http://synthetic-java', 1000, 'synthetic-engine-secret');
    await client.resumeTask('java-task', 'Allow', 'synthetic-idempotency', 'session', 'trusted-tenant', 'call-1');
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('http://synthetic-java/api/agents/resume/java-task');
    expect(JSON.parse(init.body)).toEqual({ answer: 'Allow', toolCallId: 'call-1' });
    expect(JSON.parse(init.body)).not.toHaveProperty('runtimeConfig');
    expect(setting).not.toHaveBeenCalled();
  });

  it('uses stable fingerprints until actual server configuration changes', async () => {
    const client = new AgentEngineClient('http://synthetic-java', 1000);
    await client.runSingle({ input: 'one' }); await client.runSingle({ input: 'two' });
    const fingerprint = (index:number) => JSON.parse(fetchMock.mock.calls[index][1].body).runtimeConfig.configFingerprint;
    expect(fingerprint(0)).toBe(fingerprint(1));
    expect(JSON.parse(fetchMock.mock.calls[0][1].body).runtimeConfig).not.toHaveProperty('agentSettings');
    setting.mockImplementation(async key => key === 'mcp_servers' ? '[{"id":"changed"}]' : null);
    await client.runSingle({ input: 'three' }); expect(fingerprint(2)).not.toBe(fingerprint(1));
  });

  it('merges saved agent settings with defaults and fingerprints their effective values', async () => {
    setting.mockImplementation(async key => key === 'agent_settings'
      ? JSON.stringify({ contextWindow: 128000 }) : null);
    const client = new AgentEngineClient('http://synthetic-java', 1000);
    await client.runSingle({ input: 'one' });
    const first = JSON.parse(fetchMock.mock.calls[0][1].body).runtimeConfig;
    expect(first.agentSettings).toMatchObject({
      contextWindow: 128000,
      compactionBuffer: 13000,
      reservedOutputTokens: 20000,
      maxTurns: -1,
      outputTokenBudget: 32768,
    });
    setting.mockImplementation(async key => key === 'agent_settings'
      ? JSON.stringify({ contextWindow: 64000 }) : null);
    await client.runSingle({ input: 'two' });
    const second = JSON.parse(fetchMock.mock.calls[1][1].body).runtimeConfig;
    expect(second.agentSettings.contextWindow).toBe(64000);
    expect(second.configFingerprint).not.toBe(first.configFingerprint);
  });

  it.each([
    ['not-json', 'agent_settings contains invalid JSON'],
    ['[]', 'agent_settings must contain a JSON object'],
  ])('rejects invalid agent settings before calling Java', async (raw, message) => {
    setting.mockImplementation(async key => key === 'agent_settings' ? raw : null);
    await expect(new AgentEngineClient().runSingle({ input: 'test' })).rejects.toThrow(message);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('rejects malformed configuration before calling Java without returning its raw contents', async () => {
    setting.mockResolvedValue('synthetic-private-invalid-json');
    await expect(new AgentEngineClient().runSingle({ input: 'test' })).rejects.toThrow('mcp_servers contains invalid JSON');
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('preserves envelope event identity, push subtype, permission fields and Java resume cursor', () => {
    expect(normalizeRemoteSsePayload({ event: 'workflow_event', id: 'java-5', data: '' }, { type: 'workflow_agent_start', agentId: 'agent' })).toMatchObject({ type: 'workflow_agent_start', agentId: 'agent', sseId: 'java-5' });
    expect(normalizeRemoteSsePayload({ event: 'push_content', data: '' }, { type: 'markdown', data: 'synthetic-card' })).toMatchObject({ type: 'push_content', pushType: 'markdown' });
    expect(normalizeRemoteSsePayload({ event: 'agent_event', data: '' }, { type: 'ask_user', kind: 'permission_confirm', toolCallId: 'call', options: [{ label: 'Allow' }] })).toMatchObject({ type: 'ask_user', kind: 'permission_confirm', toolCallId: 'call', options: [{ label: 'Allow' }] });
  });

  it('normalizes latest readiness and retains plugin skill filtering with either response shape', async () => {
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ status: 'ready', components: { pg: 'up', model: 'up', media: 'up', toolRegistry: 'up' } })));
    const client = new AgentEngineClient('http://synthetic-java');
    await expect(client.readyCheck()).resolves.toEqual({ ready: true, db: true, model: true, media: true, toolRegistry: true });
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ skills: [{ id: 'skill' }] })));
    await expect(client.listSkills('plugin/a')).resolves.toEqual([{
      id: 'skill',
      name: 'skill',
      version: '0.0.1',
      loaded: true,
    }]);
    expect(fetchMock.mock.calls[1][0]).toBe('http://synthetic-java/api/agents/skills?pluginId=plugin%2Fa');
  });

  it('accepts nested result envelopes and retains complete-frame output when done contains only status', async () => {
    const client = new AgentEngineClient('http://synthetic-java');
    const consume = async () => { const stream=client.runStream({input:'synthetic'}); while(true){const next=await stream.next();if(next.done)return next.value;} };
    fetchMock.mockResolvedValueOnce(new Response('event: agent_result\ndata: {"result":{"taskId":"nested","status":"completed","output":"nested result"}}\n\n'));
    await expect(consume()).resolves.toMatchObject({taskId:'nested',output:'nested result'});
    fetchMock.mockResolvedValueOnce(new Response('event: complete\ndata: {"taskId":"completion","output":"final text","usage":{"inputTokens":2,"outputTokens":3}}\n\nevent: done\ndata: {"taskId":"completion","status":"completed"}\n\n'));
    await expect(consume()).resolves.toMatchObject({taskId:'completion',status:'completed',output:'final text',usage:{inputTokens:2,outputTokens:3}});
  });

  it('forwards trusted provider reload identity and protects the engine secret', async () => {
    const client = new AgentEngineClient('http://synthetic-java', 1000, 'synthetic-engine-secret');
    const headers = new Headers({ 'X-Da-Tenant-Id': 'trusted-tenant', 'X-Da-User-Id': 'trusted-user', 'x-da-auth-user': 'v1:synthetic', 'X-Engine-Secret': 'spoof', Authorization: 'synthetic-private' });
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ accepted: true })));
    await expect(client.reloadConfig('providers', headers)).resolves.toMatchObject({ reloaded: true });
    for (const [, init] of fetchMock.mock.calls) {
      const sent = new Headers(init.headers);
      expect(sent.get('X-Da-Tenant-Id')).toBe('trusted-tenant');
      expect(sent.get('X-Da-User-Id')).toBe('trusted-user');
      expect(sent.get('X-Engine-Secret')).toBe('synthetic-engine-secret');
      expect(sent.has('authorization')).toBe(false);
    }
    expect(new URL(fetchMock.mock.calls[0][0] as string).pathname).toBe('/api/agents/internal/model-config/reload');
    expect(JSON.parse(fetchMock.mock.calls[0][1].body).key).toBe('providers');
  });

  it('does not claim a Java reload for snapshot-scoped settings', async () => {
    await expect(new AgentEngineClient('http://synthetic-java').reloadConfig('runtime')).resolves.toMatchObject({
      reloaded: false,
      scope: 'runtime',
    });
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
