import { describe, expect, it, vi } from 'vitest';
import { checkRemoteReadiness, engineReady, remotePolicy } from '../remote-readiness.js';

const env = { AGENT_ENGINE_URL: 'http://java.example.com', AGENT_ENGINE_SECRET: 'synthetic-engine',
  KNOWLEDGE_SERVICE_URL: 'http://knowledge.example.com', KNOWLEDGE_SERVICE_SECRET: 'synthetic-knowledge',
  TOOL_PLATFORM_URL: 'http://platform.example.com', TOOL_PLATFORM_DELEGATION_SECRET: 'synthetic-delegation-credential-0001' };
const tool = (name: string, metadata: Record<string, unknown> = {}) => ({ name, ...metadata });
function responses(overrides: Record<string, unknown> = {}) {
  const payloads: Record<string, unknown> = {
    '/ready': { status: 'ready', requiredFailures: [] },
    '/api/agents/tools': [tool('reprocess_document'), tool('cron_create')],
    '/readyz': { status: 'ok' },
    ...overrides,
  };
  return vi.fn(async (url: string | URL | Request) => Response.json(payloads[new URL(String(url)).pathname]));
}
describe('remote production profile gates', () => {
  it('requires explicit URLs, credentials and valid profile without leaking URL credentials', () => {
    expect(() => remotePolicy({})).toThrow('java');
    expect(() => remotePolicy({ ...env, DA_REMOTE_PROFILE: 'local' })).toThrow('profile');
    expect(() => remotePolicy({ ...env, KNOWLEDGE_SERVICE_URL: '' })).toThrow('knowledge');
    expect(() => remotePolicy({ ...env, AGENT_ENGINE_SECRET: '' })).toThrow('credential');
    expect(() => remotePolicy({ ...env, AGENT_ENGINE_URL: 'https://synthetic:secret@example.com' })).toThrow('without credentials');
  });
  it('accepts explicitly chat-only deployments without knowledge services', async () => {
    const policy = remotePolicy({ DA_REMOTE_PROFILE: 'chat', AGENT_ENGINE_URL: env.AGENT_ENGINE_URL, AGENT_ENGINE_SECRET: 'synthetic' });
    const request = responses({ '/api/agents/tools': [] });
    await expect(checkRemoteReadiness(policy, request)).resolves.toMatchObject({ profile: 'chat' });
    expect(request).toHaveBeenCalledTimes(1);
  });
  it('does not treat arbitrary HTTP 200 JSON as ready', () => {
    expect(engineReady({})).toBe(false);
    expect(engineReady({ status: 'not_ready', ready: true })).toBe(false);
    expect(engineReady({ status: 'ready', ready: false })).toBe(false);
    expect(engineReady({ status: 'ready', requiredFailures: ['toolServices.knowledge-service'] })).toBe(false);
  });
  it('parses bare and wrapped tool catalogs without requiring extra provenance fields', async () => {
    const request = responses();
    await expect(checkRemoteReadiness(remotePolicy(env), request)).resolves.toMatchObject({
      status: 'ready', unverified: ['modelInvocation', 'sharedVolumeContent', 'externalDelivery'],
    });
    const calls = request.mock.calls as unknown as [string, RequestInit][];
    expect(calls.every(([, init]) => init.redirect === 'error')).toBe(true);
    expect(calls.find(([url]) => url.includes('platform.'))?.[1].headers).not.toHaveProperty('X-Knowledge-Service-Secret');
    await expect(checkRemoteReadiness(remotePolicy(env), responses({
      '/api/agents/tools': { tools: [tool('reprocess_document', { deferred: true, readOnly: true }), tool('cron_create')] },
    }))).resolves.toMatchObject({ status: 'ready' });
  });
  it('keeps readiness on deployed contracts and does not probe unilateral capability endpoints', async () => {
    const request = responses();
    await expect(checkRemoteReadiness(remotePolicy(env), request)).resolves.toMatchObject({ status: 'ready' });
    const paths = (request.mock.calls as unknown as [string, RequestInit][])
      .map(([url]) => new URL(String(url)).pathname);
    expect(paths).toEqual(['/ready', '/api/agents/tools', '/readyz']);
    expect(paths).not.toContain('/api/knowledge/capabilities');
    expect(paths).not.toContain('/api/agents/capabilities');
    expect(paths).not.toContain('/v1/delegation/capabilities');
  });
  it('rejects unknown structures, invalid names and missing required tools', async () => {
    await expect(checkRemoteReadiness(remotePolicy(env), responses({ '/api/agents/tools': {} }))).rejects.toThrow('catalog');
    await expect(checkRemoteReadiness(remotePolicy(env), responses({ '/api/agents/tools': ['reprocess_document'] }))).rejects.toThrow('not an object');
    await expect(checkRemoteReadiness(remotePolicy(env), responses({ '/api/agents/tools': [{ unexpected: true }] }))).rejects.toThrow('valid name');
    await expect(checkRemoteReadiness(remotePolicy(env), responses({ '/api/agents/tools': [tool('reprocess_document')] }))).rejects.toThrow('cron_create is missing');
    await expect(checkRemoteReadiness(remotePolicy(env), responses({ '/readyz': { status: 'degraded' } }))).rejects.toThrow('platform');
  });
  it('rejects duplicate tools and does not echo remote errors', async () => {
    await expect(checkRemoteReadiness(remotePolicy(env), responses({
      '/api/agents/tools': [tool('same'), tool('same')],
    }))).rejects.toThrow('duplicate');
    await expect(checkRemoteReadiness(remotePolicy(env), vi.fn(async () => new Response('sensitive upstream body', { status: 503 })))).rejects.toThrow('HTTP 503');
    await expect(checkRemoteReadiness(remotePolicy(env), vi.fn(async () => new Response('', { status: 401 })))).rejects.toThrow('authentication');
  });
});
