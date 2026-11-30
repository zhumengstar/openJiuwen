import { afterEach, describe, expect, it, vi } from 'vitest';
import { Hono } from 'hono';
import { allowedWsOrigin, consumeWsTicket, createWsTicketRoutes, issueWsTicket } from '../ws-auth.js';

const user = { id: 'synthetic-user-a', name: 'synthetic', source: 'hub' as const, orgId: 'tenant-a' };
const request = (ticket: string, origin = 'http://localhost:3000') => new Request(`http://localhost:21000/ws?ticket=${ticket}`, { headers: { origin } });
afterEach(() => { vi.unstubAllEnvs(); vi.useRealTimers(); });

describe('WS handshake tickets', () => {
  it('binds a single-use ticket to a frozen authenticated principal', () => {
    const mutable = { ...user };
    const ticket = issueWsTicket(mutable, 'http://localhost:3000')!;
    mutable.orgId = 'tenant-b';
    const principal = consumeWsTicket(request(ticket))!;
    expect(principal.tenantId).toBe('tenant-a');
    expect(Object.isFrozen(principal.user)).toBe(true);
    expect(consumeWsTicket(request(ticket))).toBeNull();
  });
  it('rejects missing, expired, wrong-origin and replayed tickets', () => {
    expect(consumeWsTicket(request('missing'))).toBeNull();
    const expired = issueWsTicket(user, 'http://localhost:3000', 100)!;
    expect(consumeWsTicket(request(expired), 30_100)).toBeNull();
    const wrong = issueWsTicket(user, 'http://localhost:3000')!;
    expect(consumeWsTicket(request(wrong, 'https://example.com'))).toBeNull();
    expect(consumeWsTicket(request(wrong))).toBeNull();
  });
  it('accepts only same-origin, loopback development or explicitly configured public origins', () => {
    expect(allowedWsOrigin(null, 'http://localhost:21000/ws')).toBe(false);
    expect(allowedWsOrigin('null', 'http://localhost:21000/ws')).toBe(false);
    expect(allowedWsOrigin('https://example.com', 'http://localhost:21000/ws')).toBe(false);
    vi.stubEnv('DA_WS_ALLOWED_ORIGINS', 'https://example.com');
    expect(allowedWsOrigin('https://example.com', 'http://localhost:21000/ws')).toBe(true);
    expect(allowedWsOrigin('https://example.com/path', 'http://localhost:21000/ws')).toBe(false);
  });
  it('does not issue tickets without an authenticated principal or for a foreign origin', async () => {
    const app = new Hono();
    app.route('/api/ws-ticket', createWsTicketRoutes());
    expect((await app.request('http://localhost:21000/api/ws-ticket', { method: 'POST', headers: { origin: 'https://example.com' } })).status).toBe(403);
    expect((await app.request('http://localhost:21000/api/ws-ticket', { method: 'POST', headers: { origin: 'http://localhost:3000' } })).status).toBe(503);
  });
});
