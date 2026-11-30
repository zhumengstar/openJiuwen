import { afterEach, describe, expect, it, vi } from 'vitest';
import { authenticatedWsUrl } from './ws-ticket.js';

afterEach(() => { vi.unstubAllGlobals(); localStorage.clear(); });
describe('WebSocket ticket client', () => {
  it('uses authenticated same-origin POST and gets a fresh ticket for each reconnect', async () => {
    localStorage.setItem('da_access_token', 'synthetic-token');
    const fetcher = vi.fn().mockResolvedValueOnce({ ok: true, json: async () => ({ ticket: 'synthetic-first' }) })
      .mockResolvedValueOnce({ ok: true, json: async () => ({ ticket: 'synthetic-second' }) });
    vi.stubGlobal('fetch', fetcher);
    const base = `ws://${window.location.host}/ws`;
    expect(await authenticatedWsUrl(base)).toBe(`${base}?ticket=synthetic-first`);
    expect(await authenticatedWsUrl(base)).toBe(`${base}?ticket=synthetic-second`);
    expect(fetcher).toHaveBeenCalledWith('/api/ws-ticket', expect.objectContaining({ method: 'POST', credentials: 'same-origin', headers: { Authorization: 'Bearer synthetic-token' } }));
  });
  it('never sends tickets or access tokens to an external WS endpoint', async () => {
    const fetcher = vi.fn(); vi.stubGlobal('fetch', fetcher);
    await expect(authenticatedWsUrl('wss://example.com/ws')).rejects.toThrow('same origin');
    expect(fetcher).not.toHaveBeenCalled();
  });
  it('does not open a socket after authentication failure or malformed ticket', async () => {
    const fetcher = vi.fn().mockResolvedValueOnce({ ok: false }).mockResolvedValueOnce({ ok: true, json: async () => ({}) });
    vi.stubGlobal('fetch', fetcher);
    await expect(authenticatedWsUrl(`ws://${window.location.host}/ws`)).rejects.toThrow('authentication');
    await expect(authenticatedWsUrl(`ws://${window.location.host}/ws`)).rejects.toThrow('ticket');
  });
});
