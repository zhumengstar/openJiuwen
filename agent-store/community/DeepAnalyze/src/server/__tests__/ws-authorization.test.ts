import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const mock = vi.hoisted(() => ({ kb: new Map<string, string>(), session: new Map<string, string>(), workflow: new Map<string, string>() }));
vi.mock('../../store/repos/index.js', () => ({ getRepos: async () => ({
  forTenant: (tenant: string) => ({
    knowledgeBase: { get: async (id: string) => mock.kb.get(id) === tenant ? { id } : null },
    session: { get: async (id: string) => mock.session.get(id) === tenant ? { id } : null },
  }),
  workflow: { get: async (id: string) => mock.workflow.has(id) ? { sessionId: mock.workflow.get(id) } : null },
}) }));

import { broadcastToKb, getConnectedClientCount, handleClose, handleMessage, handleOpen } from '../ws.js';
import type { WsPrincipal } from '../ws-auth.js';

const sockets: WebSocket[] = [];
function connect(tenant: string, expiresAt = Date.now() + 60_000) {
  const ws = { send: vi.fn(), close: vi.fn() } as unknown as WebSocket;
  const principal: WsPrincipal = { user: { id: 'synthetic', name: 'synthetic', source: 'hub', orgId: tenant }, tenantId: tenant, expiresAt };
  sockets.push(ws); handleOpen(ws, principal); return ws;
}
const settle = () => new Promise(resolve => setTimeout(resolve, 0));
beforeEach(() => { mock.kb.clear(); mock.session.clear(); mock.workflow.clear(); });
afterEach(() => { for (const ws of sockets.splice(0)) { handleClose(ws); } vi.useRealTimers(); });

describe('WS object authorization', () => {
  it('rejects principal-free connections and expires idle connections', async () => {
    const bare = { close: vi.fn() } as unknown as WebSocket;
    handleOpen(bare, undefined!);
    expect(bare.close).toHaveBeenCalledWith(4001, 'Authentication required');
    vi.useFakeTimers();
    const ws = connect('tenant-a', Date.now() + 10);
    await vi.advanceTimersByTimeAsync(11);
    expect(ws.close).toHaveBeenCalledWith(4001, 'Authentication expired');
    expect(getConnectedClientCount()).toBe(0);
  });
  it('only delivers KB events to an owned subscription and rechecks revoked ownership', async () => {
    mock.kb.set('kb-a', 'tenant-a'); mock.kb.set('kb-b', 'tenant-b');
    const a = connect('tenant-a'); const b = connect('tenant-b');
    const subscription = JSON.stringify({ type: 'subscribe', kbIds: ['kb-a', 'kb-b'] });
    await handleMessage(a, subscription); await handleMessage(b, subscription);
    await broadcastToKb('kb-a', { type: 'doc_ready', kbId: 'kb-a', docId: 'doc-a', filename: 'synthetic.txt' });
    expect(a.send).toHaveBeenCalledTimes(1); expect(b.send).not.toHaveBeenCalled();
    mock.kb.set('kb-a', 'tenant-b');
    await broadcastToKb('kb-a', { type: 'doc_ready', kbId: 'kb-a', docId: 'doc-a', filename: 'synthetic.txt' });
    expect(a.send).toHaveBeenCalledTimes(1);
  });
  it('checks workflow session ownership both at subscription and delivery', async () => {
    mock.session.set('session-a', 'tenant-a'); mock.workflow.set('wf-a', 'session-a');
    const a = connect('tenant-a'); const b = connect('tenant-b');
    const subscription = JSON.stringify({ type: 'subscribe_workflow', workflowIds: ['wf-a'] });
    await handleMessage(a, subscription); await handleMessage(b, subscription);
    globalThis.__workflowEvents!.emit('workflow', { type: 'workflow_complete', workflowId: 'wf-a' });
    await settle();
    expect(a.send).toHaveBeenCalledTimes(1); expect(b.send).not.toHaveBeenCalled();
    mock.session.delete('session-a');
    globalThis.__workflowEvents!.emit('workflow', { type: 'workflow_complete', workflowId: 'wf-a' });
    await settle(); expect(a.send).toHaveBeenCalledTimes(1);
  });
  it('does not deliver queued events after unsubscribe or disconnect', async () => {
    mock.kb.set('kb-a', 'tenant-a');
    const ws = connect('tenant-a');
    await handleMessage(ws, JSON.stringify({ type: 'subscribe', kbIds: ['kb-a'] }));
    await handleMessage(ws, JSON.stringify({ type: 'unsubscribe', kbIds: ['kb-a'] }));
    await broadcastToKb('kb-a', { type: 'doc_error', kbId: 'kb-a', docId: 'doc-a', error: 'synthetic' });
    handleClose(ws);
    expect(ws.send).not.toHaveBeenCalled();
  });
});
