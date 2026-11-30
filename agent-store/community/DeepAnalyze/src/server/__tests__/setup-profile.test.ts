import { afterEach, describe, expect, it, vi } from 'vitest';
import { Hono } from 'hono';
import { checkRemoteReadiness, remotePolicy } from '../remote-readiness.js';
import { createReadinessRoutes, setupExecutionGuard, setupRequestAllowed } from '../setup-profile.js';
import { consumeWsTicket, issueWsTicket } from '../ws-auth.js';

afterEach(() => vi.unstubAllEnvs());
describe('explicit setup control plane', () => {
  it('starts without remote configuration but never reports execution ready or probes dependencies', async () => {
    const request = vi.fn();
    await expect(checkRemoteReadiness(remotePolicy({ DA_REMOTE_PROFILE: 'setup' }), request)).resolves.toMatchObject({
      status: 'not_ready', profile: 'setup', mode: 'setup-control-only',
    });
    expect(request).not.toHaveBeenCalled();
    vi.stubEnv('DA_REMOTE_PROFILE', 'setup');
    const ready = new Hono().route('/api/ready', createReadinessRoutes());
    const response = await ready.request('/api/ready');
    expect(response.status).toBe(503);
    expect(await response.json()).toMatchObject({ mode: 'setup-control-only' });
  });
  it('retains actual wizard and provider/module management requests', () => {
    for (const [method, path] of [
      ['GET', '/api/auth/mode'], ['POST', '/api/auth/setup'], ['GET', '/api/setup/state'],
      ['GET', '/api/setup/environment'], ['POST', '/api/setup/complete'], ['POST', '/api/setup/download'],
      ['GET', '/api/modules/gpu'], ['GET', '/api/modules/first-run-status'], ['PUT', '/api/modules/mineru/config'],
      ['POST', '/api/modules/embedding/install'], ['PUT', '/api/settings/providers/synthetic-provider'],
      ['PUT', '/api/settings/defaults'], ['GET', '/'], ['GET', '/assets/app.js'],
    ]) { expect(setupRequestAllowed(method, path), `${method} ${path}`).toBe(true); }
  });
  it('blocks execution before a proxy or lazy handler has any side effect', async () => {
    vi.stubEnv('DA_REMOTE_PROFILE', 'setup');
    let delegated = 0;
    const app = new Hono(); app.use('*', setupExecutionGuard);
    app.all('*', c => { delegated++; return c.json({ executed: true }); });
    for (const path of ['/api/agents/run', '/api/chat', '/api/cron/manual', '/api/knowledge/kbs/demo/reindex',
      '/api/knowledge/upload', '/api/knowledge/demo/preprocess', '/api/search', '/api/search-test',
      '/api/agent-skills', '/api/ws-ticket', '/api/settings/hooks', '/api/settings/evolution',
      '/api/settings/key/arbitrary', '/api/settings/hub/connect', '/api/worker/run', '/ws']) {
      expect((await app.request(path, { method: 'POST' })).status, path).toBe(503);
    }
    expect(delegated).toBe(0);
    expect((await app.request('/api/setup/state')).status).toBe(200);
    expect(delegated).toBe(1);
  });
  it('does not auto-transition after setup completion or issue websocket capabilities', () => {
    vi.stubEnv('DA_REMOTE_PROFILE', 'setup');
    expect(issueWsTicket({ id: 'synthetic-user', name: 'Synthetic', source: 'local' }, 'http://localhost:3000')).toBeNull();
    expect(consumeWsTicket(new Request('http://localhost:21000/ws?ticket=synthetic'))).toBeNull();
    expect(remotePolicy({ DA_REMOTE_PROFILE: 'setup' }).profile).toBe('setup');
  });
});
