import { authHeaders } from '../api/client.js';

export async function authenticatedWsUrl(rawUrl: string): Promise<string> {
  const target = new URL(rawUrl, window.location.href);
  const expectedProtocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  if (target.host !== window.location.host || target.protocol !== expectedProtocol || target.pathname !== '/ws') {
    throw new Error('WebSocket must use the same origin /ws endpoint');
  }
  const response = await fetch('/api/ws-ticket', {
    method: 'POST', headers: authHeaders(), credentials: 'same-origin', cache: 'no-store',
  });
  if (!response.ok) { throw new Error('WebSocket authentication unavailable'); }
  const data = await response.json();
  if (typeof data.ticket !== 'string' || !data.ticket) { throw new Error('Invalid WebSocket ticket'); }
  target.search = '';
  target.searchParams.set('ticket', data.ticket);
  return target.toString();
}
