import { describe, it, expect, vi } from 'vitest';
import { Hono } from 'hono';
vi.mock('../src/server/routes/agent-stream-adapter.js', () => ({ proxyRemoteStream: vi.fn(async (c: any, taskId: string, cursor: string) => c.body(`event: ask_user\ndata: {"taskId":"${taskId}"}\n\nevent: done\ndata: {"status":"awaiting_answer"}\n\n`, 200, { 'Content-Type': 'text/event-stream', 'X-Test-Cursor': cursor })) }));
import { createAgentRoutes } from '../src/server/routes/agents.js';
import { taskEventBuffer } from '../src/services/agent/task-event-buffer.js';
import { proxyRemoteStream } from '../src/server/routes/agent-stream-adapter.js';
describe('recovering actual Hono handler', () => {
 it('returns canonical done when a completed task buffer expired and Java replay is unavailable', async () => {
  const taskId = 'completed-buffer-expired';
  vi.mocked(proxyRemoteStream).mockClear();
  const getTaskStatus = vi.fn(async () => ({
   id: taskId,
   sessionId: 'session',
   status: 'completed',
   output: 'persisted final report',
   error: null,
  }));
  const run = vi.fn();
  const app = new Hono().route('/', createAgentRoutes({ getTaskStatus, run } as any));

  const response = await app.request(`/stream/${taskId}`);
  const text = await response.text();

  expect(response.status).toBe(200);
  expect(text).toContain('event: done');
  expect(text).toContain('"status":"completed"');
  expect(text).toContain('"output":"persisted final report"');
  expect(text).toContain('event: reconnect_done');
  expect(proxyRemoteStream).not.toHaveBeenCalled();
  expect(run).not.toHaveBeenCalled();
 });

 it.each(['header','query'])('proxies recovering segment with %s cursor and no submit', async source => {
  const taskId = `recover-${source}`;
  taskEventBuffer.push(taskId, 'done', { taskId, status: 'recovering' });
  const getTaskStatus = vi.fn(async () => ({ id: taskId, sessionId: 'session' }));
  const run = vi.fn();
  const app = new Hono().route('/', createAgentRoutes({ getTaskStatus, run } as any));
  const response = await app.request(`/stream/${taskId}${source === 'query' ? '?lastEventId=remote-17' : ''}`, { headers: source === 'header' ? { 'Last-Event-ID': 'remote-17' } : {} });
  expect(response.status).toBe(200);
  expect(response.headers.get('X-Test-Cursor')).toBe('remote-17');
  const text = await response.text();
  expect(text).toContain('ask_user');
  expect(text).toContain('awaiting_answer');
  expect(text).not.toContain('recovering');
  expect(run).not.toHaveBeenCalled();
  expect(proxyRemoteStream).toHaveBeenLastCalledWith(expect.anything(), taskId, 'remote-17', 'session', expect.anything());
 });
});
