import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
const fixtures = vi.hoisted(() => ({ engine: vi.fn(), repo: vi.fn(), save: vi.fn(), persist: vi.fn(), reindex: vi.fn() }));
vi.mock('../middleware/auth.js', () => ({ getAuthMode: () => 'none',
  authMiddleware: async (c: { set(name: string, value: unknown): void }, next: () => Promise<void>) => {
    c.set('user', { id: 'synthetic-user', orgId: 'tenant-a', source: 'local' }); await next();
  },
}));
vi.mock('../../store/repos/index.js', () => ({ getRepos: fixtures.repo }));
vi.mock('../../services/agent/engine/agent-engine-factory.js', () => ({ getAgentEngine: fixtures.engine }));
vi.mock('../../services/embedding-reindex.js', () => ({ reindexAllEmbeddings: fixtures.reindex }));
vi.mock('../../setup/wizard.js', () => ({
  isSetupComplete: () => false, runWizard: () => ({ envVars: {}, configYaml: '' }), saveConfig: fixtures.save,
}));
import { createApp } from '../app.js';
beforeEach(() => {
  vi.stubEnv('DA_REMOTE_PROFILE', 'setup'); vi.clearAllMocks();
  fixtures.save.mockResolvedValue(undefined);
  fixtures.repo.mockResolvedValue({ settings: {
    get: async () => null,
    getProviderSettings: async () => ({ providers: [{ id: 'synthetic-provider', enabled: true, endpoint: 'http://localhost', apiKey: '' }], defaults: { embedding: '' } }),
    saveProviderSettings: fixtures.persist,
  } });
});
afterEach(() => { vi.unstubAllEnvs(); vi.unstubAllGlobals(); });
describe('assembled setup app retains wizard without executing tasks', () => {
  it('blocks before proxy/lazy initialization and remains blocked after completing setup', async () => {
    const remote = vi.fn(); vi.stubGlobal('fetch', remote);
    const app = await createApp();
    expect((await app.request('/api/setup/state')).status).toBe(200);
    for (const path of ['/api/agents/run-stream', '/api/knowledge/kbs/demo/reindex', '/api/cron/jobs/demo/run', '/api/search']) {
      expect((await app.request(path, { method: 'POST' })).status, path).toBe(503);
    }
    expect((await app.request('/api/setup/complete', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'personal', authChoice: 'none' }) })).status).toBe(200);
    expect(fixtures.save).toHaveBeenCalledOnce();
    expect((await app.request('/api/agents/run-stream', { method: 'POST' })).status).toBe(503);
    expect(fixtures.engine).not.toHaveBeenCalled();
    expect(remote).not.toHaveBeenCalled();
    expect(fixtures.repo).not.toHaveBeenCalled();
  });
  it('saves provider defaults without starting local or remote embedding reindex', async () => {
    const remote = vi.fn(); vi.stubGlobal('fetch', remote);
    const app = await createApp();
    const response = await app.request('/api/settings/defaults', { method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ embedding: 'synthetic-provider' }) });
    expect(response.status).toBe(200);
    expect(fixtures.persist).toHaveBeenCalledOnce();
    await vi.dynamicImportSettled();
    expect(fixtures.reindex).not.toHaveBeenCalled();
    expect(remote).not.toHaveBeenCalled();
    expect(fixtures.engine).not.toHaveBeenCalled();
  });
});
